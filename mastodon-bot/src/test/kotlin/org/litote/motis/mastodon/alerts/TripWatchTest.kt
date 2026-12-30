package org.litote.motis.mastodon.alerts

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

private val DEPARTURE: Instant = Instant.parse("2026-12-10T10:00:00Z")
private val ARRIVAL: Instant = Instant.parse("2026-12-10T12:00:00Z")

class TripWatchTest {
    private fun stop(name: String, at: Instant, delay: Long = 0, cancelled: Boolean = false): RunStop {
        val expected = at.plus(Duration.ofMinutes(delay))
        return RunStop(name, name, "Europe/Paris", at, expected, at, expected, cancelled)
    }

    /** The train from Paris at 10:00 to Bordeaux at 12:00 and Dax at 13:00, late of [delay] minutes ([leaving] at Paris). */
    private fun run(delay: Long = 0, leaving: Long = 0, realTime: Boolean = true, cancelled: Set<String> = emptySet()) =
        Run(
            listOf(
                stop("Paris", DEPARTURE, leaving, "Paris" in cancelled),
                stop("Bordeaux", ARRIVAL, delay, "Bordeaux" in cancelled),
                stop("Dax", ARRIVAL.plusSeconds(3600), delay, "Dax" in cancelled),
            ),
            realTime,
        )

    private fun followed(name: String, at: Instant) = FollowedStop(name, name, at.epochSecond, "Europe/Paris")

    private val paris: FollowedStop = followed("Paris", DEPARTURE)
    private val bordeaux: FollowedStop = followed("Bordeaux", ARRIVAL)
    private val train: FollowedTrain = FollowedTrain("8414", "trip", origin = paris, destination = bordeaux)

    private fun at(time: String): Instant = Instant.parse("2026-12-10T$time:00Z")

    @Test
    fun `a train is watched from an hour before its departure, more often near its arrival`() {
        assertEquals(at("09:00"), TripWatch.firstCheck(train, at("07:12")))
        assertEquals(at("09:12"), TripWatch.firstCheck(train, at("09:12")))
        assertEquals(at("09:00"), TripWatch.check(train, run(), at("07:12")).nextAt)
        // the multiples of 5 minutes, of 2 minutes in the last 20
        assertEquals(at("10:15"), TripWatch.check(train, run(), at("10:12")).nextAt)
        assertEquals(at("11:44"), TripWatch.check(train, run(), at("11:42")).nextAt)
        // exactly 10 minutes before the arrival, late of 3 minutes
        assertEquals(at("11:53"), TripWatch.check(train, run(delay = 3), at("11:52")).nextAt)
    }

    @Test
    fun `a delay is told from 5 minutes, then when it changes by 5 minutes, back on time included`() {
        assertNull(TripWatch.check(train, run(delay = 4), at("10:30")).event)
        val late = TripWatch.check(train, run(delay = 6), at("10:35"))
        assertEquals(TripEvent.Late(bordeaux, 6, at("12:06"), leaving = false), late.event)
        assertEquals(1, late.train.sent)
        assertNull(TripWatch.check(late.train, run(delay = 10), at("10:40")).event)
        val later = TripWatch.check(late.train, run(delay = 11), at("10:45"))
        assertEquals(11, assertIs<TripEvent.Late>(later.event).minutes)
        val onTime = TripWatch.check(later.train, run(delay = 1), at("10:50"))
        assertEquals(TripEvent.OnTime(bordeaux, at("12:01"), leaving = false), onTime.event)
        assertNull(TripWatch.check(onTime.train, run(delay = 1), at("10:55")).event)
        // ahead of time: nothing
        assertNull(TripWatch.check(train, run(delay = -7), at("10:30")).event)
    }

    @Test
    fun `where the train is taken, its delay is told there until it left`() {
        val taken = train.copy(boarding = paris)
        val late = TripWatch.check(taken, run(delay = 20, leaving = 10), at("09:30"))
        assertEquals(TripEvent.Late(paris, 10, at("10:10"), leaving = true), late.event)
        // left: the delay at the destination, told only when it differs
        assertNull(TripWatch.check(late.train, run(delay = 12, leaving = 10), at("10:15")).event)
        assertEquals(TripEvent.Late(bordeaux, 20, at("12:20"), leaving = false), TripWatch.check(late.train, run(delay = 20, leaving = 10), at("10:15")).event)
        assertEquals(TripEvent.StopCancelled(paris), TripWatch.check(taken, run(cancelled = setOf("Paris")), at("09:30")).event)
    }

    @Test
    fun `the stop where the train is taken cancelled at the last moment is told, just after its departure too`() {
        val taken = train.copy(boarding = paris)
        assertEquals(at("09:50"), TripWatch.check(taken, run(), at("09:45")).nextAt)
        assertEquals(at("09:54"), TripWatch.check(taken, run(), at("09:52")).nextAt)
        assertEquals(at("10:05"), TripWatch.check(taken, run(), at("10:00")).nextAt)
        val cancelled = run(cancelled = setOf("Paris"))
        assertEquals(TripEvent.StopCancelled(paris), TripWatch.check(taken, cancelled, at("10:05")).event)
        // long after it: on its way
        assertNull(TripWatch.check(taken, cancelled, at("10:11")).event)
        // where it is taken not known: every 5 minutes
        assertEquals(at("09:55"), TripWatch.check(train, run(), at("09:52")).nextAt)
    }

