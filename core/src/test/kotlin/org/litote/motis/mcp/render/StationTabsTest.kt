package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StationLineDto
import org.litote.motis.mcp.dto.TrainDto
import org.litote.motis.mcp.dto.trainOf
import org.litote.motis.mcp.render.StationTabs.Tab
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The same tabs as the view (ui/src/shared/stationTabs.test.ts). */
class StationTabsTest {
    // the pictogram of an Île-de-France line, as the server gives it
    private fun line(mode: String, name: String, agency: String = "RATP") =
        StationLineDto(mode, name, agency, train = trainOf(mode, name, agency, null)?.pictogram?.let { TrainDto(pictogram = it) })

    private val trains: List<String> = listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")
    private val regional: List<String> = listOf("REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")

    @Test
    fun `a station has a tab for its trains, each Île-de-France line, metros, trams and buses, the trains first`() {
        val lines =
            listOf(
                line("BUS", "24"),
                line("REGIONAL_RAIL", "R", "Transilien"),
                line("SUBWAY", "14"),
                line("REGIONAL_RAIL", "D", "RER"),
                line("REGIONAL_RAIL", "D", "SNCF"),
                line("HIGHSPEED_RAIL", "TGV INOUI", "SNCF VOYAGEURS"),
                line("REGIONAL_RAIL", "A", "RER"),
                line("REGIONAL_RAIL", "TER", "SNCF"),
                line("TRAM", "T3a"),
                line("COACH", "FlixBus", "FlixBus"),
            )
        assertEquals(
            listOf(
                // long-distance and regional trains together, without the Île-de-France lines
                Tab(trains, listOf("TGV INOUI", "TER")),
                Tab(regional, listOf("A")),
                Tab(regional, listOf("D")),
                Tab(regional, listOf("R")),
                Tab(listOf("SUBWAY", "METRO")),
                Tab(listOf("TRAM")),
                Tab(listOf("BUS", "COACH")),
            ),
            StationTabs.tabs(lines),
        )
        assertEquals(Tab(trains, listOf("TGV INOUI", "TER")), StationTabs.first(lines))
    }

    @Test
    fun `a station whose lines fit a single tab has none, and its trains are not filtered by line without Île-de-France line`() {
        assertNull(StationTabs.first(listOf(line("HIGHSPEED_RAIL", "TGV INOUI"), line("LONG_DISTANCE", "IC"), line("REGIONAL_RAIL", "TER"))))
        assertNull(StationTabs.first(emptyList()))
        assertEquals(Tab(trains), StationTabs.first(listOf(line("HIGHSPEED_RAIL", "TGV INOUI"), line("REGIONAL_RAIL", "TER"), line("BUS", "C3"))))
    }
}
