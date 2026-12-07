package org.litote.motis.mcp.apps

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.MapTiles
import org.litote.motis.mcp.RailOverlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppResourcesTest {
    @Test
    fun `the dedicated origin of the views is requested when configured`() {
        val ui = resourceMeta(MapTiles(), "https://motis.example.org").getValue("ui").jsonObject
        assertEquals("https://motis.example.org", ui.getValue("domain").jsonPrimitive.content)
        assertNull(resourceMeta(MapTiles()).getValue("ui").jsonObject["domain"])
    }

    @Test
    fun `the bundled views get the tiles`() {
        val views = loadViews(MapTiles())

        views.all.forEach { assertTrue(it.html.contains("<script type=\"application/json\" id=\"motis-map\">{\"tiles\":{\"url\":\"${MapTiles.OSM_URL}\"")) }
    }

    @Test
    fun `the tiles are injected once in each view, without closing the script element`() {
        val tiles = MapTiles(url = "https://{s}.tiles.example.org/{z}/{x}/{y}.png", attribution = "<b>Tiles & co</b></script>")

        val views = loadViews(tiles) { "<html><head></head><body>${it.name}</body></html>" }

        assertEquals(UiView.entries.toSet(), views.all.map { it.view }.toSet())
        assertEquals(
            "<html><head><script type=\"application/json\" id=\"motis-map\">" +
                "{\"tiles\":{\"url\":\"https://{s}.tiles.example.org/{z}/{x}/{y}.png\"," +
                "\"attribution\":\"\\u003cb>Tiles & co\\u003c/b>\\u003c/script>\"},\"railOverlays\":[]}" +
                "</script></head><body>EXPLORER</body></html>",
            views[UiView.EXPLORER].html,
        )
        // the escaped JSON is still the configuration
        val json = views[UiView.EXPLORER].html.substringAfter("id=\"motis-map\">").substringBefore("</script>")
        assertEquals(mapConfig(tiles), Json.parseToJsonElement(json))
    }

    @Test
    fun `the views get the public origin of the web app, for their share button`() {
        val html = { _: UiView -> "<html><head></head><body></body></html>" }

        val views = loadViews(MapTiles(), "https://errance.example.org", html)

        val json = views[UiView.DEPARTURES].html.substringAfter("<script type=\"application/json\" id=\"motis-share\">").substringBefore("</script>")
        assertEquals("""{"origin":"https://errance.example.org"}""", json)
        // without it, no share button
        assertTrue(loadViews(MapTiles(), null, html).all.none { it.html.contains("motis-share") })
    }

    @Test
    fun `the URI of a view changes with its HTML only`() {
        val html = "<html><head></head><body>A</body></html>"
        val view = AppView(UiView.EXPLORER, html)

        assertTrue(Regex("ui://motis/[0-9a-f]{12}/explorer\\.html").matches(view.uri), view.uri)
        assertEquals(view.uri, AppView(UiView.EXPLORER, html).uri)
        assertNotEquals(view.uri, AppView(UiView.EXPLORER, html.replace("A", "B")).uri)
        assertEquals("ui://motis/explorer.html", UiView.EXPLORER.legacyUri)
    }

    @Test
    fun `the rail overlays are configured, and their origins allowed by the CSP`() {
        val tiles = MapTiles(railOverlays = listOf(RailOverlay.IGN, RailOverlay.OPENRAILWAYMAP))

        val overlays = mapConfig(tiles).getValue("railOverlays").jsonArray.map { it.jsonObject }
        assertEquals(listOf("france", "world"), overlays.map { it.getValue("area").jsonPrimitive.content })
        assertEquals(RailOverlay.IGN.url, overlays[0].getValue("url").jsonPrimitive.content)
        assertEquals(6, overlays[0].getValue("minZoom").jsonPrimitive.int)
        assertEquals(18, overlays[0].getValue("maxNativeZoom").jsonPrimitive.int)

        val csp = resourceMeta(tiles).getValue("ui").jsonObject.getValue("csp").jsonObject
        val origins = listOf("https://tile.openstreetmap.org", "https://data.geopf.fr", "https://tiles.openrailwaymap.org")
        assertEquals(origins, csp.getValue("resourceDomains").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(origins, csp.getValue("connectDomains").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `the vector tiles replace the raster ones, in the configuration and the CSP`() {
        val tiles =
            MapTiles(
                vectorUrl = "https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=abc",
                railOverlays = listOf(RailOverlay.IGN),
            )

        val vector = mapConfig(tiles).getValue("vectorTiles").jsonObject
        assertEquals("https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=abc", vector.getValue("url").jsonPrimitive.content)
        assertEquals(MapTiles.PROTOMAPS_ATTRIBUTION, vector.getValue("attribution").jsonPrimitive.content)
        assertEquals(listOf("https://api.protomaps.com", "https://data.geopf.fr"), tiles.origins)
        assertNull(mapConfig(MapTiles())["vectorTiles"])
    }

    @Test
    fun `the origins of the tiles are deduplicated, subdomains as a wildcard`() {
        val tiles = MapTiles(url = "https://{s}.tiles.example.org/{z}/{x}/{y}.png")
        assertEquals(listOf("https://*.tiles.example.org"), tiles.origins)
        assertEquals(listOf("https://tile.openstreetmap.org"), MapTiles(url = "https://tile.openstreetmap.org/a/{z}/{x}/{y}.png").origins)
    }
}
