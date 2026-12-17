package org.litote.motis.mcp

import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.apps.MCP_APP_MIME_TYPE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val GEOCODE_PART_DIEU: String =
    """[{"type":"STOP","id":"fr-lyon-tcl_S5520","name":"Gare Part-Dieu V.Merle","lat":45.7615,"lon":4.8578,
       "score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}],"modes":["SUBWAY"]}]"""

private const val STOP_TIMES: String =
    """{"place":{"name":"Gare Part-Dieu V.Merle","stopId":"fr-lyon-tcl_S5520","lat":45.7615,"lon":4.8578,"tz":"Europe/Paris"},
       "nextPageCursor":"NEXT","previousPageCursor":"",
       "stopTimes":[{"place":{"name":"Gare Part-Dieu V.Merle","lat":45.7615,"lon":4.8578,"track":"1",
                             "departure":"2026-10-09T18:57:00Z","scheduledDeparture":"2026-10-09T18:51:00Z"},
                     "mode":"TRAM","realTime":true,"headsign":"Debourg","tripFrom":{"name":"IUT Feyssine","lat":45.78,"lon":4.87},
                     "tripTo":{"name":"Debourg","lat":45.73,"lon":4.83},"agencyId":"tcl","agencyName":"TCL","agencyUrl":"https://tcl.fr",
                     "routeId":"T1","routeShortName":"T1","routeLongName":"IUT Feyssine - Debourg","routeColor":"0055A4",
                     "directionId":"0","tripId":"trip-1","tripShortName":"","displayName":"T1","source":"tcl",
                     "cancelled":false,"tripCancelled":false}]}"""

