package org.litote.motis.mcp.tools

import org.litote.motis.mcp.dto.ItineraryDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class RoutingToolsTest {
    private fun itinerary(minutes: Long, transfers: Long) =
        ItineraryDto("2026-12-06T08:00:00Z", "2026-12-06T10:00:00Z", minutes * 60, transfers, emptyList())

    @Test
    fun `the fastest itineraries, without the fewest transfers when the fastest have them`() {
        assertEquals("Fastest: 2, 3 (122 min).", listOf(itinerary(135, 0), itinerary(122, 0), itinerary(122, 1)).best())
    }

    @Test
    fun `the fewest transfers when the fastest have more`() {
        assertEquals(
            "Fastest: 2 (110 min). Fewest transfers: 1, 3 (0).",
            listOf(itinerary(135, 0), itinerary(110, 1), itinerary(140, 0)).best(),
        )
    }

    @Test
    fun `no best of a single itinerary`() {
        assertNull(listOf(itinerary(135, 0)).best())
    }

    @Test
    fun `the departure window starts at the time, now without time`() {
        val now = Instant.parse("2026-12-05T15:00:00Z")
        val until = Instant.parse("2026-12-05T22:00:00Z")
        assertEquals(now..until, departureWindow(null, until, arriveBy = false, pageCursor = null, now = now))
        assertNull(departureWindow(now, null, arriveBy = false, pageCursor = null, now = now))
    }
}
