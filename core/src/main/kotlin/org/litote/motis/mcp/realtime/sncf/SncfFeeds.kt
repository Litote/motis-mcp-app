@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.mcp.realtime.FeedMessage
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

private val logger = KotlinLogging.logger {}

/**
 * The trains written by each refresh, one line by feed (e.g. "SNCF tracks trains: 1494 attributes, 12 set, 0 removed,
 * 0 failed, 14.2 units, in 2.1s since the start of the refresh"), without personal data: always logged by the Lambda,
 * whatever its log level, for the capacity of the table by feed on the dashboard (infra/dashboard.tf).
 */
private val trainsLogger = KotlinLogging.logger("org.litote.motis.mcp.sncf.trains")

/** Base URL of the open data feeds of the SNCF (proxy of transport.data.gouv.fr). */
const val SNCF_FEED_BASE_URL = "https://proxy.transport.data.gouv.fr/resource/"

/**
 * A real-time feed of the SNCF: its [path] at [SNCF_FEED_BASE_URL], the [maxAge] of a feed still published, by its own
 * time, and of its trains still read (see [SncfTrainReader]).
 */
enum class SncfFeed(val id: String, val path: String, val maxAge: Duration) {
    /** GTFS-RT trip updates (about 1 MB). */
    TRIP_UPDATES("trip-updates", "sncf-gtfs-rt-trip-updates", 3.minutes),

    /** SIRI Lite estimated timetable (about 14 MB of XML), read as a [TrackIndex]. */
    TRACKS("tracks", "sncf-siri-lite-estimated-timetable", 10.minutes),

    /** GTFS-RT service alerts (about 700 kB). */
    ALERTS("alerts", "sncf-gtfs-rt-service-alerts", 30.minutes),
    ;

    fun url(baseUrl: String = SNCF_FEED_BASE_URL): String = baseUrl.trimEnd('/') + "/" + path

    companion object {
        fun byId(id: String): SncfFeed = requireNotNull(entries.firstOrNull { it.id == id }) { "unknown SNCF feed \"$id\": ${entries.joinToString { it.id }}" }
    }
}

/** An HTTP error [status] of a feed of the SNCF. */
internal class SncfFeedHttpException(val status: Int) : IllegalStateException("HTTP status $status") {
    /** An error of the server (5xx), often passing: a 503 now and then, the next call answered. */
    val serverError: Boolean get() = status >= 500
}

/** Downloads the feed at [url], failing on an HTTP error. */
internal suspend fun downloadSncfFeed(httpClient: HttpClient, url: String, userAgent: String?): ByteArray {
    val response = httpClient.get(url) { userAgent?.let { header(HttpHeaders.UserAgent, it) } }
    if (!response.status.isSuccess()) throw SncfFeedHttpException(response.status.value)
    return response.bodyAsBytes()
}

/**
 * Reads the SIRI Lite feed at [url] in a stream (blocking parser, on [ioDispatcher]) rather than loaded in memory. Its
 * cancellation (e.g. the timeout of a load) cancels the body of the response, which ends the blocking reads.
 */
internal suspend fun readSncfTracks(httpClient: HttpClient, url: String, userAgent: String?, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): TrackIndex =
    httpClient.prepareGet(url) { userAgent?.let { header(HttpHeaders.UserAgent, it) } }.execute { response ->
        if (!response.status.isSuccess()) throw SncfFeedHttpException(response.status.value)
        val channel = response.bodyAsChannel()
        val (index, duration) = withContext(ioDispatcher) { measureTimedValue { channel.toInputStream().use(TrackIndex::parse) } }
        logger.info { "SNCF tracks: ${index.size} journeys, read in $duration" }
        index
    }

/** A GTFS-RT feed of the SNCF, failing when it is not one. */
internal fun decodeGtfsRt(bytes: ByteArray): FeedMessage = ProtoBuf.decodeFromByteArray(FeedMessage.serializer(), bytes)

internal fun FeedMessage.feedTime(): Instant = Instant.fromEpochSeconds(header.timestamp)

