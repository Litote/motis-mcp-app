package org.litote.motis.mastodon.alerts

import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.PlaceDto
import java.time.Duration
import java.time.Instant

/** A stop of a train as it runs: its times of the timetable and those expected, null where it does not arrive or leave. */
class RunStop(
    val name: String,
    val stopId: String?,
    val zone: String?,
    val scheduledArrival: Instant?,
    val arrival: Instant?,
    val scheduledDeparture: Instant?,
    val departure: Instant?,
    val cancelled: Boolean,
) {
    /** This stop as kept for a train followed: by its scheduled arrival, or departure with [leaving]; null without this time. */
    fun followed(leaving: Boolean): FollowedStop? =
        (if (leaving) scheduledDeparture else scheduledArrival)?.let { FollowedStop(name, stopId, it.epochSecond, zone) }

    companion object {
        fun of(place: PlaceDto): RunStop {
            fun instant(time: String?): Instant? = time?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val scheduledArrival = instant(place.scheduledArrival)
            val scheduledDeparture = instant(place.scheduledDeparture)
            return RunStop(
                name = place.name,
                stopId = place.stopId,
                zone = place.tz,
                scheduledArrival = scheduledArrival,
                arrival = instant(place.arrival) ?: scheduledArrival,
                scheduledDeparture = scheduledDeparture,
                departure = instant(place.departure) ?: scheduledDeparture,
                cancelled = place.cancelled == true,
            )
        }
    }
}

/** A train as it runs: its [stops] in order, and whether it has [realTime]. */
class Run(val stops: List<RunStop>, val realTime: Boolean) {
    /** The stop [followed]: at its scheduled time, at this stop if several have it; else, its timetable changed, by its id. */
    fun find(followed: FollowedStop, leaving: Boolean): RunStop? {
        val atTime = stops.filter { (if (leaving) it.scheduledDeparture else it.scheduledArrival)?.epochSecond == followed.time }
        return atTime.firstOrNull { it.stopId == followed.stopId }
            ?: atTime.firstOrNull()
            ?: stops.firstOrNull { it.stopId != null && it.stopId == followed.stopId && (if (leaving) it.departure else it.arrival) != null }
    }

    companion object {
        /** The stops in the order of the index of the stop asked of `trip_details`. */
        fun of(itinerary: ItineraryDto): Run {
            val legs = itinerary.legs.filter { it.tripId != null }
            return Run(legs.flatMap { leg -> listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to }.map(RunStop::of), legs.any { it.realTime })
        }
    }
}

/** What an account is told of a train it follows. */
sealed interface TripEvent {
    /** The train late of [minutes] at [stop], expected at [expected]: where it is taken with [leaving], else where it is left. */
    data class Late(val stop: FollowedStop, val minutes: Int, val expected: Instant, val leaving: Boolean) : TripEvent

    /** The train on time again at [stop], after a delay told. */
    data class OnTime(val stop: FollowedStop, val expected: Instant, val leaving: Boolean) : TripEvent

    /** The whole train cancelled. */
    data object Cancelled : TripEvent

    /** The train no longer stopping at [stop]. */
    data class StopCancelled(val stop: FollowedStop) : TripEvent

    /** The train at [stop] in [minutes], at [expected]: by the timetable without [realTime]. */
    data class Arriving(val stop: FollowedStop, val minutes: Int, val expected: Instant, val realTime: Boolean) : TripEvent

    /** The train no longer in the timetables. */
    data object Lost : TripEvent
}

/**
 * What to tell of a train followed, from what was told already and the train as it runs, and when to look again: without
 * any call, nor clock.
 */
object TripWatch {
    /** What a check gives: the [event] to tell if any, the [train] once told, and the next check, null when it is over. */
    class Check(val train: FollowedTrain, val event: TripEvent?, val nextAt: Instant?)

    /** The checks start this long before the departure. */
    val BEFORE_DEPARTURE: Duration = Duration.ofHours(1)

    /** The arrival is told this long before it. */
    val REMINDER: Duration = Duration.ofMinutes(10)

