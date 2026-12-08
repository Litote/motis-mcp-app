@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.ExperimentalSerializationApi
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.CachedFeed
import org.litote.motis.mcp.realtime.FEED_REFRESH_SCOPE
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.RealtimeOverlay
import org.litote.motis.mcp.realtime.StopTimeEvent
import org.litote.motis.mcp.realtime.StopTimeUpdate
import org.litote.motis.mcp.realtime.TripDescriptor
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * Real time of the SNCF trains (TGV, Intercités, TER) from the open data of the SNCF, for their stop times without real
 * time in Transitous: those of the `fr-horaires-sncf` feed, and of the regional feeds of TER taken from the NeTEx of the
 * SNCF (e.g. ZOU ! in Provence), told by their trip id. Times and cancellations come from the GTFS-RT trip updates, tracks
 * from the SIRI Lite estimated timetable (the GTFS-RT feed has none, nor the timetable of Transitous).
 *
 * Transitous imports the timetable of the SNCF from its NeTEx export: its trip and stop ids are not those of these feeds.
 * A stop time is matched by its train number and its scheduled time at the stop, the same in all the sources (the trip id
 * of the GTFS-RT feed starts with the train number, e.g. `OCESN5537F…`, SIRI gives it in `TrainNumberRef`); it is left as
 * it is when no trip of a feed, or more than one, matches. The feeds only have the trips running or leaving within about
 * an hour, and the tracks are only known shortly before the departure.
 *
 * Each feed is downloaded at most once a TTL by a process or a Lambda instance (the GTFS-RT one, about 1 MB, every
 * minute; the SIRI one, about 16 MB, every 3 minutes), then served stale while it is downloaded again in the background
 * (up to 3 and 10 minutes old: a delay changes faster than a track, and the stop times patched are shown as real time):
 * only the first call after a while waits for them. A feed that fails or is too slow
 * without a value to serve is not used for 5 minutes, without disabling the other one.
 *
 * With a [store] ([org.litote.motis.mcp.ServerStores.sncfFeeds]), the feeds are read from it, refreshed out of the tool calls (see [SncfFeedRefresher]): a
 * read of about 1 MB rather than the download and the parsing of the feed, kept 30 s (trip updates) or 1 minute
 * (tracks), then served stale while it is read again in the background, up to 2 and 5 minutes after its read (the
 * reads and their decoding took 0.4 to 0.8 s of the tool calls in December 2026); failed, too slow or frozen with
 * the Lambda instance, the stale value is kept. A feed not refreshed is downloaded as without a store (see
 * [SncfFeedReader]), and kept as long (1 or 3 minutes), but only by a call: never in the background, after the response
 * of a Lambda instance. [prefetch] reads both feeds from the store when an instance starts.
 */