/**
 * Refresh of the real time of the SNCF train by train, out of the tool calls (e.g. a Lambda run by EventBridge
 * Scheduler): each feed is downloaded, checked, and its trains published by [trains] (see [SncfTrainPublisher]).
 *
 * A feed older than its [SncfFeed.maxAge] by its own time (the upstream feed no longer updated), or a SIRI one without
 * any journey, is not published, so that its trains age and are no longer read as fresh (see [SncfTrainReader]).
 *
 * A feed answered with an error of the server (5xx) is downloaded once again after [retryDelay]: the SNCF feeds answer a
 * 503 now and then, the next call a few seconds later answered, and a refresh failing alone would raise the alarm of the
 * refresh (3 failures in 15 minutes) for nothing.
 *
 * A failure of the publication of the trains is logged ([SNCF_TRAINS_NOT_PUBLISHED], its own alarm), without failing
 * the refresh of the feed: the feed was read.
 */
class SncfFeedRefresher(
    private val httpClient: HttpClient,
    private val userAgent: String?,
    private val trains: SncfTrainPublisher,
    private val baseUrl: String = SNCF_FEED_BASE_URL,
    private val clock: Clock = Clock.System,
    private val retryDelay: Duration = SNCF_FEED_RETRY_DELAY,
) {
    /** A feed read: its [content] for the logs, its [time], and its [trains] by train. */
    private class Read(val content: String, val time: Instant, val trains: () -> Map<SncfTrainAttribute, ByteArray>)

    /** Refreshes [feed]: the number of attributes of its trains. Fails when the feed cannot be downloaded or read, or is stale. */
    suspend fun refresh(feed: SncfFeed): Int {
        val start = TimeSource.Monotonic.markNow()
        val read =
            when (feed) {
                SncfFeed.TRACKS ->
                    retryingServerErrors(feed) { readSncfTracks(httpClient, feed.url(baseUrl), userAgent) }.let { index ->
                        check(index.size > 0) { "no journey in the SIRI feed" }
                        val feedTime = checkNotNull(index.time) { "no ResponseTimestamp in the SIRI feed" }
                        checkFresh(feed, feedTime)
                        Read("${index.size} journeys of $feedTime", feedTime) { SncfTrainItems.tracks(index) }
                    }
                SncfFeed.TRIP_UPDATES, SncfFeed.ALERTS ->
                    retryingServerErrors(feed) { downloadSncfFeed(httpClient, feed.url(baseUrl), userAgent) }.let { bytes ->
                        val message = decodeGtfsRt(bytes)
                        val feedTime = message.feedTime()
                        checkFresh(feed, feedTime)
                        Read("${message.entity.size} entities of $feedTime", feedTime) {
                            if (feed == SncfFeed.ALERTS) SncfTrainItems.alerts(message) else SncfTrainItems.tripUpdates(message)
                        }
                    }
            }
        logger.info { "SNCF ${feed.id} downloaded: ${read.content}, in ${start.elapsedNow()}" }
        val items = read.trains()
        publishTrains(feed, items, read.time, start)
        return items.size
    }

    /** Writes the [items] of the trains of [feed], within the time of the refresh started at [start]: logged, never failing the refresh. */
    private suspend fun publishTrains(feed: SncfFeed, items: Map<SncfTrainAttribute, ByteArray>, time: Instant, start: TimeMark) {
        try {
            val published = trains.publish(feed, items, time, start)
            trainsLogger.info { "SNCF ${feed.id} trains: $published" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "$SNCF_TRAINS_NOT_PUBLISHED: ${feed.id}, $e" }
        }
    }

    private suspend fun <T> retryingServerErrors(feed: SncfFeed, download: suspend () -> T): T =
        try {
            download()
        } catch (e: SncfFeedHttpException) {
            if (!e.serverError) throw e
            logger.warn { "SNCF ${feed.id}: HTTP status ${e.status}, downloaded again in $retryDelay" }
            delay(retryDelay)
            download()
        }

    private fun checkFresh(feed: SncfFeed, feedTime: Instant) = check(clock.now() - feedTime <= feed.maxAge) { "feed of $feedTime, older than ${feed.maxAge}" }
}

/** Delay before the second download of a feed answered with an error of the server, by [SncfFeedRefresher]. */
internal val SNCF_FEED_RETRY_DELAY = 3.seconds
