package org.litote.motis.mcp.realtime

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.sncf.decodeGtfsRt
import org.litote.motis.mcp.realtime.sncf.feedTime
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/** Delays of a train at one of its stops; [cancelled] when the train does not call there. */
internal data class StopDelay(val arrival: Duration, val departure: Duration, val cancelled: Boolean = false)

/** Delays of a trip at each stop asked, null where they are not known; [cancelled] when the whole trip is. */
internal class TripDelays(val cancelled: Boolean, val stops: List<StopDelay?>)

/** Delays of the trains of a feed. */
internal fun interface TrainDelays {
    /**
     * Delays of the MOTIS trip [tripId], of train number [number], at its stops [places] in their order; null when the feed
     * does not have it.
     */
    fun of(tripId: String, number: String?, places: List<Place>): TripDelays?
}

/**
 * Real time of the trains of an operator from its own GTFS-RT trip updates, for those without real time in MOTIS. Only
 * the delays are read from the feed, applied to the scheduled times of MOTIS: the operators give the times their own way.
 *
 * The feed (some kB) is downloaded at most once a minute, only for results with trains it may have, always by a call
 * waiting for it: a Lambda instance may be frozen in the middle of a background download. A feed that fails, is too slow
 * or no longer updated is not used for 5 minutes.
 */
abstract class TrainDelayOverlay internal constructor(
    final override val source: String,
    private val httpClient: HttpClient,
    private val url: String,
    private val userAgent: String?,
    timeSource: TimeSource,
    private val clock: Clock,
) : RealtimeOverlay {
    private val feed: CachedFeed<TrainDelays> =
        CachedFeed(source, ttl = 1.minutes, timeout = 3.seconds, timeSource, staleFor = Duration.ZERO) { read(fetch()) }

    /** True when the feed may have the trip [tripId], through [places] among others. */
    internal abstract fun covers(tripId: String, places: List<Place>): Boolean

    internal abstract fun read(feed: FeedMessage): TrainDelays

    override suspend fun patch(stopTimes: List<StopTime>): Map<Int, StopTime> {
        val candidates = stopTimes.withIndex().filter { (_, st) -> !st.realTime && covers(st.tripId, st.places()) }
        if (candidates.isEmpty()) return emptyMap()
        val delays = feed.get() ?: return emptyMap()
        val patched = candidates.mapNotNull { (i, st) -> delays.patch(st)?.let { i to it } }.toMap()
        logger.info { "$source: ${candidates.size} stop times without real time, ${patched.size} with delays" }
        return patched
    }

    override suspend fun patch(leg: Leg): Leg? {
        val tripId = leg.tripId ?: return null
        val places = listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to
        if (leg.realTime || !covers(tripId, places)) return null
        val trip = feed.get()?.of(tripId, leg.tripShortName, places) ?: return null
        if (!trip.cancelled && trip.stops.all { it == null }) return null
        val patched = trip.applyTo(places)
        return leg.copy(
            realTime = true,
            cancelled = trip.cancelled || leg.cancelled == true,
            from = patched.first(),
            to = patched.last(),
            intermediateStops = leg.intermediateStops?.let { patched.subList(1, patched.size - 1) },
            startTime = patched.first().departure ?: leg.startTime,
            endTime = patched.last().arrival ?: leg.endTime,
        )
    }

    private suspend fun fetch(): FeedMessage {
        val response = httpClient.get(url) { userAgent?.let { header(HttpHeaders.UserAgent, it) } }
        check(response.status.isSuccess()) { "$source answered ${response.status}" }
        val message = decodeGtfsRt(response.bodyAsBytes())
        val age = clock.now() - message.feedTime()
        check(age < MAX_AGE) { "$source no longer updated: feed of ${message.feedTime()}" }
        logger.info { "$source: ${message.entity.size} trips (feed of ${message.feedTime()})" }
        return message
    }

    private companion object {
        val MAX_AGE: Duration = 15.minutes
    }
}

/** Stops of the trip of this stop time, in their order, as far as they are known. */
private fun StopTime.places(): List<Place> = previousStops.orEmpty() + place + nextStops.orEmpty()

/** [stopTime] with the delays of its trip, null when they are not known at its stop. */
private fun TrainDelays.patch(stopTime: StopTime): StopTime? {
    val places = stopTime.places()
    val at = stopTime.previousStops.orEmpty().size
    val trip = of(stopTime.tripId, stopTime.tripShortName, places) ?: return null
    if (!trip.cancelled && trip.stops[at] == null) return null
    val patched = trip.applyTo(places)
    return stopTime.copy(
        realTime = true,
        cancelled = stopTime.cancelled || trip.stops[at]?.cancelled == true,
        tripCancelled = stopTime.tripCancelled || trip.cancelled,
        place = patched[at],
        previousStops = stopTime.previousStops?.let { patched.subList(0, at) },
        nextStops = stopTime.nextStops?.let { patched.subList(at + 1, patched.size) },
    )
}

private fun TripDelays.applyTo(places: List<Place>): List<Place> =
    places.zip(stops) { place, delay ->
        place.copy(
            arrival = delay?.let { place.scheduledArrival?.plus(it.arrival) } ?: place.arrival,
            // a train never leaves early
            departure = delay?.let { place.scheduledDeparture?.plus(it.departure.coerceAtLeast(Duration.ZERO)) } ?: place.departure,
            cancelled = cancelled || delay?.cancelled == true || place.cancelled == true,
        )
    }

internal fun Place.scheduled(): Instant? = scheduledDeparture ?: scheduledArrival
