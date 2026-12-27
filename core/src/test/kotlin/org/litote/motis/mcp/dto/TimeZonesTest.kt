package org.litote.motis.mcp.dto

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TimeZonesTest {
    @Test
    fun `the time zone of a place is the one of its country, the nearest one when it has several`() {
        val zones = TimeZones.default
        assertEquals("Asia/Shanghai", zones.at(39.90, 116.40, "CN"))
        assertEquals("America/Los_Angeles", zones.at(37.77, -122.42, "us"))
        assertEquals("Europe/Paris", zones.at(43.70, 7.26, "FR"))
        // Kosovo is not in the time zone database, a place without country: the nearest zone
        assertTrue(ZoneId.of(zones.at(42.21, 20.74, "XK")!!).rules.getOffset(java.time.Instant.parse("2026-12-24T10:00:00Z")).totalSeconds == 3600)
        assertEquals("Asia/Shanghai", zones.at(31.23, 121.47, null))
        assertEquals(null, TimeZones("").at(0.0, 0.0, null))
    }

    @Test
    fun `a city nearer to the main city of another time zone of its country is in its own`() {
        val zones = TimeZones.default
        // Seattle, Dallas, Albuquerque, Québec, Kazan, Odesa, Urumqi (at the time of Beijing for its trains)
        assertEquals("America/Los_Angeles", zones.at(47.60, -122.33, "US"))
        assertEquals("America/Chicago", zones.at(32.78, -96.81, "US"))
        assertEquals("America/Denver", zones.at(35.08, -106.65, "US"))
        assertEquals("America/Toronto", zones.at(46.82, -71.21, "CA"))
        assertEquals("Europe/Moscow", zones.at(55.79, 49.10, "RU"))
        assertEquals("Europe/Kyiv", zones.at(46.47, 30.74, "UA"))
        assertEquals("Asia/Shanghai", zones.at(43.84, 87.56, "CN"))
    }

    @Test
    fun `the time zones of the resources exist`() {
        val lines = TimeZones::class.java.getResource("/timezones/zones.tsv")!!.readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(emptyList(), lines.map { it.split('\t') }.filter { it.size != 4 || it[3] !in ZoneId.getAvailableZoneIds() })
    }
}
