package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.LegDto
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.TrainDto
import org.litote.motis.mcp.dto.TripResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TripTextTest {
    private val fr: Messages = Messages.of("fr")

    private fun stop(
        name: String,
        scheduled: String,
        expected: String = scheduled,
        track: String? = null,
        cancelled: Boolean? = null,
        last: Boolean = false,
    ) = PlaceDto(
        name = name,
        lat = 48.84,
        lon = 2.36,
        track = track,
        arrival = expected.takeIf { last },
        scheduledArrival = scheduled.takeIf { last },
        departure = expected.takeUnless { last },
        scheduledDeparture = scheduled.takeUnless { last },
        cancelled = cancelled,
        tz = "Europe/Paris",
    )

    private fun trip(
        stops: List<PlaceDto>,
        realTime: Boolean = true,
        train: TrainDto? = null,
        trainNumber: String? = null,
        line: String? = "C",
        atStop: Int? = null,
    ): TripResult {
        val leg =
            LegDto(
                mode = "REGIONAL_RAIL",
                from = stops.first(),
                to = stops.last(),
                startTime = "2026-12-15T16:25:00Z",
                endTime = "2026-12-15T16:37:00Z",
                scheduledStartTime = "2026-12-15T16:25:00Z",
                scheduledEndTime = "2026-12-15T16:37:00Z",
                durationSeconds = 720,
                realTime = realTime,
                line = line,
                tripId = "rer",
                trainNumber = trainNumber,
                intermediateStops = stops.drop(1).dropLast(1),
                train = train,
            )
        // a walk to the train: not a stop of the trip
        val walk = leg.copy(mode = "WALK", tripId = null, line = null, train = null, intermediateStops = null)
        return TripResult(
            tripId = "rer",
            itinerary = ItineraryDto(leg.startTime, leg.endTime, 720, 0, listOf(walk, leg)),
            atStop = atStop,
        )
    }

    private val stops: List<PlaceDto> =
        listOf(
            stop("Versailles Château", "2026-12-15T16:25:00Z", track = "2"),
            stop("Gare d'Austerlitz", "2026-12-15T16:29:00Z", "2026-12-15T16:31:00Z", track = "E"),
            stop("Ivry-sur-Seine", "2026-12-15T16:33:00Z", cancelled = true, track = " "),
            stop("Juvisy", "2026-12-15T16:37:00Z", "2026-12-15T16:36:00Z", last = true),
        )

    @Test
    fun `the stops of a train - their time, track, delay and cancellation, titled by its mission and terminus`() {
        val text = TripText(trip(stops, train = TrainDto(number = "147239", mission = "JILL")), fr)

        assertEquals(
            "JILL Juvisy\n" +
                "17:25 Versailles Château voie 2\n" +
                "17:29 Gare d'Austerlitz voie E · retard 2\u00a0min\n" +
                "17:33 Ivry-sur-Seine · supprimé\n" +
                // early: no delay
                "17:37 Juvisy",
            text.text(),
        )
        assertEquals("Europe/Paris", TripText.zone(trip(stops)))
    }

    @Test
    fun `the title is the number of the train, else its line, and a train without real time has no delay`() {
        assertEquals("147239 Juvisy", TripText(trip(stops, train = TrainDto(number = "147239")), fr).text().lines().first())
        assertEquals("8414 Juvisy", TripText(trip(stops, trainNumber = "8414"), fr).text().lines().first())
        assertEquals("C Juvisy", TripText(trip(stops), fr).text().lines().first())
        assertEquals("Juvisy", TripText(trip(stops, line = null), fr).text().lines().first())
        assertEquals("17:29 Gare d'Austerlitz voie E", TripText(trip(stops, realTime = false), fr).text().lines()[2])
    }

    @Test
    fun `the shorter text starts at the stop asked, none at the first or last stop, or for a trip asked by its id`() {
        assertEquals("C Juvisy\n17:29 Gare d'Austerlitz voie E · retard 2\u00a0min\n17:33 Ivry-sur-Seine · supprimé\n17:37 Juvisy", TripText(trip(stops, atStop = 1), fr).fromAskedStop())
        assertNull(TripText(trip(stops, atStop = 0), fr).fromAskedStop())
        assertNull(TripText(trip(stops, atStop = 3), fr).fromAskedStop())
        assertNull(TripText(trip(stops), fr).fromAskedStop())
    }
}
