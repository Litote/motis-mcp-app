package org.litote.motis.mcp.apps

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.MapTiles
import org.litote.motis.mcp.McpHost
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.RailOverlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun `the bundled views get the tiles, and are within the size allowed by the hosts`() {
        val views = AppViews(MotisMcpConfig(contact = "https://example.org/tests"))

        listOf(null, McpHost.CLAUDE).map { views[it] }.forEach { view ->
            assertTrue(view.html.contains("<script type=\"application/json\" id=\"motis-map\">{\"tiles\":{\"url\":\"${MapTiles.OSM_URL}\""))
            // Claude: 2 MB for all the views of an app
            assertTrue(view.html.toByteArray().size < 2_000_000, "${view.html.toByteArray().size} bytes")
        }
        assertEquals(loadAppView(MapTiles()).uri, views[null].uri)
        // minified, except for Claude
        assertTrue(views[null].html.length < views[McpHost.CLAUDE].html.length * 3 / 4)
    }

    @Test
    fun `a view not bundled is reported with the task that builds it`() {
        val error = assertFailsWith<IllegalStateException> { loadView("unknown.html") }
        assertEquals("UI view unknown.html not found in the classpath: run ./gradlew :core:buildUi", error.message)
    }

    @Test
    fun `only Claude gets the view not minified, at its own URI`() {
        val views =
            AppViews(MotisMcpConfig(contact = "https://example.org/tests")) { file ->
                "<html><head></head><body>${if (file == READABLE_VIEW_FILE) "READABLE" else "MINIFIED"}</body></html>"
            }

        assertTrue("READABLE" in views[McpHost.CLAUDE].html)
        assertTrue("MINIFIED" in views[null].html)
        assertEquals(views[null].uri, views[McpHost.CHATGPT].uri)
        assertNotEquals(views[null].uri, views[McpHost.CLAUDE].uri)
    }

    @Test
    fun `the tiles are injected once in the view, without closing the script element`() {
        val tiles = MapTiles(url = "https://{s}.tiles.example.org/{z}/{x}/{y}.png", attribution = "<b>Tiles & co</b></script>")

        val view = loadAppView(tiles) { "<html><head></head><body>VIEW</body></html>" }

        assertEquals(
            "<html><head><script type=\"application/json\" id=\"motis-map\">" +
                "{\"tiles\":{\"url\":\"https://{s}.tiles.example.org/{z}/{x}/{y}.png\"," +
                "\"attribution\":\"\\u003cb>Tiles & co\\u003c/b>\\u003c/script>\"},\"railOverlays\":[]}" +
                "</script></head><body>VIEW</body></html>",
            view.html,
        )
        // the escaped JSON is still the configuration
        val json = view.html.substringAfter("id=\"motis-map\">").substringBefore("</script>")
        assertEquals(mapConfig(tiles), Json.parseToJsonElement(json))
    }

    @Test
    fun `the view gets the public origin of the web app, for its share button`() {
        val html = { "<html><head></head><body></body></html>" }

        val view = loadAppView(MapTiles(), "https://errance.example.org", html)

        val json = view.html.substringAfter("<script type=\"application/json\" id=\"motis-share\">").substringBefore("</script>")
        assertEquals("""{"origin":"https://errance.example.org"}""", json)
        // without it, no share button
        assertFalse(loadAppView(MapTiles(), null, html).html.contains("motis-share"))
    }

    @Test
    fun `the URI of the view changes with its HTML only`() {
        val html = "<html><head></head><body>A</body></html>"
        val view = AppView(html)

        assertTrue(Regex("ui://motis/[0-9a-f]{12}/app\\.html").matches(view.uri), view.uri)
        assertEquals(view.uri, AppView(html).uri)
        assertNotEquals(view.uri, AppView(html.replace("A", "B")).uri)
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
