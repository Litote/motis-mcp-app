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
import org.litote.motis.mcp.apps.UiView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val GEOCODE_PART_DIEU =
    """[{"type":"STOP","id":"fr-lyon-tcl_S5520","name":"Gare Part-Dieu V.Merle","lat":45.7615,"lon":4.8578,
       "score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}],"modes":["SUBWAY"]}]"""

private const val STOP_TIMES =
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
                    "search_places", "get_server_info", "explore_area", "get_route", "get_reachable_area",
                    "get_departures", "get_trip", "plan_journey", "find_rentals", "list_data_sources",
                ),
                tools.keys,
            )
            val viewUris = UiView.entries.map { it.uri }.toSet()
            val toolUris = tools.values.mapNotNull { it.meta?.get("ui")?.jsonObject?.get("resourceUri")?.jsonPrimitive?.content }
            assertEquals(viewUris, toolUris.toSet())
            assertEquals(UiView.DEPARTURES.uri, tools.getValue("get_departures").meta?.get("ui/resourceUri")?.jsonPrimitive?.content)
            assertNull(tools.getValue("search_places").meta?.get("ui"))
            assertTrue(tools.values.all { it.annotations?.readOnlyHint == true })
        }
    }

    @Test
    fun `the endpoints of the assistants keep the first names of the tools, in every text`() {
        McpHost.entries.forEach { host ->
            withMcpClient(MockMotis { error("no MOTIS call expected") }, host = host) { client ->
                val tools = client.listTools().tools
                assertEquals(
                    setOf(
                        "search_places", "explore_area", "route_details", "reachability",
                        "departures", "trip_details", "plan_journey", "rentals", "data_sources",
                    ),
                    tools.map { it.name }.toSet(),
                )
                val texts = tools.map { it.description + it.inputSchema.properties } + listOfNotNull(client.serverInstructions)
                val renamed = Regex("""\b(get_departures|get_trip|get_route|get_reachable_area|find_rentals|list_data_sources|get_server_info)\b""")
                texts.forEach { assertNull(renamed.find(it), it) }
                assertTrue("route_details" in tools.single { it.name == "explore_area" }.description.orEmpty())

                val view = client.readResource(ReadResourceRequest(ReadResourceRequestParams(UiView.DEPARTURES.uri)))
                val html = (view.contents.single() as TextResourceContents).text
                assertTrue("""<script type="application/json" id="motis-tools">""" in html, html)
                assertTrue(""""get_trip":"trip_details"""" in html, html)
            }
        }
    }

    @Test
    fun `the views of the generic endpoint call the tools by their names`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val view = client.readResource(ReadResourceRequest(ReadResourceRequestParams(UiView.DEPARTURES.uri)))
            assertTrue("motis-tools" !in (view.contents.single() as TextResourceContents).text)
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
                assertEquals(listOf(true, false, true, true), with(annotations) { listOf(readOnlyHint, destructiveHint, idempotentHint, openWorldHint) })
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
            assertNull(tools.getValue("find_rentals").outputSchema?.properties?.get("vehicles"))
            assertNull(tools.getValue("get_reachable_area").outputSchema?.properties?.get("places"))
            assertNotNull(tools.getValue("plan_journey").outputSchema?.defs?.get("ItineraryDto"))
        }
    }

    @Test
    fun `views are html resources with the tiles CSP and configuration`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val resource = client.listResources().resources.single { it.uri == UiView.EXPLORER.uri }
            assertEquals(MCP_APP_MIME_TYPE, resource.mimeType)
            val csp = resource.meta?.get("ui")?.jsonObject?.get("csp")?.jsonObject
            assertEquals("https://tile.openstreetmap.org", csp?.get("resourceDomains")?.jsonArray?.single()?.jsonPrimitive?.content)
            // default sandbox origin of the host
            assertNull(resource.meta?.get("ui")?.jsonObject?.get("domain"))

            val content =
                client.readResource(ReadResourceRequest(ReadResourceRequestParams(UiView.EXPLORER.uri))).contents.single()
                    as TextResourceContents
            assertEquals(MCP_APP_MIME_TYPE, content.mimeType)
            assertTrue(content.text.contains("""<script type="application/json" id="motis-map">{"tiles":{"url":"https://tile.openstreetmap.org/{z}/{x}/{y}.png""""))
            assertTrue(content.text.contains("EXPLORER"))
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
            val result = client.callTool("get_departures", mapOf("stop" to "Part-Dieu", "count" to 5))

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
            assertEquals("2026-10-09T18:57:00Z", departure["time"]?.jsonPrimitive?.content)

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
            val result = client.callTool("find_rentals", mapOf("place" to "48.8586,2.3470", "radiusKm" to 1.5))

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

            val text = (result.content.single() as TextContent).text
            assertTrue(text.contains("5556 vehicle(s) reported for its whole service area (not located)"), text)
            assertTrue(text.contains("Nearest stations with vehicles:\n- Victoria - Place du Chatelet"), text)
            // no total of stations: docking stations and parking spots are not added up; the provider of Konstanz,
            // without anything in the area, is dropped
            assertTrue(text.lines().first().endsWith(": 2 provider(s)."), text)
            assertTrue("de-ZeusKonstanz" !in text, text)

            // without the vehicles, a free-floating provider has nothing in the area: all the providers are kept
            val withoutVehicles = client.callTool("find_rentals", mapOf("place" to "48.8586,2.3470", "withVehicles" to false))
            assertTrue((withoutVehicles.content.single() as TextContent).text.lines().first().endsWith(": 3 provider(s)."))
        }
    }

    @Test
    fun `MOTIS errors are returned as tool errors`() {
        val motis = MockMotis { respondJson("""{"error":"unknown stop"}""", HttpStatusCode.BadRequest) }
        withMcpClient(motis) { client ->
            val result = client.callTool("get_departures", mapOf("stopId" to "nope"))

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
