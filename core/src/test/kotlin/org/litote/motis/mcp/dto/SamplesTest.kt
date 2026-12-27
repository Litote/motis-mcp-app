package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals

class SamplesTest {
    @Test
    fun `a vehicle at a station of its provider is counted there`() {
        val stations = listOf(RentalPoint("citiz", 45.7600, 4.8600, vehicles = 1), RentalPoint("citiz", 45.7700, 4.8600))
        val vehicles =
            listOf(
                RentalPoint("citiz", 45.7601, 4.8600),
                // one more than the station has
                RentalPoint("citiz", 45.7601, 4.8601),
                // another provider, then a station without vehicle, then in the street
                RentalPoint("dott", 45.7600, 4.8600),
                RentalPoint("citiz", 45.7700, 4.8600),
                RentalPoint("citiz", 45.7800, 4.8600),
            )
        assertEquals(listOf(true, false, false, false, false), atStations(vehicles, stations))
    }

    @Test
    fun `a sample has the first and the last elements`() {
        assertEquals(listOf(1, 4, 7, 10), (1..10).toList().sampled(4))
        assertEquals(listOf(1, 2), listOf(1, 2).sampled(4))
    }

    private fun leg(mode: String, start: String, end: String, meters: Double? = null) =
        LegDto(
            mode = mode, from = PlaceDto("a", 0.0, 0.0), to = PlaceDto("b", 0.0, 0.0), startTime = "2026-12-24T$start:00Z", endTime = "2026-12-24T$end:00Z",
            scheduledStartTime = "2026-12-24T$start:00Z", scheduledEndTime = "2026-12-24T$end:00Z", durationSeconds = 0, realTime = false, distanceMeters = meters,
            tripId = if (mode == "WALK") null else "trip", polyline = Polyline(""),
        )

    private fun journey(vararg itineraries: List<LegDto>) =
        JourneyResult(
            from = PlaceDto("a", 0.0, 0.0),
            to = PlaceDto("b", 0.0, 0.0),
            itineraries = itineraries.map { ItineraryDto(it.first().startTime, it.last().endTime, 0, 1, it) },
            direct = emptyList(),
        )

    @Test
    fun `a change impossible on foot is left out, unless there is no other journey`() {
        val rushed = listOf(leg("SUBWAY", "15:00", "15:06"), leg("WALK", "15:06", "15:08", 436.0), leg("REGIONAL_RAIL", "15:08", "15:20"))
        val waiting = listOf(leg("SUBWAY", "15:00", "15:06"), leg("WALK", "15:06", "15:08", 436.0), leg("REGIONAL_RAIL", "15:16", "15:28"))
        val inStation = listOf(leg("SUBWAY", "15:00", "15:06"), leg("WALK", "15:06", "15:07", 140.0), leg("REGIONAL_RAIL", "15:07", "15:20"))

        assertEquals(listOf(waiting, inStation), journey(rushed, waiting, inStation).withoutRushedChanges().itineraries.map { it.legs })
        assertEquals(1, journey(rushed).withoutRushedChanges().itineraries.size)
    }
}