class MotisMcpServerTest {
    @Test
    fun `server info gives the identity of the instance and the logo inline`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            assertEquals("MOTIS explorer", client.serverVersion?.title)
            assertEquals(APP_URL, client.serverVersion?.websiteUrl)
            val icons = assertNotNull(client.serverVersion?.icons)
            assertEquals(listOf("image/svg+xml", "image/png"), icons.map { it.mimeType })
            assertTrue(icons.all { it.src.startsWith("data:${it.mimeType};base64,") })
        }
    }

    @Test
    fun `ui tools reference a registered MCP App view`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val tools = client.listTools().tools.associateBy { it.name }
            assertEquals(
                setOf(
                    "search_places", "server_info", "explore_area", "route_details", "reachability",
                    "departures", "trip_details", "plan_journey", "rentals", "data_sources", "report_problem",
                    "report_error",
                ),
                tools.keys,
            )
            // one view for all the tools: the hosts limit the size of the views of an app
            val toolUris = tools.values.mapNotNull { it.meta?.get("ui")?.jsonObject?.get("resourceUri")?.jsonPrimitive?.content }
            assertEquals(7, toolUris.size)
            assertEquals(setOf(TEST_APP_VIEW.uri), toolUris.toSet())
            assertEquals(listOf(TEST_APP_VIEW.uri), client.listResources().resources.map { it.uri })
            assertEquals(TEST_APP_VIEW.uri, tools.getValue("departures").meta?.get("ui/resourceUri")?.jsonPrimitive?.content)
            assertNull(tools.getValue("search_places").meta?.get("ui"))
            assertTrue(tools.values.filter { it.name !in setOf("report_problem", "report_error") }.all { it.annotations?.readOnlyHint == true })
        }
    }

    @Test
    fun `tools have a readable title, a status while they run, an output schema and every annotation`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            client.listTools().tools.forEach { tool ->
                assertTrue(tool.title.orEmpty().first().isLetter(), "title of ${tool.name}: ${tool.title}")
                assertEquals(tool.title, tool.annotations?.title)
                assertTrue(tool.description.orEmpty().startsWith("Use this "), "description of ${tool.name}")
                val annotations = assertNotNull(tool.annotations)
                // the reports are written, once each, on this server only
                val expected = if (tool.name in setOf("report_problem", "report_error")) listOf(false, false, false, false) else listOf(true, false, true, true)
                assertEquals(expected, with(annotations) { listOf(readOnlyHint, destructiveHint, idempotentHint, openWorldHint) })
                assertNotNull(tool.outputSchema?.properties, "outputSchema of ${tool.name}")
                listOf("openai/toolInvocation/invoking", "openai/toolInvocation/invoked").forEach { key ->
                    assertTrue(tool.meta?.get(key)?.jsonPrimitive?.content.orEmpty().length in 1..64, "$key of ${tool.name}")
                }
            }
        }
    }

    @Test
    fun `the view fields are left out of the output schema`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val tools = client.listTools().tools.associateBy { it.name }
            val explore = assertNotNull(tools.getValue("explore_area").outputSchema)
            assertNull(explore.properties?.get("polylines"))
            // the stops left to the model, without their coordinates
            assertEquals("array", explore.properties?.get("stops")?.jsonObject?.get("type")?.jsonPrimitive?.content)
            assertNull(tools.getValue("rentals").outputSchema?.properties?.get("vehicles"))
            assertNull(tools.getValue("reachability").outputSchema?.properties?.get("places"))
            assertNotNull(tools.getValue("plan_journey").outputSchema?.defs?.get("ItineraryDto"))
        }
    }

    @Test
    fun `the stop of departures and the origin of plan_journey are required, for a constrained decoding`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val tools = client.listTools().tools.associateBy { it.name }
            assertEquals(listOf("stop"), tools.getValue("departures").inputSchema.required)
            assertEquals(listOf("from", "to"), tools.getValue("plan_journey").inputSchema.required)
        }
    }

    @Test
    fun `the view is an html resource with the tiles CSP and configuration`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val resource = client.listResources().resources.single { it.uri == TEST_APP_VIEW.uri }
            assertEquals(MCP_APP_MIME_TYPE, resource.mimeType)
            val csp = resource.meta?.get("ui")?.jsonObject?.get("csp")?.jsonObject
            assertEquals("https://tile.openstreetmap.org", csp?.get("resourceDomains")?.jsonArray?.single()?.jsonPrimitive?.content)
            // default sandbox origin of the host
            assertNull(resource.meta?.get("ui")?.jsonObject?.get("domain"))

            val content =
                client.readResource(ReadResourceRequest(ReadResourceRequestParams(TEST_APP_VIEW.uri))).contents.single()
                    as TextResourceContents
            assertEquals(MCP_APP_MIME_TYPE, content.mimeType)
            assertTrue(content.text.contains("""<script type="application/json" id="motis-map">{"tiles":{"url":"https://tile.openstreetmap.org/{z}/{x}/{y}.png""""))
            assertTrue(content.text.contains("VIEW"))
        }
    }

    @Test
    fun `the views given by the previous versions of the tools are still read, with the current HTML`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            // the former views of each tool, merged into the view of all the tools
            listOf("ui://motis/0123456789ab/app.html", "ui://motis/app.html", "ui://motis/0123456789ab/departures.html", "ui://motis/explorer.html").forEach { uri ->
                val content = client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri))).contents.single() as TextResourceContents
                assertEquals(uri, content.uri)
                assertEquals(MCP_APP_MIME_TYPE, content.mimeType)
                assertEquals(TEST_APP_VIEW.html, content.text)
            }
            assertFails { client.readResource(ReadResourceRequest(ReadResourceRequestParams("ui://motis/0123456789ab/unknown.html"))) }
        }
    }

    @Test
    fun `departures resolves the stop name and returns the board`() {
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson(GEOCODE_PART_DIEU)
                    "/api/v6/stoptimes" -> respondJson(STOP_TIMES)
                    else -> error("unexpected ${request.url}")
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Part-Dieu", "count" to 5))

            assertNull(result.isError)
            val geocode = motis.requests.first { it.url.encodedPath == "/api/v1/geocode" }
            assertEquals("STOP", geocode.url.parameters["type"])
            val stopTimes = motis.requests.single { it.url.encodedPath == "/api/v6/stoptimes" }
            assertEquals("fr-lyon-tcl_S5520", stopTimes.url.parameters["stopId"])
            assertEquals("5", stopTimes.url.parameters["n"])

            val board = assertNotNull(result.structuredContent)
            assertEquals("departures", board["kind"]?.jsonPrimitive?.content)
            assertEquals("NEXT", board["nextPageCursor"]?.jsonPrimitive?.content)
            assertNull(board["previousPageCursor"])
            val departure = board["stopTimes"]!!.jsonArray.single().jsonObject
            assertEquals("T1", departure["line"]?.jsonPrimitive?.content)
            assertEquals("#0055A4", departure["routeColor"]?.jsonPrimitive?.content)
            assertEquals("2026-10-09T20:57:00+02:00", departure["time"]?.jsonPrimitive?.content)

            // times in the summary are local to the stop
            val text = (result.content.single() as TextContent).text
            assertTrue(text.contains("20:57 (scheduled 20:51) TRAM T1 → Debourg track 1"), text)
        }
    }

    @Test
    fun `rentals keeps area-wide virtual stations out of the stations, closest first`() {
        val rentals = MotisMcpServerTest::class.java.getResource("/rentals-paris.json")!!.readText()
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/rentals" -> respondJson(rentals)
                    else -> error("unexpected ${request.url}")
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("rentals", mapOf("place" to "48.8586,2.3470", "radiusKm" to 1.5))

            assertNull(result.isError)
            // the stations and vehicles are for the map only (in _meta.view), the model keeps the providers and totals
            val model = assertNotNull(result.structuredContent)
            assertNull(model["stations"])
            assertNull(model["vehicles"])
            val data = JsonObject(model + assertNotNull(result.meta)["view"]!!.jsonObject)
            // "Paris Proper" (5556 vehicles of Lime located at one point) is not a station
            val stations = data["stations"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("Victoria - Place du Chatelet", "Ventadour - Opéra"), stations.map { it["name"]?.jsonPrimitive?.content })
            assertEquals(2, data["totalStations"]?.jsonPrimitive?.content?.toInt())
            // MOTIS reports no docks: none rather than 0
            assertNull(stations.first()["docksAvailable"])
            val lime = data["providers"]!!.jsonArray.map { it.jsonObject }.single { it["id"]?.jsonPrimitive?.content == "fr-gbfs-paris-1" }
            assertEquals(0, lime["stations"]?.jsonPrimitive?.content?.toInt())
            assertEquals(5556, lime["areaVehicles"]?.jsonPrimitive?.content?.toInt())
            val velib = data["providers"]!!.jsonArray.map { it.jsonObject }.single { it["id"]?.jsonPrimitive?.content == "fr-velib-velos-et-bornes-disponibilite-temps-reel" }
            assertEquals(30, velib["stationVehicles"]?.jsonPrimitive?.content?.toInt())

            val text = (result.content.single() as TextContent).text
            assertTrue(text.contains("5556 vehicle(s) reported for its whole service area (not located)"), text)
            assertTrue(text.contains("Nearest stations with vehicles:\n- Victoria - Place du Chatelet"), text)
            // no total of stations: docking stations and parking spots are not added up; the provider of Konstanz,
            // without anything in the area, is dropped
            assertTrue(text.lines().first().endsWith(": 2 provider(s)."), text)
            assertTrue("de-ZeusKonstanz" !in text, text)

            // without the vehicles, a free-floating provider has nothing in the area: all the providers are kept
            val withoutVehicles = client.callTool("rentals", mapOf("place" to "48.8586,2.3470", "withVehicles" to false))
            assertTrue((withoutVehicles.content.single() as TextContent).text.lines().first().endsWith(": 3 provider(s)."))
        }
    }

    @Test
    fun `rentals mark the stations named by an internal id and give their address`() {
        val rentals =
            MotisMcpServerTest::class.java.getResource("/rentals-paris.json")!!.readText()
                .replace("\"name\": \"Ventadour - Opéra\"", "\"name\": \"Audit Feb 26\"")
                .replace("\"name\": \"Victoria - Place du Chatelet\", \"lat\": 48.857992591527, \"lon\": 2.3469167947769, \"address\": \"\"",
                    "\"name\": \"id_47388\", \"lat\": 48.857992591527, \"lon\": 2.3469167947769, \"address\": \" 1 Rue de Rivoli \"")
        val motis = MockMotis { respondJson(rentals) }
        withMcpClient(motis) { client ->
            val result = client.callTool("rentals", mapOf("place" to "48.8586,2.3470", "radiusKm" to 1.5))

            val stations = assertNotNull(result.meta)["view"]!!.jsonObject["stations"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("true", "true"), stations.map { it["unnamed"]?.jsonPrimitive?.content })
            assertEquals("1 Rue de Rivoli", stations.first()["address"]?.jsonPrimitive?.content)
            assertNull(stations.last()["address"])
            val text = (result.content.single() as TextContent).text
            assertTrue(text.contains("Nearest stations with vehicles:\n- 1 Rue de Rivoli (Paris)"), text)
            assertTrue(text.contains("- parking spot at 48.8668107,2.3343884 (Paris)"), text)
            assertTrue("id_47388" !in text && "Audit" !in text, text)
        }
    }

    @Test
    fun `MOTIS errors are returned as tool errors`() {
        val motis = MockMotis { respondJson("""{"error":"unknown stop"}""", HttpStatusCode.BadRequest) }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "nope"))

            assertEquals(true, result.isError)
            assertEquals("MOTIS error: unknown stop", (result.content.single() as TextContent).text)
        }
    }

    @Test
    fun `invalid arguments are returned as tool errors without calling MOTIS`() {
        val motis = MockMotis { error("no MOTIS call expected") }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "45.76,4.86", "to" to "45.19,5.71", "time" to "tomorrow"))

            assertEquals(true, result.isError)
            assertTrue((result.content.single() as TextContent).text.startsWith("Invalid argument: 'time'"))
            assertTrue(motis.requests.isEmpty())
        }
    }
}
