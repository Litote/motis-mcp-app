package org.litote.motis.mcp.render

import io.ktor.http.Parameters
import io.ktor.http.parametersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.ServerStores
import org.litote.motis.mcp.TEST_APP_VIEW
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.transitous

class PageServerTest {
    private val config: MotisMcpConfig = MotisMcpConfig(contact = "https://example.org/tests")

    private val pages: ViewPages =
        ViewPages(
            "Errance",
            server = PageServer(createMotisMcpServer(MotisGateway(config.clientConfiguration(transitous().engine)), config, TEST_APP_VIEW, ServerStores()), TEST_APP_VIEW),
        )

    private fun page(view: String, parameters: Parameters = Parameters.Empty): String = pages.page(view, parameters, "https://example.org").text

    private fun serverOf(html: String): JsonObject? =
        Regex("""<script type="application/json" id="mcp-server">(.*?)</script>""").find(html)?.let { Json.parseToJsonElement(it.groupValues[1]).jsonObject }

    @Test
    fun `the page of a view tells its viewer the tools and the view of the server`() {
        val server = assertNotNull(serverOf(page("departures", parametersOf("stop", "Lyon"))))
        assertEquals("2026-07-28", server.getValue("discover").jsonObject.getValue("supportedVersions").jsonArray.single().jsonPrimitive.content)
        val departures = server.getValue("tools").jsonArray.map { it.jsonObject }.single { it["name"]?.jsonPrimitive?.content == "departures" }
        assertTrue("stop" in departures.getValue("inputSchema").jsonObject.getValue("properties").jsonObject)
        assertFalse("outputSchema" in departures)
        val uri = departures.getValue("_meta").jsonObject.getValue("ui").jsonObject.getValue("resourceUri").jsonPrimitive.content
        assertEquals(TEST_APP_VIEW.uri, uri)
        assertEquals(uri, server.getValue("view").jsonObject.getValue("uri").jsonPrimitive.content)
        // the origins of the maps, which the sandbox of the view allows
        assertNotNull(server.getValue("resources").jsonArray.single().jsonObject["_meta"]?.jsonObject?.get("ui")?.jsonObject?.get("csp"))
    }

    @Test
    fun `the view is downloaded from the start for a search only, and the help pages have no server`() {
        val preload = """<link rel="preload" href="/v/app/${TEST_APP_VIEW.version}.html" as="fetch" crossorigin />"""
        assertTrue(preload in page("departures", parametersOf("stop", "Lyon")))
        assertFalse(preload in page("departures", parametersOf("lang", "fr")))
        assertNotNull(serverOf(page("departures", parametersOf("lang", "fr"))))
        assertEquals(null, serverOf(page("embed")))
        assertFalse("preload" in page("bot"))
    }
}
