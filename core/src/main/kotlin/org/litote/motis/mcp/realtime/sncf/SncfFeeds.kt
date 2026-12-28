@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.mcp.FEED_CALL_TIMEOUT
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.reports.errorReported
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import javax.xml.stream.XMLStreamException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

private val logger: KLogger = KotlinLogging.logger {}

/**
 * The trains written by each refresh, one line by feed (e.g. "SNCF tracks trains: 1494 attributes, 12 set, 0 removed,
 * 0 failed, 14.2 units, in 2.1s since the start of the refresh"), without personal data: always logged by the Lambda,
 * whatever its log level, for the capacity of the table by feed on the dashboard (infra/dashboard.tf).
 */
private val trainsLogger: KLogger = KotlinLogging.logger("org.litote.motis.mcp.sncf.trains")

/** Base URL of the open data feeds of the SNCF (proxy of transport.data.gouv.fr). */
const val SNCF_FEED_BASE_URL: String = "https://proxy.transport.data.gouv.fr/resource/"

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

/**
 * Progress of a download, for the logs of its failure: when the response came, how much of its body was read, and when
 * its last bytes were (a server silent, or a connection cut). Written by the thread reading the body, read after it.
 */
internal class DownloadProgress(private val timeSource: TimeSource = TimeSource.Monotonic) {
    private val start: TimeMark = timeSource.markNow()

    @Volatile private var response: Duration? = null

    @Volatile private var bytes: Long = 0

    @Volatile private var lastRead: TimeMark? = null

    fun responded() {
        response = start.elapsedNow()
    }

    fun read(count: Int) {
        bytes += count
        lastRead = timeSource.markNow()
    }

    /** [input], the body of the response, its reads counted. */
    fun body(input: InputStream): InputStream =
        object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { if (it >= 0) read(1) }

            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) read(it) }
        }

    /** E.g. "response in 312ms, 5242880 bytes read, the last ones 10.0s ago", or "no response". */
    override fun toString(): String {
        val response = response ?: return "no response"
        val last = lastRead?.let { ", the last ones ${it.elapsedNow()} ago" } ?: ""
        return "response in $response, $bytes bytes read$last"
    }
}

/** Executes the request of the feed at [url], [read] given its body once its status checked: failing on an HTTP error. */
private suspend fun <T> requestSncfFeed(
    httpClient: HttpClient,
    url: String,
    userAgent: String?,
    progress: DownloadProgress,
    read: suspend (InputStream) -> T,
): T =
    httpClient.prepareGet(url) { userAgent?.let { header(HttpHeaders.UserAgent, it) } }.execute { response ->
        progress.responded()
        if (!response.status.isSuccess()) throw SncfFeedHttpException(response.status.value)
        read(progress.body(response.bodyAsChannel().toInputStream()))
    }

/**
 * Downloads the feed at [url] (blocking reads, on [ioDispatcher]), failing on an HTTP error. Its cancellation cancels
 * the body of the response, which ends the blocking reads.
 */
internal suspend fun downloadSncfFeed(
    httpClient: HttpClient,
    url: String,
    userAgent: String?,
    progress: DownloadProgress = DownloadProgress(),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): ByteArray = requestSncfFeed(httpClient, url, userAgent, progress) { body -> withContext(ioDispatcher) { body.use { it.readBytes() } } }

/**
 * Reads the SIRI Lite feed at [url] in a stream (blocking parser, on [ioDispatcher]) rather than loaded in memory. Its
 * cancellation (e.g. the timeout of a load) cancels the body of the response, which ends the blocking reads.
 */
