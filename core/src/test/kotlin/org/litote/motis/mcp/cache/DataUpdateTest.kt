package org.litote.motis.mcp.cache

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class DataUpdateTest {
    private val transitous: DataUpdate = DataUpdate.TRANSITOUS

    @Test
    fun `the next switch is today when not passed yet, else tomorrow`() {
        // 05:00 in Berlin (UTC+1 in December)
        assertEquals(30.minutes, transitous.untilNext(Instant.parse("2026-12-07T04:00:00Z")))
        // 05:30 in Berlin: the switch of tomorrow
        assertEquals(24.hours, transitous.untilNext(Instant.parse("2026-12-07T04:30:00Z")))
        assertEquals(18.hours, transitous.untilNext(Instant.parse("2026-12-07T10:30:00Z")))
    }

    @Test
    fun `the switch follows the time zone, summer time included`() {
        // 2026-03-29: Berlin switches to UTC+2 at 02:00, the switch at 03:30 UTC
        assertEquals(1.hours, transitous.untilNext(Instant.parse("2026-03-29T02:30:00Z")))
    }

    @Test
    fun `the switch is written with its time zone`() {
        assertEquals(transitous, DataUpdate.parse(" 05:30   Europe/Berlin "))
        assertEquals("05:30 Europe/Berlin", transitous.toString())
    }
}