    /** The least change of a delay told, in minutes, and the least delay told first. */
    const val DELAY_STEP: Int = 5

    /** Messages of a train followed at most, the last one kept for its arrival or its cancellation. */
    const val MAX_MESSAGES: Int = 10

    /** The checks in a row not finding the train after which it is lost. */
    const val MAX_MISSES: Int = 3

    private val STEP: Duration = Duration.ofMinutes(5)

    /** Near the arrival, for [CLOSE] before it. */
    private val CLOSE_STEP: Duration = Duration.ofMinutes(2)
    private val CLOSE: Duration = Duration.ofMinutes(20)

    /** When a train followed at [now] is first checked. */
    fun firstCheck(train: FollowedTrain, now: Instant): Instant = maxOf(now, Instant.ofEpochSecond(train.start.time).minus(BEFORE_DEPARTURE))

    /** The check of [followed] at [now], [run] being its train as it runs. */
    fun check(followed: FollowedTrain, run: Run, now: Instant): Check {
        if (run.stops.isNotEmpty() && run.stops.all { it.cancelled }) return over(followed, TripEvent.Cancelled)
        val destination = run.find(followed.destination, leaving = false)
        val arrival = destination?.arrival ?: return missed(followed, now)
        val boarding = followed.boarding?.let { run.find(it, leaving = true) }
        val departure = boarding?.departure
        val aboard = departure == null || departure <= now
        if (!aboard && boarding.cancelled) return over(followed, TripEvent.StopCancelled(followed.start))
        if (destination.cancelled) return over(followed, TripEvent.StopCancelled(followed.destination))
        if (aboard && arrival <= now) return over(followed, null)
        val found = followed.copy(misses = 0)
        val remaining = Duration.between(now, arrival)
        // where it is taken, until it left; then where it is left
        val [stop, expected] = if (aboard) followed.destination to arrival else followed.start to departure
        val delay = maxOf(0, minutes(Duration.between(Instant.ofEpochSecond(stop.time), expected)))
        val told =
            when {
                aboard && !followed.reminded && remaining <= REMINDER -> {
                    val event = TripEvent.Arriving(followed.destination, maxOf(1, minutes(remaining)), arrival, run.realTime)
                    found.copy(reminded = true, announced = delay) to event
                }
                kotlin.math.abs(delay - followed.announced) < DELAY_STEP || followed.sent >= MAX_MESSAGES - 1 -> found to null
                delay >= DELAY_STEP -> found.copy(announced = delay) to TripEvent.Late(stop, delay, expected, leaving = !aboard)
                else -> found.copy(announced = 0) to TripEvent.OnTime(stop, expected, leaving = !aboard)
            }
        val [train, event] = told
        val next = if (event == null) train else train.copy(sent = train.sent + 1)
        return Check(next, event, nextCheck(next, arrival, now))
    }

    /** The check of [followed] at [now], its train not found: given up after [MAX_MISSES] in a row. */
    fun missed(followed: FollowedTrain, now: Instant): Check {
        val misses = followed.misses + 1
        return if (misses >= MAX_MISSES) over(followed, TripEvent.Lost) else Check(followed.copy(misses = misses), null, step(now, STEP))
    }

    private fun over(followed: FollowedTrain, event: TripEvent?): Check = Check(followed, event, null)

    private fun nextCheck(train: FollowedTrain, arrival: Instant, now: Instant): Instant {
        val first = firstCheck(train, now)
        if (first > now) return first
        val next = step(now, if (Duration.between(now, arrival) <= CLOSE) CLOSE_STEP else STEP)
        val reminder = arrival.minus(REMINDER)
        return if (!train.reminded && reminder > now) minOf(next, reminder) else next
    }

    /** The next multiple of [step] after [now]: the accounts following a train check it at the same time, in one call. */
    fun step(now: Instant, step: Duration): Instant = Instant.ofEpochSecond((now.epochSecond / step.seconds + 1) * step.seconds)

    private fun minutes(duration: Duration): Int = Math.round(duration.toSeconds() / 60.0).toInt()
}