class SncfRealtimeOverlay(
    private val httpClient: HttpClient,
    private val userAgent: String?,
    private val url: String = FEED_URL,
    private val tracksUrl: String = TRACKS_URL,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Store of the feeds refreshed out of the tool calls, null to download them. */
    store: FeedStore? = null,
    clock: Clock = Clock.System,
    /** Dispatcher of the blocking reading of the SIRI feed. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Scope of the background downloads of the feeds. */
    backgroundScope: CoroutineScope = FEED_REFRESH_SCOPE,
) : RealtimeOverlay {
    override val source: String = "SNCF GTFS-RT"

    private val reader = SncfFeedReader(store, clock)

    private val tripUpdates =
        CachedFeed(
            "SNCF GTFS-RT",
            ttl = if (reader.fromStore) 30.seconds else 1.minutes,
            timeout = 3.seconds,
            timeSource,
            staleFor = if (reader.fromStore) 90.seconds else 2.minutes,
            backgroundScope = backgroundScope,
        ) {
            TrainIndex(
                reader.read(SncfFeed.TRIP_UPDATES, ::logged, FeedMessage::feedTime) {
                    // in the background (a refresh or a prefetch), only the store: not a download by every instance
                    if (inBackground && reader.fromStore) skip()
                    ttl = 1.minutes
                    fetch()
                },
            )
        }
    private val tracks =
        CachedFeed(
            "SNCF SIRI Lite",
            ttl = if (reader.fromStore) 1.minutes else 3.minutes,
            timeout = 6.seconds,
            timeSource,
            staleFor = if (reader.fromStore) 4.minutes else 7.minutes,
            backgroundScope = backgroundScope,
        ) {
            reader.read(SncfFeed.TRACKS, TrackIndex::decode, TrackIndex::time) {
                if (inBackground && reader.fromStore) skip()
                ttl = 3.minutes
                readSncfTracks(httpClient, tracksUrl, userAgent, ioDispatcher)
            }
        }

    /**
     * Reads the feeds from the [store], without downloading them (without a store, or a stored feed missing or too old):
     * not a download of the feeds by every instance.
     */
    override fun prefetch() {
        if (!reader.fromStore) return
        tripUpdates.prefetch()
        tracks.prefetch()
    }

    override suspend fun patch(stopTimes: List<StopTime>): Map<Int, StopTime> {
        val candidates = sncfWithoutRealTime(stopTimes)
        if (candidates.isEmpty()) return emptyMap()
        val (trips, tracks) =
            coroutineScope {
                val trips = async { tripUpdates.get() }
                val tracks = async { tracks.get() }
                trips.await() to tracks.await()
            }
        return patchSncf(candidates, trips, tracks)
    }

    /** [leg] of an SNCF trip without real time with the times and cancellations of the GTFS-RT feed (not the tracks). */
    override suspend fun patch(leg: Leg): Leg? {
        if (leg.realTime || !SncfTrains.isSncfTrip(leg.tripId)) return null
        return tripUpdates.get()?.patch(leg)
    }

    private suspend fun fetch(): FeedMessage = logged(downloadSncfFeed(httpClient, url, userAgent))

    private fun logged(bytes: ByteArray): FeedMessage =
        decodeGtfsRt(bytes).also { logger.info { "SNCF real time: ${it.entity.size} trips (feed of ${it.feedTime()})" } }

    companion object {
        const val FEED_URL = SNCF_FEED_BASE_URL + "sncf-gtfs-rt-trip-updates"
        const val TRACKS_URL = SNCF_FEED_BASE_URL + "sncf-siri-lite-estimated-timetable"
    }
}

/** The stop times of SNCF trains without real time in MOTIS, with their index. */
internal fun sncfWithoutRealTime(stopTimes: List<StopTime>): List<IndexedValue<StopTime>> =
    stopTimes.withIndex().filter { (_, st) -> !st.realTime && SncfTrains.isSncfTrip(st.tripId) }

/** The [candidates] (see [sncfWithoutRealTime]) patched by the times of [trips] and the tracks of [tracks], by index. */
internal fun patchSncf(candidates: List<IndexedValue<StopTime>>, trips: TrainIndex?, tracks: TrackIndex?): Map<Int, StopTime> {
    if (trips == null && tracks == null) return emptyMap()
    var times = 0
    var withTracks = 0
    val patched =
        candidates
            .mapNotNull { (i, st) ->
                val timed = trips?.patch(st)?.also { times++ } ?: st
                val tracked = tracks?.patch(timed)?.also { withTracks++ } ?: timed
                tracked.takeIf { it !== st }?.let { i to it }
            }.toMap()
    // all the stop times of the feed without real time: MOTIS has it again when there are none
    logger.info { "SNCF real time: ${candidates.size} stop times without real time, $times with times, $withTracks with tracks" }
    return patched
}

/** Trips of a GTFS-RT feed of the SNCF by train number, their stop time updates by scheduled time. */
internal class TrainIndex(feed: FeedMessage) {
    private class Trip(val cancelled: Boolean, val departures: Map<Instant, StopTimeUpdate>, val arrivals: Map<Instant, StopTimeUpdate>) {
        /**
         * [place] of the trip with its estimated times, matched by scheduled time: unchanged when not found, but cancelled
         * when the trip is (as MOTIS does).
         */
        fun withRealTime(place: Place): Place {
            val departure = place.scheduledDeparture?.let { departures[it] }
            val arrival = place.scheduledArrival?.let { arrivals[it] }
            if (departure == null && arrival == null) return if (cancelled) place.copy(cancelled = true) else place
            return place.copy(
                departure = departure?.departure?.estimated() ?: place.departure,
                arrival = arrival?.arrival?.estimated() ?: place.arrival,
                cancelled = cancelled || (departure ?: arrival)?.scheduleRelationship == StopTimeUpdate.SKIPPED || place.cancelled == true,
            )
        }

