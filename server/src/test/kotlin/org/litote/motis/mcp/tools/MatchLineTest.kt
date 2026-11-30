package org.litote.motis.mcp.tools

import org.litote.motis.mcp.dto.RouteDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MatchLineTest {
    private fun line(routeIdx: Long, vararg names: String) = RouteDto(routeIdx = routeIdx, mode = "BUS", names = names.toList(), numStops = 10)

    private val lines = listOf(line(1, "C13"), line(2, "C1"), line(3, "B"), line(4, "T 1"))

    @Test
    fun `the line with the name, case and spaces ignored`() {
        assertEquals(2, matchLine("c1", lines)?.routeIdx)
        assertEquals(4, matchLine("T1", lines)?.routeIdx)
    }

    @Test
    fun `the line named by the last word, after the kind of line`() {
        assertEquals(3, matchLine("RER B", lines)?.routeIdx)
        assertEquals(4, matchLine("tram T1", lines)?.routeIdx)
    }

    @Test
    fun `not a line whose name contains the name`() {
        assertNull(matchLine("13", lines))
        assertNull(matchLine("T9", lines))
    }
}
