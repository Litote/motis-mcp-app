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

    /** The train at [stop] in [minutes], at [expected], known from [source]. */
    data class Arriving(val stop: FollowedStop, val minutes: Int, val expected: Instant, val source: Source) : TripEvent

    /** Where the time of an arrival comes from: the real time, the last one known, or the timetable. */
    enum class Source { REAL_TIME, LAST_KNOWN, TIMETABLE }

    /** No real time of the train, never known, although it runs: at [stop] at [expected] by the timetable, its delays not told. */
    data class NoRealTime(val stop: FollowedStop, val expected: Instant) : TripEvent

    /** No more real time of the train: at [stop] at [expected] by the last one known, its delays no longer told. */
    data class RealTimeLost(val stop: FollowedStop, val expected: Instant) : TripEvent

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

    /** The checks in a row without real time after which it is told: not a feed late for a moment. */
    const val MAX_BLIND: Int = 3

    private val STEP: Duration = Duration.ofMinutes(5)

    /** Near the arrival, for [CLOSE] before it. */
    private val CLOSE_STEP: Duration = Duration.ofMinutes(2)
    private val CLOSE: Duration = Duration.ofMinutes(20)

    /** Near the departure too, for [BOARDING] before it: a stop cancelled at the last moment told in time. */
    private val BOARDING: Duration = Duration.ofMinutes(10)

    /** The stop where the train is taken cancelled is still told this long after its departure: a check, and a second try. */
    private val AFTER_BOARDING: Duration = Duration.ofMinutes(10)

    /** When a train followed at [now] is first checked. */
    fun firstCheck(train: FollowedTrain, now: Instant): Instant = maxOf(now, Instant.ofEpochSecond(train.start.time).minus(BEFORE_DEPARTURE))

    /** The check of [followed] at [now], [run] being its train as it runs. */
    fun check(followed: FollowedTrain, run: Run, now: Instant): Check {
        if (run.stops.isNotEmpty() && run.stops.all { it.cancelled }) return over(followed, TripEvent.Cancelled)
        val destination = run.find(followed.destination, leaving = false)
        val arrival = destination?.arrival ?: return missed(followed, now)
        val boarding = followed.boarding?.let { run.find(it, leaving = true) }
        val departure = boarding?.departure
        if (departure != null && now <= departure.plus(AFTER_BOARDING) && boarding.cancelled) return over(followed, TripEvent.StopCancelled(followed.start))
        if (destination.cancelled) return over(followed, TripEvent.StopCancelled(followed.destination))
        // the times of the timetable are not a train on time: its delay is not known
        if (!run.realTime) return blind(followed, now)
        val seen =
            followed.copy(
                misses = 0,
                blind = 0,
                blindTold = false,
                arrivalDelay = delay(followed.destination, arrival),
                departureDelay = departure?.let { delay(followed.start, it) } ?: followed.departureDelay,
            )
        return told(seen, now)
    }

    /**
     * The check of [followed] at [now] without its real time, or without any answer: its delays last known kept, none told
     * on time again. Told once, after [MAX_BLIND] checks in a row, the train running; its arrival still is.
     */
    fun blind(followed: FollowedTrain, now: Instant): Check = told(followed.copy(misses = 0, blind = followed.blind + 1), now)

    /** What to tell of [train], from its delays known. */
    private fun told(train: FollowedTrain, now: Instant): Check {
        val arrival = expected(train.destination, train.arrivalDelay)
        val departure = train.boarding?.let { expected(it, train.departureDelay) }
        val aboard = departure == null || departure <= now
        if (aboard && arrival <= now) return over(train, null)
        // where it is taken, until it left; then where it is left
        val [stop, time] = if (aboard) train.destination to arrival else train.start to departure
        val delay = maxOf(0, (if (aboard) train.arrivalDelay else train.departureDelay) ?: 0)
        val [next, event] =
            when {
                aboard && !train.reminded && Duration.between(now, arrival) <= REMINDER -> arriving(train, arrival, delay, now)
                train.sent >= MAX_MESSAGES - 1 -> train to null
                train.blind > 0 -> withoutRealTime(train, arrival, now)
                kotlin.math.abs(delay - train.announced) < DELAY_STEP -> train to null
                delay >= DELAY_STEP -> train.copy(announced = delay) to TripEvent.Late(stop, delay, time, leaving = !aboard)
                else -> train.copy(announced = 0) to TripEvent.OnTime(stop, time, leaving = !aboard)
            }
        val after = if (event == null) next else next.copy(sent = next.sent + 1)
        return Check(after, event, nextCheck(after, departure, arrival, now))
    }

    /** The [arrival] near of [train], [delay] late, said with where its time comes from. */
    private fun arriving(train: FollowedTrain, arrival: Instant, delay: Int, now: Instant): Pair<FollowedTrain, TripEvent> {
        val source =
            when {
                train.arrivalDelay == null -> TripEvent.Source.TIMETABLE
                train.blind >= MAX_BLIND -> TripEvent.Source.LAST_KNOWN
                else -> TripEvent.Source.REAL_TIME
            }
        // the real time missing is told by this message
        val blindTold = train.blindTold || source != TripEvent.Source.REAL_TIME
        return train.copy(reminded = true, announced = delay, blindTold = blindTold) to
            TripEvent.Arriving(train.destination, maxOf(1, minutes(Duration.between(now, arrival))), arrival, source)
    }

    /** The real time of [train] missing: told once, after [MAX_BLIND] checks in a row, from its departure. */
    private fun withoutRealTime(train: FollowedTrain, arrival: Instant, now: Instant): Pair<FollowedTrain, TripEvent?> {
        val running = now >= Instant.ofEpochSecond(train.start.time)
        if (train.blind < MAX_BLIND || train.blindTold || !running) return train to null
        val event = if (train.arrivalDelay == null) TripEvent.NoRealTime(train.destination, arrival) else TripEvent.RealTimeLost(train.destination, arrival)
        return train.copy(blindTold = true) to event
    }

    private fun delay(stop: FollowedStop, expected: Instant): Int = minutes(Duration.between(Instant.ofEpochSecond(stop.time), expected))

    /** The time at [stop] with the [delay] last known, else the one of the timetable. */
    private fun expected(stop: FollowedStop, delay: Int?): Instant = Instant.ofEpochSecond(stop.time).plus(Duration.ofMinutes((delay ?: 0).toLong()))

    /** The check of [followed] at [now], its train not found: given up after [MAX_MISSES] in a row. */
    fun missed(followed: FollowedTrain, now: Instant): Check {
        val misses = followed.misses + 1
        return if (misses >= MAX_MISSES) over(followed, TripEvent.Lost) else Check(followed.copy(misses = misses), null, step(now, STEP))
    }

    private fun over(followed: FollowedTrain, event: TripEvent?): Check = Check(followed, event, null)

    private fun nextCheck(train: FollowedTrain, departure: Instant?, arrival: Instant, now: Instant): Instant {
        val first = firstCheck(train, now)
        if (first > now) return first
        val leaving = departure != null && now < departure && Duration.between(now, departure) <= BOARDING
        val next = step(now, if (leaving || Duration.between(now, arrival) <= CLOSE) CLOSE_STEP else STEP)
        val reminder = arrival.minus(REMINDER)
        return if (!train.reminded && reminder > now) minOf(next, reminder) else next
    }

    /** The next multiple of [step] after [now]: the accounts following a train check it at the same time, in one call. */
    fun step(now: Instant, step: Duration): Instant = Instant.ofEpochSecond((now.epochSecond / step.seconds + 1) * step.seconds)

    private fun minutes(duration: Duration): Int = Math.round(duration.toSeconds() / 60.0).toInt()
}
