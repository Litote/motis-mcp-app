package org.litote.motis.mcp.realtime

import io.ktor.client.HttpClient
import org.litote.motis.client.model.Place
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.toKotlinInstant

/**
 * Real time of the high speed and long distance trains of Renfe, in Spain and to France (AVE Barcelona - Lyon, Madrid -
 * Marseille), from the open
 * [GTFS-RT trip updates of Renfe](https://data.renfe.com/dataset/horarios-viaje-alta-velocidad-larga-media-distancia).
 *
 * Transitous has this feed, but Renfe renames its trips every night, after Transitous imported them: most are not found
 * ([transitous#2432](https://github.com/public-transport/transitous/issues/2432)). A trip id is the train number (5
 * digits), a digit for its variant (the same train sold to several destinations) and the first day of its timetable, the
 * only part renamed: a trip is matched by train number, for the run of the train at the time of the feed.
 *
 * The feed gives one delay by train, now, for its stops to come. Its `time` is the last passage recorded, an hour early,
 * not the time at the stop: it is not used. A train missing from the feed is left without real time, not said on time.
 */
class RenfeRealtimeOverlay(
    httpClient: HttpClient,
    userAgent: String?,
    url: String = FEED_URL,
    timeSource: TimeSource = TimeSource.Monotonic,
    clock: Clock = Clock.System,
) : TrainDelayOverlay("Renfe GTFS-RT", httpClient, url, userAgent, timeSource, clock) {
    override fun covers(tripId: String, places: List<Place>): Boolean = RenfeTrip.parse(tripId) != null

    override fun read(feed: FeedMessage): TrainDelays = RenfeDelays(feed)

    companion object {
        const val FEED_URL: String = "https://gtfsrt.renfe.com/trip_updates_LD.pb"
    }
}

/** Trip of Renfe in Transitous: its train number and [variant] (`097253`), and the departure of its first stop. */
private class RenfeTrip(val variant: String, val start: Instant) {
    val number: String get() = variant.dropLast(1)

    companion object {
        /** e.g. `20261227_17:32_es-RENFE-Larga-Distancia-y-AVE_0972532026-12-24`. */
        private val TRIP: Regex =
            Regex("""^(\d{8})_(\d{2}):(\d{2})_(?:es-RENFE-Larga-Distancia-y-AVE|fr-horaires-ave-espagne-france)_(\d{6})\d{4}-\d{2}-\d{2}""")
        private val MADRID: ZoneId = ZoneId.of("Europe/Madrid")

        fun parse(tripId: String): RenfeTrip? {
            val (date, hour, minute, variant) = TRIP.find(tripId)?.destructured ?: return null
            val time = LocalTime.of(hour.toInt() % 24, minute.toInt())
            val day = LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE).plusDays(hour.toLong() / 24)
            return RenfeTrip(variant, day.atTime(time).atZone(MADRID).toInstant().toKotlinInstant())
        }
    }
}

private class RenfeDelays(feed: FeedMessage) : TrainDelays {
    private class Running(val variant: String, val delay: Duration, val recorded: Long)

    private val now: Instant = Instant.fromEpochSeconds(feed.header.timestamp)

    /** Trains running, by train number. */
    private val running: Map<String, List<Running>> =
        feed.entity
            .mapNotNull { it.tripUpdate }
            .filter { it.trip.scheduleRelationship != TripDescriptor.CANCELED }
            .mapNotNull { tu ->
                val event = tu.stopTimeUpdate.firstOrNull()?.let { it.arrival ?: it.departure } ?: return@mapNotNull null
                val delay = event.delay.seconds
                Running(tu.variant(), delay.coerceAtLeast(Duration.ZERO), event.time).takeIf { delay > -MAX_EARLY }
            }.groupBy { it.variant.dropLast(1) }

    private val cancelled: Set<String> =
        feed.entity
            .mapNotNull { it.tripUpdate }
            .filter { it.trip.scheduleRelationship == TripDescriptor.CANCELED }
            .map { it.variant() }
            .toSet()

    override fun of(tripId: String, number: String?, places: List<Place>): TripDelays? {
        val trip = RenfeTrip.parse(tripId) ?: return null
        if (trip.start <= now - LONGEST_RUN) return null
        if (trip.variant in cancelled && trip.start <= now + CANCELLED_AHEAD) {
            return TripDelays(cancelled = true, stops = places.map { null })
        }
        if (trip.start > now + FOLLOWED_AHEAD) return null
        val delay =
            running[trip.number]
                ?.let { trains -> trains.firstOrNull { it.variant == trip.variant } ?: trains.maxBy { it.recorded } }
                ?.delay
                ?: return null
        return TripDelays(
            cancelled = false,
            // the delay of the train now, not the one it had at the stops it left
            stops = places.map { place -> StopDelay(delay, delay).takeIf { place.scheduled()?.let { it + delay >= now - JUST_LEFT } == true } },
        )
    }

    private companion object {
        fun TripUpdate.variant(): String = trip.tripId.take(6)

        /** The runs of a train are a day apart: the one of the feed left at most [LONGEST_RUN] ago. */
        val LONGEST_RUN: Duration = 18.hours
        val FOLLOWED_AHEAD: Duration = 1.hours

        /** The cancellations stay in the feed for the day: not those of the day before for the trains of the next one. */
        val CANCELLED_AHEAD: Duration = 4.hours

        /** The feed has now and then a train hours early (the 00801, 5 h early before its departure). */
        val MAX_EARLY: Duration = 30.minutes
        val JUST_LEFT: Duration = 2.minutes
    }
}