internal suspend fun readSncfTracks(
    httpClient: HttpClient,
    url: String,
    userAgent: String?,
    progress: DownloadProgress = DownloadProgress(),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): TrackIndex =
    requestSncfFeed(httpClient, url, userAgent, progress) { body ->
        val [index, duration] = withContext(ioDispatcher) { measureTimedValue { body.use(TrackIndex::parse) } }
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
 * A feed answered with an error of the server (5xx), or whose download failed (network error, timeout, body cut, see
 * [retryReason]), is downloaded once again after [retryDelay]: the SNCF feeds answer a 503 now and then, or cut their
 * body, the next call a few seconds later answered, and a refresh failing alone would raise the alarm of the refresh (3
 * failures in 15 minutes) for nothing. All the downloads of a refresh end within [downloadBudget] of its start, the
 * trains then written within the time of the refresh ([SncfTrainPublisher.BUDGET]): a download failing too late, with less
 * than [retryMinimum] left after [retryDelay] (e.g. a server slow, then silent), is not done again.
 * Each failed download is logged with its progress (see [DownloadProgress]).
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
    private val downloadBudget: Duration = SNCF_FEED_DOWNLOAD_BUDGET,
    private val retryMinimum: Duration = SNCF_FEED_RETRY_MINIMUM,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    /** A feed read: its [content] for the logs, its [time], and its [trains] by train. */
    private class Read(val content: String, val time: Instant, val trains: () -> Map<SncfTrainAttribute, ByteArray>)

    /** Refreshes [feed]: the number of attributes of its trains. Fails when the feed cannot be downloaded or read, or is stale. */
    suspend fun refresh(feed: SncfFeed): Int {
        val start = timeSource.markNow()
        val read =
            when (feed) {
                SncfFeed.TRACKS ->
                    retrying(feed, start) { readSncfTracks(httpClient, feed.url(baseUrl), userAgent, it) }.let { index ->
                        check(index.size > 0) { "no journey in the SIRI feed" }
                        val feedTime = checkNotNull(index.time) { "no ResponseTimestamp in the SIRI feed" }
                        checkFresh(feed, feedTime)
                        Read("${index.size} journeys of $feedTime", feedTime) { SncfTrainItems.tracks(index) }
                    }
                SncfFeed.TRIP_UPDATES, SncfFeed.ALERTS ->
                    retrying(feed, start) { downloadSncfFeed(httpClient, feed.url(baseUrl), userAgent, it) }.let { bytes ->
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
            logger.errorReported(e) { "$SNCF_TRAINS_NOT_PUBLISHED: ${feed.id}, $e" }
        }
    }

    /**
     * Downloads [feed] with [download], once again on a failure worth it ([retryReason]) when there is time left in the
     * refresh started at [start], the second download ending within [downloadBudget] of it.
     */
    private suspend fun <T : Any> retrying(feed: SncfFeed, start: TimeMark, download: suspend (DownloadProgress) -> T): T {
        val first = DownloadProgress(timeSource)
        try {
            return download(first)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = retryReason(e)
            val failedAt = start.elapsedNow()
            val left = downloadBudget - failedAt - retryDelay
            when {
                reason == null -> {
                    logger.warn { "SNCF ${feed.id}: download failed after $failedAt ($first): $e" }
                    throw e
                }
                left < retryMinimum -> {
                    logger.warn { "SNCF ${feed.id}: $reason after $failedAt ($first), not downloaded again: $left left, below $retryMinimum" }
                    throw e
                }
                else -> logger.warn { "SNCF ${feed.id}: $reason after $failedAt ($first), downloaded again in $retryDelay" }
            }
        }
        delay(retryDelay)
        val left = downloadBudget - start.elapsedNow()
        val second = DownloadProgress(timeSource)
        try {
            return withTimeoutOrNull(left) { download(second) }
                ?: throw SncfFeedTimeoutException("downloaded again, not ended within $left, $downloadBudget after the start of the refresh")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "SNCF ${feed.id}: second download failed after ${start.elapsedNow()} ($second): $e" }
            throw e
        }
    }

    private fun checkFresh(feed: SncfFeed, feedTime: Instant) = check(clock.now() - feedTime <= feed.maxAge) { "feed of $feedTime, older than ${feed.maxAge}" }
}

/** A download of a feed cut by the time of its refresh (see [SncfFeedRefresher]). */
internal class SncfFeedTimeoutException(message: String) : IOException(message)

/**
 * Why a download that failed with [e] is worth doing again, null when it is not (an HTTP error of the client, a feed
 * read but not valid): an error of the server (5xx), a network error (timeout, connection reset), or a SIRI feed whose
 * XML is cut (its connection closed in the middle of the body, e.g. "ParseError at [row,col]:[1,20333727]").
 */
internal fun retryReason(e: Throwable): String? =
    when {
        e is SncfFeedHttpException -> if (e.serverError) "HTTP status ${e.status}" else null
        else ->
            generateSequence(e) { it.cause }.take(10).firstNotNullOfOrNull { cause ->
                when (cause) {
                    is IOException -> "network error (${cause::class.simpleName}: ${cause.message})"
                    is XMLStreamException -> "XML cut (${cause.message?.lineSequence()?.first()})"
                    else -> null
                }
            }
    }

/** Delay before the second download of a feed whose first one failed, by [SncfFeedRefresher]. */
internal val SNCF_FEED_RETRY_DELAY: Duration = 3.seconds

/**
 * Time from the start of a refresh within which its downloads end, a second one included: [FEED_CALL_TIMEOUT], that of
 * a single download, leaving 10 s of [SncfTrainPublisher.BUDGET] (35 s) to the writes of the trains, about 110 units.
 */
internal val SNCF_FEED_DOWNLOAD_BUDGET: Duration = FEED_CALL_TIMEOUT

/**
 * Time left after the delay that a second download needs to be done: the tracks are usually read in 2 s, 7 s at most. A
 * first download failing within 12 s of the start of the refresh (25 - 3 - 10) is done again: also one stalled in the
 * middle of its body, which fails after the read timeout of the client ([org.litote.motis.mcp.FEED_READ_TIMEOUT], 6 s).
 */
internal val SNCF_FEED_RETRY_MINIMUM: Duration = 10.seconds
