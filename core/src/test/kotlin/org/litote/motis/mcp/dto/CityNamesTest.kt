package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CityNamesTest {
    private val tsv: String = CityNames::class.java.getResourceAsStream("/stations/cities.tsv")!!.use { String(it.readBytes(), Charsets.UTF_8) }

    private val names: StationNames = StationNames.default

    @Test
    fun `the city of a stop out of the countries of the stations is written in the language`() {
        assertEquals("Prague hl.n.", names.localize("Praha hl.n.", 50.0831, 14.4353, "fr"))
        assertEquals("Prague-Holešovice", names.localize("Praha-Holešovice", 50.1099, 14.4400, "fr"))
        assertEquals("Varsovie Centralna", names.localize("Warszawa Centralna", null, null, "fr"))
        assertEquals("Copenhague H", names.localize("København H", null, null, "fr"))
        assertEquals("Kopenhagen H", names.localize("København H", null, null, "de"))
        assertEquals("Lisbon Oriente", names.localize("LISBOA Oriente", 38.7678, -9.0990, "en"))
        assertEquals("Prague", names.localize("Praha", null, null, "fr"))
        assertEquals("Mexico, Norte", names.localize("Ciudad de México, Norte", null, null, "fr"))
    }

    @Test
    fun `a city written in another language is known only there`() {
        assertEquals("Varsovie West", names.localize("Warsaw West", 52.2198, 20.9650, "fr"))
        assertEquals("Warsaw West", names.localize("Warsaw West", null, null, "fr"))
        // Warsaw, Indiana
        assertEquals("Warsaw Center", names.localize("Warsaw Center", 41.2381, -85.8530, "fr"))
    }

    @Test
    fun `the other names are kept`() {
        assertEquals("PRAHA hl.n.", names.localize("PRAHA hl.n.", 50.0831, 14.4353, "pt"))
        assertEquals("Pražská", names.localize("Pražská", 50.0831, 14.4353, "fr"))
        assertEquals("Lisboa Oriente", names.localize("Lisboa Oriente", null, null, "es"))
        // a street of another city
        assertEquals("Praha", names.localize("Praha", 48.85, 2.35, "fr"))
    }

    @Test
    fun `the lines of the cities are complete`() {
        val lines = tsv.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        lines.forEach { line ->
            val cells = line.split('\t')
            assertEquals(3 + STATION_LANGUAGES.size, cells.size, line)
            assertTrue(cells.all { it.isNotBlank() && it == it.trim() }, line)
            assertTrue(cells[0].toDouble() in -90.0..90.0 && cells[1].toDouble() in -180.0..180.0, line)
        }
        assertEquals(lines.size, CityNames(tsv).size)
    }
}
