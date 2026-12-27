package org.litote.motis.mcp.realtime

import io.ktor.client.HttpClient
import org.litote.motis.client.model.Place
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Real time of the Trenitalia trains in France (Paris - Lyon - Marseille, Paris - Milan), from the open
 * [GTFS-RT trip updates of Trenitalia France](https://transport.data.gouv.fr/datasets/horaires-des-trains-trenitalia-france).
 *
 * Transitous has this feed, but MOTIS does not find the trips it merged with those of the Italian feed, which has no real
 * time in France: the trip updates give their start in UTC, the merged trips have it in local time. A trip is matched by
 * its train number (the route of the French feed) and its service date, its stops by scheduled time: the stop ids of the
 * two feeds are not the same.
 *
 * The `time` of the events of this feed is the scheduled one, the delay only in `delay`, against the specification (the
 * estimated time): both are accepted.
 */
class TrenitaliaRealtimeOverlay(
    httpClient: HttpClient,
    userAgent: String?,
    url: String = FEED_URL,
    timeSource: TimeSource = TimeSource.Monotonic,
    clock: Clock = Clock.System,
) : TrainDelayOverlay("Trenitalia France GTFS-RT", httpClient, url, userAgent, timeSource, clock) {
    /** The French feed does not have the trains in Italy only: it is not downloaded for them. */
    override fun covers(tripId: String, places: List<Place>): Boolean = TRIP.containsMatchIn(tripId) && places.any { it.tz == FRANCE }

    override fun read(feed: FeedMessage): TrainDelays = TrenitaliaDelays(feed)

    companion object {
        const val FEED_URL: String = "https://proxy.transport.data.gouv.fr/resource/trenitalia-gtfs-rt"
        private const val FRANCE: String = "Europe/Paris"

        /** e.g. `20261227_18:30_it-trenitalia_680083_0_68-6119-404C-0083`. */
        private val TRIP: Regex = Regex("""^\d{8}_\d{2}:\d{2}_(it-trenitalia|fr-horaires-des-trains-trenitalia-france)_""")
    }
}

private class TrenitaliaDelays(feed: FeedMessage) : TrainDelays {
    private class Trip(val cancelled: Boolean, val arrivals: Map<Instant, StopDelay>, val departures: Map<Instant, StopDelay>)

    /** By train number and service date (`YYYYMMDD`). */
    private val trips: Map<Pair<String, String>, Trip> =
        feed.entity
            .mapNotNull { it.tripUpdate }
            .filter { it.isRunning(Instant.fromEpochSeconds(feed.header.timestamp)) }
            .associate { tu ->
                (tu.trip.routeId to tu.trip.startDate) to
                    Trip(
                        cancelled = tu.trip.scheduleRelationship == TripDescriptor.CANCELED,
                        arrivals = tu.stopTimeUpdate.bySchedule { it.arrival },
                        departures = tu.stopTimeUpdate.bySchedule { it.departure },
                    )
            }

    override fun of(tripId: String, number: String?, places: List<Place>): TripDelays? {
        val trip = trips[number.orEmpty() to tripId.substringBefore('_')] ?: return null
        // a stop missing in the French feed (in Italy) keeps the delay of the one before
        var last: StopDelay? = null
        val stops =
            places.map { place ->
                val known = place.scheduledDeparture?.let { trip.departures[it] } ?: place.scheduledArrival?.let { trip.arrivals[it] }
                known?.also { last = it.copy(arrival = it.departure, cancelled = false) } ?: last
            }
        return TripDelays(trip.cancelled, stops)
    }

    private companion object {
        /**
         * The feed has all the trains of the day and of the next one, without delay until they are followed: such a train is
         * not said on time before the hour of its departure.
         */
        private val FOLLOWED: Duration = 1.hours

        fun TripUpdate.isRunning(now: Instant): Boolean {
            val events = stopTimeUpdate.flatMap { listOfNotNull(it.arrival, it.departure) }
            return trip.scheduleRelationship == TripDescriptor.CANCELED ||
                events.any { it.delay != 0L } ||
                stopTimeUpdate.any { it.scheduleRelationship == StopTimeUpdate.SKIPPED } ||
                events.minOfOrNull { it.time }?.let { Instant.fromEpochSeconds(it) <= now + FOLLOWED } == true
        }

        /** Delays by scheduled time of [event]: its time, or its time without its delay if the feed gives the estimated one. */
        fun List<StopTimeUpdate>.bySchedule(event: (StopTimeUpdate) -> StopTimeEvent?): Map<Instant, StopDelay> {
            val timed = filter { (event(it)?.time ?: 0L) != 0L }
            fun by(time: (StopTimeEvent) -> Long) = timed.associate { Instant.fromEpochSeconds(time(event(it)!!)) to it.toDelay() }
            return by { it.time - it.delay } + by { it.time }
        }

        fun StopTimeUpdate.toDelay(): StopDelay {
            val arrival = (arrival ?: departure)?.delay ?: 0L
            return StopDelay(
                arrival = arrival.seconds,
                departure = (departure?.delay ?: arrival).seconds,
                cancelled = scheduleRelationship == StopTimeUpdate.SKIPPED,
            )
        }
    }
}
