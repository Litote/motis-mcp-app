package org.litote.motis.mcp.tools

import org.litote.motis.mcp.MapTiles
import org.litote.motis.mcp.RailOverlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SourceToolsTest {

    @Test
    fun `the feed of an id is its prefix before the first underscore`() {
        assertEquals("fr-lyon-tcl", feedOf("fr-lyon-tcl_302"))
        assertEquals("fr-horaires-sncf", feedOf("fr-horaires-sncf_FR::LMU:6af3bc70:_x"))
        assertNull(feedOf("125"))
        assertNull(feedOf("_125"))
        assertNull(feedOf(null))
    }

    @Test
    fun `attributions are plain text with their links`() {
        assertEquals("© OpenStreetMap (https://www.openstreetmap.org/copyright) contributors", attributionText(MapTiles.OSM_ATTRIBUTION))
        assertEquals(
            "Protomaps (https://protomaps.com) © OpenStreetMap (https://www.openstreetmap.org/copyright)",
            attributionText(MapTiles.PROTOMAPS_ATTRIBUTION),
        )
        assertEquals("© IGN (https://www.ign.fr/)", attributionText(RailOverlay.IGN.attribution))
    }
}