    @Test
    fun `the arrival is told once, 10 minutes before it in real time`() {
        assertNull(TripWatch.check(train, run(delay = 4), at("11:52")).event)
        val arriving = TripWatch.check(train, run(delay = 4), at("11:54"))
        assertEquals(TripEvent.Arriving(bordeaux, 10, at("12:04"), TripEvent.Source.REAL_TIME), arriving.event)
        assertNull(TripWatch.check(arriving.train, run(delay = 4), at("11:56")).event)
        // a delay after it is told, then nothing once arrived
        assertIs<TripEvent.Late>(TripWatch.check(arriving.train, run(delay = 12), at("11:58")).event)
        val over = TripWatch.check(arriving.train, run(delay = 4), at("12:04"))
        assertNull(over.event)
        assertNull(over.nextAt)
        // by the timetable, said so
        assertEquals(TripEvent.Source.TIMETABLE, assertIs<TripEvent.Arriving>(TripWatch.check(train, run(realTime = false), at("11:50")).event).source)
    }

    /** The checks at each of [times] without real time, from [from]. */
    private fun blind(from: FollowedTrain, vararg times: String): List<TripWatch.Check> {
        var followed = from
        return times.map { time -> TripWatch.check(followed, run(realTime = false), at(time)).also { followed = it.train } }
    }

    @Test
    fun `a train running without real time is told once, not before its departure`() {
        val before = blind(train, "09:40", "09:45", "09:50", "09:55")
        assertEquals(listOf(null, null, null, null), before.map { it.event })
        val running = blind(before.last().train, "10:00", "10:05")
        assertEquals(listOf(TripEvent.NoRealTime(bordeaux, ARRIVAL), null), running.map { it.event })
        assertEquals(TripEvent.Source.TIMETABLE, assertIs<TripEvent.Arriving>(blind(running.last().train, "11:50").single().event).source)
        // the real time comes: its delay is told
        assertIs<TripEvent.Late>(TripWatch.check(running.last().train, run(delay = 12), at("10:10")).event)
    }

    @Test
    fun `the real time lost is not a train on time again, its last delay kept`() {
        val late = TripWatch.check(train, run(delay = 12), at("10:30")).train
        val lost = blind(late, "10:35", "10:40", "10:45", "10:50")
        assertEquals(listOf(null, null, TripEvent.RealTimeLost(bordeaux, at("12:12")), null), lost.map { it.event })
        // 10 minutes before the arrival late of 12 minutes, not the one of the timetable
        assertNull(blind(lost.last().train, "11:52").single().event)
        assertEquals(TripEvent.Arriving(bordeaux, 10, at("12:12"), TripEvent.Source.LAST_KNOWN), blind(lost.last().train, "12:02").single().event)
        // missing for a moment only: still the real time
        val moment = blind(late, "12:02").single()
        assertEquals(TripEvent.Source.REAL_TIME, assertIs<TripEvent.Arriving>(moment.event).source)
        // back, on time
        assertIs<TripEvent.OnTime>(TripWatch.check(lost.last().train, run(), at("10:55")).event)
    }

    @Test
    fun `without any answer, a train is followed as without real time, until its arrival`() {
        assertIs<TripEvent.Arriving>(TripWatch.blind(train, at("11:50")).event)
        assertNull(TripWatch.blind(train.copy(reminded = true), at("12:00")).nextAt)
    }

    @Test
    fun `a train or a stop cancelled ends its alert`() {
        val train1 = TripWatch.check(train, run(cancelled = setOf("Paris", "Bordeaux", "Dax")), at("09:30"))
        assertEquals(TripEvent.Cancelled, train1.event)
        assertNull(train1.nextAt)
        val stop = TripWatch.check(train, run(cancelled = setOf("Bordeaux")), at("10:30"))
        assertEquals(TripEvent.StopCancelled(bordeaux), stop.event)
        assertNull(stop.nextAt)
        // after the stop where it is left: nothing
        assertNull(TripWatch.check(train, run(cancelled = setOf("Dax")), at("10:30")).event)
    }

    @Test
    fun `a train not found is given up after three checks in a row`() {
        val first = TripWatch.missed(train, at("10:30"))
        assertNull(first.event)
        assertEquals(at("10:35"), first.nextAt)
        // found again: counted from the start
        assertEquals(0, TripWatch.check(first.train, run(), at("10:35")).train.misses)
        val last = TripWatch.missed(TripWatch.missed(first.train, at("10:35")).train, at("10:40"))
        assertEquals(TripEvent.Lost, last.event)
        assertNull(last.nextAt)
    }

    @Test
    fun `the messages are bounded, the arrival always told`() {
        val told = train.copy(sent = TripWatch.MAX_MESSAGES - 1)
        assertNull(TripWatch.check(told, run(delay = 40), at("10:30")).event)
        assertIs<TripEvent.Arriving>(TripWatch.check(told, run(delay = 40), at("12:31")).event)
    }

    @Test
    fun `a train by night, its timetable changed`() {
        // 5 minutes later in the new timetable: found by its stop
        val moved = train.copy(destination = bordeaux.copy(time = bordeaux.time - 300))
        assertEquals(5, assertIs<TripEvent.Late>(TripWatch.check(moved, run(), at("10:30")).event).minutes)
        // no longer a stop of this train
        assertEquals(1, TripWatch.check(train.copy(destination = followed("Pau", at("12:30"))), run(), at("10:30")).train.misses)
    }
}
