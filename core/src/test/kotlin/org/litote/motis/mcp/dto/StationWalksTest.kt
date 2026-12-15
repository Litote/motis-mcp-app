package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class StationWalksTest {
    private fun at(hhmm: String) = "2026-12-16T$hhmm:00Z"

    private fun place(name: String, lat: Double, lon: Double) = PlaceDto(name, lat, lon)

    private fun leg(mode: String, from: PlaceDto, start: String, to: PlaceDto, end: String): LegDto =
        LegDto(
            mode = mode, from = from, to = to, startTime = at(start), endTime = at(end), scheduledStartTime = at(start),
            scheduledEndTime = at(end), durationSeconds = 0, realTime = false, tripId = if (mode == "WALK") null else "trip",
            polyline = Polyline(""),
        )

    private fun journey(vararg legs: LegDto): JourneyResult =
        JourneyResult(
            from = legs.first().from, to = legs.last().to, direct = emptyList(),
            itineraries = listOf(ItineraryDto(legs.first().startTime, legs.last().endTime, 0, 0, legs.toList())),
        )

    // the metro and RER stop of Gare de Lyon, 181 m from the stop of the TGV
    private val rer: PlaceDto = place("Gare de Lyon", 48.84457, 2.37514)
    private val hall: PlaceDto = place("Paris Gare de Lyon Hall 1 - 2", 48.84494, 2.37348)
    private val avignon: PlaceDto = place("Avignon TGV", 43.92194, 4.78614)
    private val avignonIt: PlaceDto = place("Avignon TGV", 43.92167, 4.78556)

    @Test
    fun `starts and ends with the train when the walks are between two stops of the station asked`() {
        val journey = journey(leg("WALK", rer, "05:01", hall, "05:04"), leg("HIGHSPEED_RAIL", hall, "05:04", avignonIt, "07:46"), leg("WALK", avignonIt, "07:46", avignon, "07:48"))

        val itinerary = journey.withoutWalksInStations(fromStop = true, toStop = true).itineraries.single()

        assertEquals(listOf("HIGHSPEED_RAIL"), itinerary.legs.map { it.mode })
        assertEquals(at("05:04") to at("07:46"), itinerary.startTime to itinerary.endTime)
        assertEquals((2 * 60 + 42) * 60L, itinerary.durationSeconds)
    }

    @Test
    fun `keeps the walks from an address, to another stop or far away`() {
        val bastille = place("Bastille", 48.85306, 2.36917)
        val fromAddress = journey(leg("WALK", rer, "05:01", hall, "05:04"), leg("HIGHSPEED_RAIL", hall, "05:04", avignon, "07:46"))
        val otherStop = journey(leg("WALK", place("Quai de la Rapée", 48.84638, 2.36603), "05:00", hall, "05:04"), leg("HIGHSPEED_RAIL", hall, "05:04", avignon, "07:46"))
        val farAway = journey(leg("WALK", bastille, "04:50", place("Paris Gare de Lyon Bastille", 48.8450, 2.3735), "05:04"), leg("HIGHSPEED_RAIL", hall, "05:04", avignon, "07:46"))

        assertSame(fromAddress, fromAddress.withoutWalksInStations(fromStop = false, toStop = false))
        assertSame(otherStop, otherStop.withoutWalksInStations(fromStop = true, toStop = true))
        assertSame(farAway, farAway.withoutWalksInStations(fromStop = true, toStop = true))
    }

    @Test
    fun `keeps a walk alone`() {
        val journey = journey(leg("WALK", rer, "05:01", hall, "05:04"))

        assertSame(journey, journey.withoutWalksInStations(fromStop = true, toStop = true))
    }
}