        /** True when a stop of the trip is at its [place] at the same scheduled time. */
        fun matches(place: Place): Boolean =
            place.scheduledDeparture?.let { it in departures } == true || place.scheduledArrival?.let { it in arrivals } == true
    }

    private val trips: Map<String, List<Trip>> =
        feed.entity
            .mapNotNull { it.tripUpdate }
            .mapNotNull { tu ->
                val number = SncfTrains.feedNumber(tu.trip.tripId) ?: return@mapNotNull null
                number to
                    Trip(
                        cancelled = tu.trip.scheduleRelationship == TripDescriptor.CANCELED,
                        departures = tu.stopTimeUpdate.bySchedule { it.departure },
                        arrivals = tu.stopTimeUpdate.bySchedule { it.arrival },
                    )
            }.groupBy({ it.first }, { it.second })

    /**
     * [leg] with the real time of its trip, null when no trip of the feed, or more than one, matches one of its stops: all
     * its stops cancelled when the trip is.
     */
    fun patch(leg: Leg): Leg? {
        val number = SncfTrains.number(leg.tripShortName) ?: return null
        val places = listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to
        val trip = trips[number]?.filter { trip -> places.any(trip::matches) }?.singleOrNull() ?: return null
        val from = trip.withRealTime(leg.from)
        val to = trip.withRealTime(leg.to)
        return leg.copy(
            realTime = true,
            cancelled = trip.cancelled || leg.cancelled == true,
            from = from,
            to = to,
            intermediateStops = leg.intermediateStops?.map(trip::withRealTime),
            startTime = from.departure ?: leg.startTime,
            endTime = to.arrival ?: leg.endTime,
        )
    }

    /** [stopTime] with the real time of its trip, null when no trip of the feed, or more than one, matches. */
    fun patch(stopTime: StopTime): StopTime? {
        val number = SncfTrains.number(stopTime.tripShortName) ?: return null
        val departure = stopTime.place.scheduledDeparture
        val arrival = stopTime.place.scheduledArrival
        val trip =
            trips[number]
                ?.filter { if (departure != null) departure in it.departures else arrival != null && arrival in it.arrivals }
                ?.singleOrNull()
                ?: return null
        val update = departure?.let { trip.departures[it] } ?: trip.arrivals.getValue(checkNotNull(arrival))
        return stopTime.copy(
            realTime = true,
            cancelled = stopTime.cancelled || update.scheduleRelationship == StopTimeUpdate.SKIPPED,
            tripCancelled = stopTime.tripCancelled || trip.cancelled,
            place = trip.withRealTime(stopTime.place),
            nextStops = stopTime.nextStops?.map(trip::withRealTime),
            previousStops = stopTime.previousStops?.map(trip::withRealTime),
        )
    }

    private companion object {
        fun StopTimeEvent.estimated(): Instant? = time.takeIf { it != 0L }?.let(Instant::fromEpochSeconds)

        fun StopTimeEvent.scheduled(): Instant? = time.takeIf { it != 0L }?.let { Instant.fromEpochSeconds(it - delay) }

        /** Updates by scheduled time of [event]; a time shared by several stops of the trip matches none of them. */
        fun List<StopTimeUpdate>.bySchedule(event: (StopTimeUpdate) -> StopTimeEvent?): Map<Instant, StopTimeUpdate> =
            mapNotNull { u -> event(u)?.scheduled()?.let { it to u } }
                .groupBy({ it.first }, { it.second })
                .mapNotNull { (time, updates) -> updates.singleOrNull()?.let { time to it } }
                .toMap()
    }
}
