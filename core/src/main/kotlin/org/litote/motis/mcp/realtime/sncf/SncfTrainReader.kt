@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.RealtimeOverlay
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/** The real time of the trains read by a [SncfTrainReader], each part null when its feed is too old or not read. */
internal class SncfTrainRealtime(val tripUpdates: TrainIndex?, val tracks: TrackIndex?, val alerts: SncfAlertIndex?)

/**
 * The real time of the SNCF trains of a tool call, read train by train from the [store] where the refresh of the feeds
 * writes it (see [SncfTrainPublisher]), rather than whole feeds: one `BatchGetItem` of the trains and of `meta`, one of
 * their alerts. The trains of a feed are used only when its time in `meta` is within its [SncfFeed.maxAge]: older, the
 * feed is written in part (see [SncfTrainPublisher]) or not refreshed any more, the call is without it.
 *
 * A train read is kept [cacheTtl] by the process or the Lambda instance (the real time of the call and its alerts read
 * once, and the calls close in time); a read failing or slower than [timeout] gives a call without real time.
 */
class SncfTrainReader(
    private val store: SncfTrainStore,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val cacheTtl: Duration = CACHE_TTL,
    private val timeout: Duration = TIMEOUT,
) {
    /** The attributes of a train: its trip updates, its tracks, its alerts (those of their ids read). */
    private class Train(val tripUpdates: ByteArray?, val tracks: ByteArray?, val alerts: List<GtfsAlert>)

    private class Cached<T>(val value: T, val at: TimeMark)

    private val trains = ConcurrentHashMap<String, Cached<Train>>()

    @Volatile
    private var feedTimes: Cached<Map<String, Instant>>? = null

    /** The real time of the trains of [numbers], null when not read. */
    internal suspend fun read(numbers: Set<String>): SncfTrainRealtime? {
        val cached = numbers.associateWith { trains[it]?.takeIf { c -> c.at.elapsedNow() < cacheTtl }?.value }
        val missing = cached.filterValues { it == null }.keys
        val times = feedTimes?.takeIf { it.at.elapsedNow() < cacheTtl }?.value
        val read =
            if (missing.isEmpty() && times != null) {
                emptyMap<String, Train>() to times
            } else {
                readNow(missing) ?: return null
            }
        val all = cached.mapNotNull { (number, train) -> (train ?: read.first[number])?.let { number to it } }.toMap()
        return realtime(all, read.second)
    }

    /** The trains of [numbers] read from the store, cached, and the times of the feeds; null when failed or too slow. */
    private suspend fun readNow(numbers: Set<String>): Pair<Map<String, Train>, Map<String, Instant>>? {
        val start = timeSource.markNow()
        val read =
            try {
                withTimeoutOrNull(timeout) { readTrains(numbers) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn { "SNCF trains of ${numbers.size} numbers not read: $e" }
                return null
            }
        if (read == null) {
            logger.warn { "SNCF trains of ${numbers.size} numbers not read within $timeout" }
            return null
        }
        val now = timeSource.markNow()
        read.first.forEach { (number, train) -> trains[number] = Cached(train, now) }
        feedTimes = Cached(read.second, now)
        trains.entries.removeIf { it.value.at.elapsedNow() > cacheTtl * EVICTION }
        logger.info { "SNCF trains: ${read.first.count { it.value.hasData() }} of ${numbers.size} numbers read in ${start.elapsedNow()}" }
        return read
    }

    private suspend fun readTrains(numbers: Set<String>): Pair<Map<String, Train>, Map<String, Instant>> {
        val now = clock.now()
        val read = store.read(numbers.map(SncfTrainItems::trainKey) + SncfTrainItems.META, now)
        fun attribute(number: String, name: String) = read.attributes[SncfTrainAttribute(SncfTrainItems.trainKey(number), name)]
        val alertIds =
            numbers.associateWith { number ->
                attribute(number, SncfTrainItems.ALERT_IDS)?.let { ProtoBuf.decodeFromByteArray(SncfTrainItems.AlertIds.serializer(), it).ids }.orEmpty()
            }
        val alertKeys = alertIds.values.flatten().distinct().map(SncfTrainItems::alertKey)
        // an alert missing (written late, or removed already) skipped
        val alerts =
            if (alertKeys.isEmpty()) {
                emptyMap()
            } else {
                store.read(alertKeys, now).attributes
                    .filterKeys { it.attribute == SncfTrainItems.ALERT }
                    .entries.associate { (a, bytes) -> a.key to ProtoBuf.decodeFromByteArray(GtfsAlert.serializer(), bytes) }
            }
        val trains =
            numbers.associateWith { number ->
                Train(
                    attribute(number, SncfTrainItems.TRIP_UPDATES),
                    attribute(number, SncfTrainItems.TRACKS),
                    alertIds.getValue(number).mapNotNull { alerts[SncfTrainItems.alertKey(it)] },
                )
            }
        return trains to read.feedTimes
    }

    /** The real time of [trains], of the feeds fresh enough by [feedTimes]. */
    private fun realtime(trains: Map<String, Train>, feedTimes: Map<String, Instant>): SncfTrainRealtime {
        val now = clock.now()
        fun fresh(feed: SncfFeed): Boolean = feedTimes[SncfTrainItems.attribute(feed) + "At"]?.let { now - it <= feed.maxAge } == true
        return SncfTrainRealtime(
            tripUpdates =
                if (fresh(SncfFeed.TRIP_UPDATES)) {
                    TrainIndex(FeedMessage(entity = trains.values.mapNotNull { it.tripUpdates }.flatMap { decodeGtfsRt(it).entity }))
                } else {
                    null
                },
            tracks = if (fresh(SncfFeed.TRACKS)) TrackIndex.merge(trains.values.mapNotNull { t -> t.tracks?.let(TrackIndex::decode) }) else null,
            alerts = if (fresh(SncfFeed.ALERTS)) SncfAlertIndex(trains.filterValues { it.alerts.isNotEmpty() }.mapValues { it.value.alerts }) else null,
        )
    }

    private fun Train.hasData(): Boolean = tripUpdates != null || tracks != null || alerts.isNotEmpty()

    companion object {
        /** Time a train read is kept: the real time of a call and its alerts read once, the calls close in time. */
        val CACHE_TTL: Duration = 20.seconds

        /** Bound of a read: about 10 ms each of the two requests, a call without real time beyond. */
        val TIMEOUT: Duration = 1500.milliseconds

        /** The trains read are forgotten after this many [CACHE_TTL]. */
        private const val EVICTION = 3
    }
}

/**
 * Real time of the SNCF trains (see [SncfRealtimeOverlay]) read train by train by the [reader]: the trips updates and
 * the tracks of the trains of the stop times without real time in MOTIS.
 */
class SncfTrainRealtimeOverlay(private val reader: SncfTrainReader) : RealtimeOverlay {
    override val source: String = "SNCF GTFS-RT"

    override suspend fun patch(stopTimes: List<StopTime>): Map<Int, StopTime> {
        val candidates = sncfWithoutRealTime(stopTimes)
        if (candidates.none { SncfTrains.number(it.value.tripShortName) != null }) return emptyMap()
        // all the SNCF trains of the stop times, with real time in MOTIS too: their alerts then read with them
        val numbers = stopTimes.filter { SncfTrains.isSncfTrip(it.tripId) }.mapNotNull { SncfTrains.number(it.tripShortName) }.toSet()
        val realtime = reader.read(numbers) ?: return emptyMap()
        return patchSncf(candidates, realtime.tripUpdates, realtime.tracks)
    }
}

/** Service alerts of the SNCF trains (see [SncfAlerts]) read train by train by the [reader]. */
class SncfTrainAlerts(private val reader: SncfTrainReader) : SncfAlertSource() {
    override suspend fun index(numbers: Set<String>): SncfAlertIndex? = reader.read(numbers)?.alerts
}
