@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.client.model.Leg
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

private val logger: KLogger = KotlinLogging.logger {}

/** The real time of the trains read by a [SncfTrainReader], each part null when its feed is too old or not read. */
internal class SncfTrainRealtime(val tripUpdates: TrainIndex?, val tracks: TrackIndex?, val alerts: SncfAlertIndex?)

/**
 * The real time of the SNCF trains of a tool call, read train by train from the [store] where the refresh of the feeds
 * writes it (see [SncfTrainPublisher]), rather than whole feeds: one `BatchGetItem` of the trains and of `meta`, one of
 * their alerts (when the alerts are fresh enough). The trains of a feed are used only when its time in `meta` is within
 * its [SncfFeed.maxAge]: older, the feed is written in part (see [SncfTrainPublisher]) or not refreshed any more, the call
 * is without it.
 *
 * A train read is kept [cacheTtl] by the process or the Lambda instance (the real time of a call and its alerts read
 * once, and the calls close in time); a train not read (throttled) is not kept, an attribute not decoded is left out.
 * A read failing or slower than [timeout] gives the trains cached, even past [cacheTtl], and no read is tried for
 * [backOff]: a table failing or throttled does not slow down each call.
 */
class SncfTrainReader(
    private val store: SncfTrainStore,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val cacheTtl: Duration = CACHE_TTL,
    private val timeout: Duration = TIMEOUT,
    private val backOff: Duration = BACK_OFF,
) {
    /** A train decoded: its trip updates, its tracks, its alerts (those of their ids read). */
    private class Train(val tripUpdates: FeedMessage?, val tracks: TrackIndex?, val alerts: List<GtfsAlert>) {
        fun hasData(): Boolean = tripUpdates != null || tracks != null || alerts.isNotEmpty()
    }

    private class Cached<T>(val value: T, val at: TimeMark)

    /** The trains read and the times of the feeds. */
    private class Read(val trains: Map<String, Train>, val feedTimes: Map<String, Instant>)

    private val trains: ConcurrentHashMap<String, SncfTrainReader.Cached<SncfTrainReader.Train>> = ConcurrentHashMap<String, Cached<Train>>()

    @Volatile
    private var feedTimes: Cached<Map<String, Instant>>? = null

    @Volatile
    private var failedAt: TimeMark? = null

    /** The real time of the trains of [numbers], null when not known (not read, nor cached). */
    internal suspend fun read(numbers: Set<String>): SncfTrainRealtime? {
        val missing = numbers.filter { n -> trains[n]?.takeIf { it.at.elapsedNow() < cacheTtl } == null }.toSet()
        val times = feedTimes?.takeIf { it.at.elapsedNow() < cacheTtl }
        val read = if (missing.isEmpty() && times != null) Read(emptyMap(), times.value) else readNow(missing)
        // not read: the trains cached, even old, with the times of their feeds (fresh enough or not)
        val feedTimes = read?.feedTimes ?: this.feedTimes?.value ?: return null
        val all = numbers.mapNotNull { n -> (read?.trains?.get(n) ?: trains[n]?.value)?.let { n to it } }.toMap()
        return realtime(all, feedTimes)
    }

    /** The trains of [numbers] read from the store, cached; null when failed or too slow, or within the back-off. */
    private suspend fun readNow(numbers: Set<String>): Read? {
        if (failedAt?.let { it.elapsedNow() < backOff } == true) return null
        val start = timeSource.markNow()
        val read =
            try {
                withTimeoutOrNull(timeout) { readTrains(numbers) } ?: error("not read within $timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedAt = timeSource.markNow()
                logger.warn { "SNCF trains of ${numbers.size} numbers not read, none read for $backOff: $e" }
                return null
            }
        val now = timeSource.markNow()
        read.trains.forEach { (number, train) -> trains[number] = Cached(train, now) }
        feedTimes = Cached(read.feedTimes, now)
        trains.entries.removeIf { it.value.at.elapsedNow() > cacheTtl * EVICTION }
        logger.info {
            "SNCF trains: ${read.trains.count { it.value.hasData() }} of ${numbers.size} numbers with real time" +
                (if (read.trains.size < numbers.size) ", ${numbers.size - read.trains.size} not read" else "") +
                " in ${start.elapsedNow()}"
        }
        return read
    }

    /** The trains of [numbers] and the times of the feeds; fails when `meta` is not read. */
    private suspend fun readTrains(numbers: Set<String>): Read {
        val now = clock.now()
        val read = store.read(numbers.map(SncfTrainItems::trainKey) + SncfTrainItems.META, now)
        check(SncfTrainItems.META !in read.unread) { "meta not read (throttled)" }
        val numbersRead = numbers.filter { SncfTrainItems.trainKey(it) !in read.unread }
        fun attribute(number: String, name: String) = read.attributes[SncfTrainAttribute(SncfTrainItems.trainKey(number), name)]
        val alertIds =
            numbersRead.associateWith { number ->
                attribute(number, SncfTrainItems.ALERT_IDS)?.let { decoded(number, SncfTrainItems.ALERT_IDS) { ProtoBuf.decodeFromByteArray(SncfTrainItems.AlertIds.serializer(), it).ids } }.orEmpty()
            }
        val alertKeys = alertIds.values.flatten().distinct().map(SncfTrainItems::alertKey)
        // the alerts of a feed too old not read: not used
        val alertsRead = if (alertKeys.isEmpty() || !fresh(SncfFeed.ALERTS, read.feedTimes, now)) null else store.read(alertKeys, now)
        // an alert missing (written late, or removed already) skipped
        val alerts =
            alertsRead?.attributes.orEmpty()
                .filterKeys { it.attribute == SncfTrainItems.ALERT }
                .entries.mapNotNull { (a, bytes) -> decoded(a.key, SncfTrainItems.ALERT) { ProtoBuf.decodeFromByteArray(GtfsAlert.serializer(), bytes) }?.let { a.key to it } }
                .toMap()
        val unreadAlerts = alertsRead?.unread.orEmpty()
        val trains =
            numbersRead
                // a train with an alert not read (throttled) not kept: read again by the next call
                .filter { number -> alertIds.getValue(number).none { SncfTrainItems.alertKey(it) in unreadAlerts } }
                .associateWith { number ->
                    Train(
                        attribute(number, SncfTrainItems.TRIP_UPDATES)?.let { decoded(number, SncfTrainItems.TRIP_UPDATES) { decodeGtfsRt(it) } },
                        attribute(number, SncfTrainItems.TRACKS)?.let { decoded(number, SncfTrainItems.TRACKS) { TrackIndex.decode(it) } },
                        alertIds.getValue(number).mapNotNull { alerts[SncfTrainItems.alertKey(it)] },
                    )
                }
        return Read(trains, read.feedTimes)
    }

    /** [decode] of the attribute [name] of [item], null when not decoded (a value of another format, truncated). */
    private fun <T> decoded(item: String, name: String, decode: () -> T): T? =
        try {
            decode()
        } catch (e: Exception) {
            logger.warn { "SNCF trains: $name of $item not decoded, left out: $e" }
            null
        }

    /** Whether the trains of [feed] are fresh enough at [now] by [feedTimes]. */
    private fun fresh(feed: SncfFeed, feedTimes: Map<String, Instant>, now: Instant): Boolean =
        feedTimes[SncfTrainItems.attribute(feed) + "At"]?.let { now - it <= feed.maxAge } == true

    /** The real time of [trains], of the feeds fresh enough by [feedTimes]. */
    private fun realtime(trains: Map<String, Train>, feedTimes: Map<String, Instant>): SncfTrainRealtime {
        val now = clock.now()
        return SncfTrainRealtime(
            tripUpdates =
                if (fresh(SncfFeed.TRIP_UPDATES, feedTimes, now)) {
                    TrainIndex(FeedMessage(entity = trains.values.mapNotNull { it.tripUpdates }.flatMap { it.entity }))
                } else {
                    null
                },
            tracks = if (fresh(SncfFeed.TRACKS, feedTimes, now)) TrackIndex.merge(trains.values.mapNotNull { it.tracks }) else null,
            alerts =
                if (fresh(SncfFeed.ALERTS, feedTimes, now)) {
                    SncfAlertIndex(trains.filterValues { it.alerts.isNotEmpty() }.mapValues { it.value.alerts })
                } else {
                    null
                },
        )
    }

    companion object {
        /** Time a train read is kept: the real time of a call and its alerts read once, the calls close in time. */
        val CACHE_TTL: Duration = 20.seconds

        /** Bound of a read: about 10 ms each of the two requests, a call without real time beyond. */
        val TIMEOUT: Duration = 1500.milliseconds

        /** Time without reads after one failed or too slow. */
        val BACK_OFF: Duration = 30.seconds

        /** The trains read are forgotten after this many [CACHE_TTL]. */
        private const val EVICTION: Int = 3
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
        if (candidates.none { SncfTrains.number(it.value.tripId, it.value.tripShortName) != null }) return emptyMap()
        // all the SNCF trains of the stop times, with real time in MOTIS too: their alerts then read with them
        val numbers = stopTimes.filter { SncfTrains.isSncfTrip(it.tripId) }.mapNotNull { SncfTrains.number(it.tripId, it.tripShortName) }.toSet()
        val realtime = reader.read(numbers) ?: return emptyMap()
        return patchSncf(candidates, realtime.tripUpdates, realtime.tracks)
    }

    /** [leg] of an SNCF trip without real time with its times and cancellations (not the tracks), as [SncfRealtimeOverlay]. */
    override suspend fun patch(leg: Leg): Leg? {
        if (leg.realTime || !SncfTrains.isSncfTrip(leg.tripId)) return null
        val number = SncfTrains.number(leg.tripId, leg.tripShortName) ?: return null
        return reader.read(setOf(number))?.tripUpdates?.patch(leg)
    }
}

/** Service alerts of the SNCF trains (see [SncfAlerts]) read train by train by the [reader]. */
class SncfTrainAlerts(private val reader: SncfTrainReader) : SncfAlertSource() {
    override suspend fun index(numbers: Set<String>): SncfAlertIndex? = reader.read(numbers)?.alerts
}
