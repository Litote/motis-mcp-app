package org.litote.motis.mcp

import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.cities.StationPair
import org.litote.motis.mcp.cities.StationPairsCursor
import org.litote.motis.mcp.dto.AreaResult
import org.litote.motis.mcp.dto.DataSourcesResult
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.ReachabilityResult
import org.litote.motis.mcp.dto.SearchResult
import org.litote.motis.mcp.dto.ServerInfoResult
import org.litote.motis.mcp.dto.StationLineDto
import org.litote.motis.mcp.dto.StopCallDto
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.dto.hasNonLatinLetters
import org.litote.motis.mcp.tools.STRICT_ARGUMENTS_META
import org.litote.motis.mcp.tools.ToolOutput
import org.litote.motis.mcp.tools.feedOf
import org.litote.motis.mcp.tools.isUnknownOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** MOTIS answers recorded from Transitous (around Lyon Part-Dieu), reduced: see src/test/resources/motis. */
internal val FIXTURES: Map<String, String> =
    mapOf(
        "/api/v1/geocode" to "geocode",
        "/api/v1/reverse-geocode" to "reverse",
        "/api/v1/health" to "health",
        "/api/v1/map/initial" to "initial",
        "/api/v6/map/stops" to "stops",
        "/api/experimental/map/routes" to "routes",
        "/api/experimental/map/route-details" to "routedetails",
        "/api/v6/stoptimes" to "stoptimes",
        "/api/v6/trip" to "trip",
        "/api/v6/plan" to "plan",
        "/api/v6/one-to-all" to "onetoall",
    )

internal fun fixture(name: String): String = MotisToolsTest::class.java.getResource("/motis/$name.json")!!.readText()

internal fun transitous(): MockMotis =
    MockMotis { request ->
        respondJson(fixture(FIXTURES[request.url.encodedPath] ?: error("unexpected ${request.url}")))
    }

private val json: Json = Json { ignoreUnknownKeys = true }

/** Data of the result as the views see it: the structured content with the fields of `_meta.view` put back. */
private fun <T> CallToolResult.data(deserializer: DeserializationStrategy<T>): T {
    assertNull(isError, text())
    val view = meta?.get("view")?.jsonObject.orEmpty()
    return json.decodeFromJsonElement(deserializer, JsonObject(assertNotNull(structuredContent) + view))
}

private fun CallToolResult.text(): String = (content.single() as TextContent).text

private fun MockMotis.request(path: String) = requests.single { it.url.encodedPath == path }

private val BREST: Pair<Double, Double> = 48.387184 to -4.482922
private val QUIMPER: Pair<Double, Double> = 47.994225 to -4.090566

class MotisToolsTest {
    @Test
    fun `search_places geocodes the text with the filters`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "search_places",
                    mapOf("text" to "Lyon Part-Dieu", "types" to listOf("stop", "unknown"), "near" to "45.76,4.86", "limit" to 2, "language" to "fr"),
                )

            val search = result.data(SearchResult.serializer())
            // the stop without lines after the others
            assertEquals(listOf("Lyon-Part-Dieu", "Gare Part-Dieu V.Merle"), search.matches.map { it.name })
            assertEquals("STOP", search.matches.first().type)
            val request = motis.requests.first { it.url.encodedPath == "/api/v1/geocode" }
            assertEquals("Lyon Part-Dieu", request.url.parameters["text"])
            assertEquals("STOP", request.url.parameters["type"])
            assertEquals("45.76,4.86", request.url.parameters["place"])
            // twice the limit: the duplicate places dropped leave enough of the others
            assertEquals("4", request.url.parameters["numResults"])
            assertEquals("fr", request.url.parameters["language"])
            assertTrue(result.text().startsWith("2 result(s) for \"Lyon Part-Dieu\":\n- Lyon-Part-Dieu [STOP] id=\"es-RENFE"), result.text())
        }
    }

    @Test
    fun `search_places lists the stops without lines last`() {
        withMcpClient(transitous()) { client ->
            val result = client.callTool("search_places", mapOf("text" to "Lyon Part-Dieu"))

            val search = result.data(SearchResult.serializer())
            assertEquals(listOf("Lyon-Part-Dieu", "Gare Part-Dieu V.Merle", "Lyon Part Dieu (FR)"), search.matches.map { it.name })
            assertTrue(result.text().lines().last().let { it.contains("id=\"be-sncb_8772319\"") && it.endsWith("(45.76054,4.860201) no lines") }, result.text())
        }
    }

    @Test
    fun `search_places reverse geocodes coordinates`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("search_places", mapOf("text" to "45.7605,4.8597", "limit" to 3))

            val search = result.data(SearchResult.serializer())
            // the three ticket machines "Billets Grandes Lignes" of the station, a few meters apart: one place
            assertEquals(1, search.matches.size)
            assertTrue(search.matches.all { it.type == "PLACE" })
            // the coordinates of the places to give to the other tools, not their geocoder ids (unknown to them)
            val first = search.matches.first()
            assertTrue(result.text().lines()[1].contains("[PLACE] use \"${first.lat},${first.lon}\""), result.text())
            assertTrue(!result.text().contains("id=\""), result.text())
            assertEquals("45.7605,4.8597", motis.request("/api/v1/reverse-geocode").url.parameters["place"])
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v1/geocode" })
        }
    }

    @Test
    fun `geocoding and server state are cached, timetables are not`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            fun calls(path: String) = motis.requests.count { it.url.encodedPath == path }
            val stopTimesCalls =
                List(2) {
                    client.callTool("search_places", mapOf("text" to "Lyon Part-Dieu"))
                    client.callTool("server_info", emptyMap())
                    client.callTool("departures", mapOf("stopId" to "stop"))
                    calls("/api/v6/stoptimes")
                }
            client.callTool("search_places", mapOf("text" to "Lyon Part-Dieu", "language" to "fr"))

            assertEquals(2, calls("/api/v1/geocode"))
            assertEquals(1, calls("/api/v1/health"))
            assertEquals(1, calls("/api/v1/map/initial"))
            // the departures are asked again (only the lines of the station are cached)
            assertTrue(stopTimesCalls[1] > stopTimesCalls[0])
        }
    }

    @Test
    fun `the lines of a station are cached, except for a given time`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            suspend fun stopTimesCalls(arguments: Map<String, Any>): Int {
                val before = motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" }
                val result = client.callTool("departures", arguments)
                assertNotNull(result.data(DeparturesResult.serializer()).stationLines)
                return motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" } - before
            }

            // one probe per family of lines: long-distance trains, other trains, metros, trams, buses
            val probes = 5
            val first = stopTimesCalls(mapOf("stopId" to "stop"))
            assertEquals(first - probes, stopTimesCalls(mapOf("stopId" to "stop")))
            assertEquals(first, stopTimesCalls(mapOf("stopId" to "stop", "language" to "fr")))
            assertEquals(first, stopTimesCalls(mapOf("stopId" to "stop", "time" to "2026-10-12T23:00:00+02:00")))
        }
    }

    @Test
    fun `the country of a railway station comes with its board, from the geocoding of its coordinates, and is cached`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            repeat(2) {
                val result = client.callTool("departures", mapOf("stopId" to "stop"))
                assertEquals("FR", result.data(DeparturesResult.serializer()).stop.country)
            }
            assertEquals(1, motis.requests.count { it.url.encodedPath == "/api/v1/reverse-geocode" })
        }
    }

    @Test
    fun `the board of a railway station is given without its country when it is unknown, asked again next time`() {
        var reverseCalls = 0
        val motis =
            MockMotis { request ->
                when {
                    request.url.encodedPath != "/api/v1/reverse-geocode" -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                    // a MOTIS failure (a 503 without Retry-After: the next calls go on, UpstreamGuardTest), then no place there
                    reverseCalls++ == 0 -> respondJson("", HttpStatusCode.ServiceUnavailable)
                    reverseCalls == 2 -> respondJson("[]")
                    else -> respondJson(fixture("reverse"))
                }
            }
        withMcpClient(motis) { client ->
            suspend fun board() = client.callTool("departures", mapOf("stopId" to "stop")).data(DeparturesResult.serializer())

            repeat(2) {
                val unknown = board()
                assertNull(unknown.stop.country)
                assertTrue(unknown.stopTimes.isNotEmpty())
            }
            assertEquals("FR", board().stop.country)
            assertEquals(3, reverseCalls)
        }
    }

    @Test
    fun `arrivals are the ones from the time on, not the ones before it`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("departures", mapOf("stopId" to "stop", "arriveBy" to true))
            val request = motis.requests.last { it.url.encodedPath == "/api/v6/stoptimes" }
            assertEquals("true", request.url.parameters["arriveBy"])
            assertEquals("LATER", request.url.parameters["direction"])
        }
    }

    @Test
    fun `date-times without offset are in the local time of the place`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            // stop given by id: its time zone is asked to MOTIS
            client.callTool("departures", mapOf("stopId" to "stop", "time" to "2026-10-12T23:00"))
            val stopTimes = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }
            assertEquals("1", stopTimes.first().url.parameters["n"])
            assertEquals("2026-10-12T21:00:00Z", stopTimes[1].url.parameters["time"])

            // places given by name: the time zone of their geocoding
            motis.requests.clear()
            client.callTool("plan_journey", mapOf("from" to "Lyon Part-Dieu", "to" to "Lyon Perrache", "time" to "2026-10-12 08:30:00"))
            assertEquals("2026-10-12T06:30:00Z", motis.request("/api/v6/plan").url.parameters["time"])

            // coordinates: the time zone of the nearest place
            motis.requests.clear()
            client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to "2026-10-12T08:30"))
            assertEquals("2026-10-12T06:30:00Z", motis.request("/api/v6/one-to-all").url.parameters["time"])
            assertEquals("1", motis.request("/api/v1/reverse-geocode").url.parameters["numResults"])

            // with an offset, as given
            motis.requests.clear()
            client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to "2026-10-12T08:30:00-04:00"))
            assertEquals("2026-10-12T12:30:00Z", motis.request("/api/v6/one-to-all").url.parameters["time"])
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v1/reverse-geocode" })

            val invalid = client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to "tomorrow 8am"))
            assertEquals("Invalid argument: 'time' must be an ISO-8601 date-time, e.g. 2026-10-09T08:00:00+02:00", invalid.text())
        }
    }

    @Test
    fun `a date-time without offset is in the time zone of the position when MOTIS does not know it`() {
        val motis = MockMotis { respondJson("[]") }
        withMcpClient(motis) { client ->
            client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to "2026-10-12T08:30"))
            // the nearest zone: Europe/Zurich, the time of Paris
            assertEquals("2026-10-12T06:30:00Z", motis.request("/api/v6/one-to-all").url.parameters["time"])
        }
    }

    @Test
    fun `the place of an area is geocoded in the requested language`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("explore_area", mapOf("place" to "Lyon Part-Dieu", "language" to "fr"))

            assertEquals("fr", motis.request("/api/v1/geocode").url.parameters["language"])
        }
    }

    @Test
    fun `with strict arguments, an argument the tool does not have is a tool error, with the arguments of the tool`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val strict = mapOf(STRICT_ARGUMENTS_META to true)
            // a model writing day for time: not the journeys of today without knowing it
            val journey = client.callTool("plan_journey", mapOf("from" to "Lyon Part-Dieu", "to" to "Lyon Perrache", "day" to "2026-12-29"), meta = strict)
            assertEquals(true, journey.isError)
            assertTrue(journey.text().startsWith("Invalid argument: plan_journey has no argument 'day' (its arguments: "), journey.text())
            assertTrue(journey.text().contains("time"), journey.text())

            val info = client.callTool("server_info", mapOf("verbose" to true), meta = strict)
            assertEquals("Invalid argument: server_info has no argument 'verbose' (its arguments: none)", info.text())
            assertEquals(emptyList(), motis.requests)

            // without it, ignored (the clients)
            assertNotEquals(true, client.callTool("server_info", mapOf("verbose" to true)).isError)
        }
    }

    @Test
    fun `integer arguments out of their bounds are tool errors`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val departures = client.callTool("departures", mapOf("stopId" to "stop", "count" to 1000))
            assertEquals(true, departures.isError)
            assertEquals("Invalid argument: 'count' must be between 1 and 100", departures.text())

            val reachability = client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "maxTravelTimeMinutes" to 100_000))
            assertEquals("Invalid argument: 'maxTravelTimeMinutes' must be between 1 and 240", reachability.text())

            val route = client.callTool("route_details", mapOf("routeIdx" to -1))
            assertEquals("Invalid argument: 'routeIdx' must be at least 0", route.text())

            assertEquals(emptyList(), motis.requests)
        }
    }

    @Test
    fun `search_places without match`() {
        withMcpClient(MockMotis { respondJson("[]") }) { client ->
            val result = client.callTool("search_places", mapOf("text" to "Nowhere"))

            assertEquals(emptyList(), result.data(SearchResult.serializer()).matches)
            assertEquals("No place found for \"Nowhere\".", result.text())
        }
    }

    @Test
    fun `server_info describes the server`() {
        withMcpClient(transitous()) { client ->
            val result = client.callTool("server_info", emptyMap())

            val info = result.data(ServerInfoResult.serializer())
            assertEquals("v2.11.3", info.motisVersion)
            assertEquals(true, info.realTime)
            assertEquals(true, info.gbfs)
            assertEquals(2880.0, info.maxOneToAllTravelTimeMinutes)
            assertEquals(4.0, info.initialZoom)
            assertTrue(result.text().startsWith("MOTIS v2.11.3 at https://api.transitous.org/"), result.text())
        }
    }

    @Test
    fun `server_info of an unhealthy server`() {
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/health" -> respondJson("""{"rt":false,"gbfs":false}""", HttpStatusCode.BadRequest)
                    else -> respondJson(fixture("initial"))
                }
            }
        withMcpClient(motis) { client ->
            val info = client.callTool("server_info", emptyMap()).data(ServerInfoResult.serializer())

            assertEquals(false, info.realTime)
        }
    }

    @Test
    fun `explore_area groups the route variants and links the polylines to the routes`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("explore_area", mapOf("place" to "45.7605,4.8597", "radiusKm" to 0.5))

            val area = result.data(AreaResult.serializer())
            assertEquals("area", area.kind)
            assertEquals("45.7605,4.8597 (0.5 km)", area.title)
            assertEquals(12, area.totalStops)
            // the main stops first
            assertEquals("Lyon-Part-Dieu", area.stops.first().name)
            // the two AVE INT variants are grouped under the longest one; the routes without names come last; the RER A,
            // whose bounding box only meets the area, is not drawn there by any polyline: not one of its routes
            assertEquals(4, area.totalRoutes)
            assertTrue(area.routes.none { it.routeIdx == 1019386L }, area.routes.toString())
            val ave = area.routes.single { it.names == listOf("AVE INT") }
            assertEquals(803145, ave.routeIdx)
            assertEquals(2, ave.variants)
            assertEquals("#f2f5f5", ave.color)
            assertEquals(915397, area.routes.last().routeIdx)
            assertEquals(listOf("HIGHSPEED_RAIL", "SUBWAY", "BUS", "HIGHSPEED_RAIL"), area.routes.map { it.mode })
            // polylines reference the routes by routeIdx (MOTIS references them by position)
            val routeIdx = area.routes.map { it.routeIdx }.toSet()
            assertTrue(area.polylines.isNotEmpty())
            assertTrue(area.polylines.all { routeIdx.containsAll(it.routeIdx) }, area.polylines.map { it.routeIdx }.toString())
            assertTrue(area.polylines.any { it.routeIdx == listOf(940073L) && it.color == "#e8308a" })

            // the shapes and the coordinates of the stops are for the view only, the model keeps the ids of the stops
            val model = assertNotNull(result.structuredContent)
            assertNull(model["polylines"])
            assertEquals(area.stops.map { it.stopId }, model["stops"]!!.jsonArray.map { (it.jsonObject["stopId"] as JsonPrimitive?)?.content })
            assertTrue(model["stops"]!!.jsonArray.none { "lat" in it.jsonObject })
            assertNotNull(model["routes"])

            val routes = motis.request("/api/experimental/map/routes")
            assertEquals(area.zoom, routes.url.parameters["zoom"]?.toDouble())
            val text = result.text()
            assertTrue(text.startsWith("45.7605,4.8597 (0.5 km): 12 stop(s), 4 route(s)."), text)
            assertTrue(text.contains("- 803145: HIGHSPEED_RAIL AVE INT\n"), text)
            assertTrue(text.contains("Main stops (stopId):\n- Lyon-Part-Dieu (\"it-trenitalia_870072319\") HIGHSPEED_RAIL"), text)
        }
    }

    @Test
    fun `explore_area keeps the stops and routes of the requested modes`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val bus = client.callTool("explore_area", mapOf("place" to "45.7605,4.8597", "modes" to listOf("BUS"))).data(AreaResult.serializer())

            assertEquals("BUS", motis.requests.first { it.url.encodedPath == "/api/v6/map/stops" }.url.parameters["modes"])
            assertEquals(listOf(940073L), bus.routes.map { it.routeIdx })
            assertEquals(1, bus.totalRoutes)
            assertEquals(listOf(listOf(940073L)), bus.polylines.map { it.routeIdx })
            assertEquals(8, bus.totalStops)
            assertTrue(bus.stops.all { "BUS" in it.modes.orEmpty() }, bus.stops.toString())

            // RAIL: the trains and the metros
            val rail = client.callTool("explore_area", mapOf("place" to "45.7605,4.8597", "modes" to listOf("RAIL"))).data(AreaResult.serializer())
            assertEquals(listOf("HIGHSPEED_RAIL", "SUBWAY", "HIGHSPEED_RAIL"), rail.routes.map { it.mode })
            assertEquals(setOf("Lyon-Part-Dieu", "Lyon Part Dieu"), rail.stops.map { it.name }.toSet())
            assertEquals(4, client.callTool("explore_area", mapOf("place" to "45.7605,4.8597", "modes" to listOf("TRANSIT"))).data(AreaResult.serializer()).totalRoutes)
        }
    }

    @Test
    fun `explore_area with bounds`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("explore_area", mapOf("minLat" to 45.756, "minLon" to 4.853, "maxLat" to 45.765, "maxLon" to 4.866))

            assertEquals("(45.756,4.853)–(45.765,4.866)", result.data(AreaResult.serializer()).title)
            val stops = motis.request("/api/v6/map/stops")
            assertEquals("45.756,4.853", stops.url.parameters["min"])
            assertEquals("45.765,4.866", stops.url.parameters["max"])
        }
    }

    @Test
    fun `explore_area rejects invalid areas`() {
        val motis = MockMotis { error("no MOTIS call expected") }
        withMcpClient(motis) { client ->
            val inverted = client.callTool("explore_area", mapOf("minLat" to 46, "minLon" to 4.853, "maxLat" to 45.765, "maxLon" to 4.866))
            assertEquals(true, inverted.isError)
            assertEquals("Invalid argument: min must be south-west of max", inverted.text())

            val missing = client.callTool("explore_area", emptyMap())
            assertEquals(true, missing.isError)
            assertEquals("Invalid argument: 'place' or the four bounds are required", missing.text())
        }
    }

    @Test
    fun `route_details shows the route with its stops`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("route_details", mapOf("routeIdx" to 943560, "language" to "fr"))

            val route = result.data(AreaResult.serializer())
            assertEquals("routeDetails", route.kind)
            assertEquals("TRAM T4", route.title)
            assertEquals(16, route.stops.size)
            assertEquals("#662483", route.routes.single().color)
            assertEquals("#ffffff", route.routes.single().textColor)
            assertTrue(route.polylines.isNotEmpty())
            assertTrue(route.polylines.all { it.routeIdx == listOf(943560L) })
            assertTrue(route.bbox.minLat < route.bbox.maxLat)
            assertEquals("943560", motis.request("/api/experimental/map/route-details").url.parameters["routeIdx"])
            assertTrue(result.text().startsWith("TRAM T4: 16 stop(s): Lycée Lumière → "), result.text())
            assertTrue(result.text().endsWith(" → IUT Feyssine"), result.text())
        }
    }

    @Test
    fun `reachability geocodes its origin in the requested language`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("reachability", mapOf("place" to "Lyon Part-Dieu", "language" to "fr"))

            assertEquals("fr", motis.request("/api/v1/geocode").url.parameters["language"])
        }
    }

    /** A MOTIS server without any vehicle at the time asked, whose `plan` answers [plan]. */
    private fun withoutVehicles(plan: suspend MockRequestHandleScope.() -> HttpResponseData) =
        MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v6/plan" -> plan()
                "/api/v6/stoptimes" -> respondJson("""{"stopTimes": [], "place": {"name": "Lyon", "lat": 45.7605, "lon": 4.8597}, "previousPageCursor": "", "nextPageCursor": ""}""")
                "/api/v6/one-to-all" -> respondJson(fixture("onetoall").replace("\"k\": 1", "\"k\": 0"))
                else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        }

    @Test
    fun `a time outside of the timetables is an error of the departures and of the reachable places`() {
        val error = "query time 2027-03-20 09:00 is outside of loaded timetable window [2026-11-22 00:00, 2027-03-13 00:00["
        val motis = withoutVehicles { respondJson("""{"error": "$error"}""", HttpStatusCode.BadRequest) }
        withMcpClient(motis) { client ->
            val time = "2027-03-20T10:00:00+01:00"
            listOf(
                client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to time)),
                client.callTool("departures", mapOf("stopId" to "stop", "time" to time)),
                client.callTool("departures", mapOf("stopId" to "stop", "time" to time, "station" to true, "lines" to listOf("T4"))),
            ).forEach { result ->
                assertEquals(true, result.isError)
                assertEquals("MOTIS error: $error", result.text())
            }
            val checks = motis.requests.filter { it.url.encodedPath == "/api/v6/plan" }.map { it.url.parameters }
            assertEquals(listOf("45.7605,4.8597", "stop", "stop"), checks.map { it["fromPlace"] })
            assertEquals(checks.map { it["fromPlace"] }, checks.map { it["toPlace"] })
            assertEquals(setOf<String?>("2027-03-20T09:00:00Z"), checks.map { it["time"] }.toSet())

            // now, or another page: a time known by MOTIS
            motis.requests.clear()
            assertNull(client.callTool("reachability", mapOf("place" to "45.7605,4.8597")).isError)
            assertNull(client.callTool("departures", mapOf("stopId" to "stop")).isError)
            assertNull(client.callTool("departures", mapOf("stopId" to "stop", "time" to time, "pageCursor" to "LATER|1")).isError)
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v6/plan" })
        }
    }

    @Test
    fun `a time without vehicles is not an error within the timetables or when they are not known`() {
        listOf<suspend MockRequestHandleScope.() -> HttpResponseData>(
            { respondJson(fixture("plan")) },
            { respondJson("""{"error": "another error"}""", HttpStatusCode.BadRequest) },
            { respondJson("", HttpStatusCode.TooManyRequests) },
        ).forEach { plan ->
            withMcpClient(withoutVehicles(plan)) { client ->
                val reachability = client.callTool("reachability", mapOf("place" to "45.7605,4.8597", "time" to "2026-10-12T03:00:00Z"))
                assertEquals(56, reachability.data(ReachabilityResult.serializer()).totalPlaces)
                assertNull(client.callTool("departures", mapOf("stopId" to "stop", "time" to "2026-10-12T03:00:00Z")).isError)
            }
        }
    }

    @Test
    fun `reachability lists the places reachable within the travel time`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "reachability",
                    mapOf("place" to "45.7605,4.8597", "maxTravelTimeMinutes" to 10, "arriveBy" to true, "maxTransfers" to 1, "modes" to listOf("TRAM")),
                )

            val reachability = result.data(ReachabilityResult.serializer())
            assertEquals(56, reachability.totalPlaces)
            assertEquals(10, reachability.maxTravelTimeMinutes)
            assertEquals(45.7605, reachability.origin.lat, 0.001)
            // closest first
            val durations = reachability.places.mapNotNull { it.durationMinutes }
            assertEquals(durations.sorted(), durations)
            // the places are for the map only: the summary tells them to the model
            assertNull(assertNotNull(result.structuredContent)["places"])
            assertEquals(56, assertNotNull(result.meta)["view"]!!.jsonObject["places"]!!.jsonArray.size)
            val request = motis.request("/api/v6/one-to-all")
            assertEquals("45.7605,4.8597", request.url.parameters["one"])
            assertEquals("10", request.url.parameters["maxTravelTime"])
            assertEquals("true", request.url.parameters["arriveBy"])
            assertEquals("1", request.url.parameters["maxTransfers"])
            assertEquals("TRAM", request.url.parameters["transitModes"])
            assertTrue(result.text().startsWith("56 stop(s) reachable from 45.7605,4.8597 within 10 min.\n- 0–9 min: "), result.text())
        }
    }

    @Test
    fun `RAIL is the trains only, without the metros MOTIS includes in it`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "modes" to listOf("RAIL", "REGIONAL_RAIL")))
            client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "45.7485,4.8255", "modes" to listOf("RAIL", "TRAM")))

            val trains = "HIGHSPEED_RAIL,LONG_DISTANCE,NIGHT_RAIL,REGIONAL_FAST_RAIL,REGIONAL_RAIL,SUBURBAN"
            val stopTimes = motis.requests.first { it.url.encodedPath == "/api/v6/stoptimes" }
            assertEquals(trains, stopTimes.url.parameters["mode"])
            val plan = motis.requests.first { it.url.encodedPath.endsWith("/plan") }
            assertEquals("$trains,TRAM", plan.url.parameters["transitModes"])
        }
    }

    @Test
    fun `departures by stop id, arrivals of a page`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "departures",
                    mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "arriveBy" to true, "pageCursor" to "CURSOR", "modes" to listOf("HIGHSPEED_RAIL")),
                )

            assertNull(result.isError)
            val (request, nearby) = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }
            assertEquals("true", request.url.parameters["arriveBy"])
            assertEquals("CURSOR", request.url.parameters["pageCursor"])
            assertEquals("HIGHSPEED_RAIL", request.url.parameters["mode"])
            assertEquals("true", request.url.parameters["fetchStops"])
            assertNull(request.url.parameters["radius"])
            // the trains of the other stops of the station, with the same filter and cursor
            assertEquals("200", nearby.url.parameters["radius"])
            assertEquals("HIGHSPEED_RAIL", nearby.url.parameters["mode"])
            assertEquals("CURSOR", nearby.url.parameters["pageCursor"])
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v1/geocode" })
            val text = result.text()
            assertTrue(text.startsWith("Arrivals at Lyon Part Dieu (stopId="), text)
            assertTrue(text.contains("HIGHSPEED_RAIL TGV INOUI 6633"), text)
            val first = result.data(DeparturesResult.serializer()).stopTimes.first()
            assertEquals("6633", first.trainNumber)
            // previous stops of an arrival
            assertEquals(listOf(StopCallDto("Paris Gare de Lyon Hall 1 - 2", "2026-10-12T21:00:00+02:00")), first.stops)
        }
    }

    @Test
    fun `departures of a stop without stop times are the trains around the stop`() {
        val motis =
            MockMotis { request ->
                if (request.url.encodedPath == "/api/v6/stoptimes" && request.url.parameters["radius"] == null) {
                    respondJson("""{"stopTimes":[],"place":{"name":"Lyon Part Dieu (FR)","stopId":"be-sncb_8772319","lat":45.76,"lon":4.86,"level":0.0,"tz":"Europe/Paris"},"previousPageCursor":"EARLIER|1","nextPageCursor":"LATER|1"}""")
                } else {
                    respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "be-sncb_8772319"))

            val data = result.data(DeparturesResult.serializer())
            assertEquals(listOf("6633", "9852", "6602"), data.stopTimes.map { it.trainNumber })
            assertEquals(listOf("TGV INOUI"), data.stationLines?.map { it.line })
        }
    }

    /** Stop times of the fixture as buses of a stop of the IDFM feed with the [modes] given by MOTIS. */
    private fun busStop(modes: List<String>): String {
        val stopTimes = Json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val buses =
            stopTimes.getValue("stopTimes").jsonArray.mapIndexed { i, st ->
                JsonObject(
                    st.jsonObject + mapOf(
                        "mode" to JsonPrimitive("BUS"),
                        "tripId" to JsonPrimitive("bus-$i"),
                        "tripShortName" to JsonPrimitive(""),
                        "routeShortName" to JsonPrimitive("91"),
                        "displayName" to JsonPrimitive("91"),
                    ),
                )
            }
        val place =
            JsonObject(
                stopTimes.getValue("place").jsonObject + mapOf(
                    "name" to JsonPrimitive("Gare Montparnasse"),
                    "stopId" to JsonPrimitive("IDFM:71139"),
                    "modes" to JsonArray(modes.map(::JsonPrimitive)),
                ),
            )
        return JsonObject(stopTimes + mapOf("stopTimes" to JsonArray(buses), "place" to place)).toString()
    }

    @Test
    fun `departures of a stop of a railway station with only buses and metros are merged with the trains around it`() {
        // the IDFM stop "Gare Montparnasse": buses and metros, its trains at the SNCF stop 100 m away
        val buses = busStop(listOf("REGIONAL_RAIL", "SUBWAY", "BUS"))
        val motis =
            MockMotis { request ->
                if (request.url.encodedPath == "/api/v6/stoptimes" && request.url.parameters["radius"] == null) {
                    respondJson(buses)
                } else {
                    respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "IDFM:71139"))

            assertNull(result.isError, result.text())
            val data = result.data(DeparturesResult.serializer())
            assertEquals(listOf("6633", "9852", "6602"), data.stopTimes.mapNotNull { it.trainNumber })
            assertTrue(data.stopTimes.any { it.mode == "BUS" })
            assertEquals("200", motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }[1].url.parameters["radius"])
            assertNotNull(data.stationLines)
        }
    }

    @Test
    fun `departures of a bus stop do not look for the trains around it`() {
        val buses = busStop(listOf("BUS"))
        val motis =
            MockMotis { request ->
                respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") buses else fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "IDFM:71139"))

            assertNull(result.isError, result.text())
            assertEquals(1, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" })
            assertNull(result.data(DeparturesResult.serializer()).stationLines)
        }
    }

    @Test
    fun `departures of a station without time zone are in the time zone of its stops`() {
        // Bruxelles-Midi of the SNCB: a parent station, without tz, its stops with it
        val stopTimes = Json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val withoutTz = JsonObject(stopTimes + ("place" to JsonObject(stopTimes.getValue("place").jsonObject - "tz"))).toString()
        val motis =
            MockMotis { request ->
                respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") withoutTz else fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "time" to "2026-10-12T23:00"))

            assertNull(result.isError, result.text())
            assertEquals("Europe/Paris", result.data(DeparturesResult.serializer()).stop.tz)
            // 21:16Z, in the summer time of Paris
            assertTrue(result.text().contains("- 23:16 "), result.text())
            assertEquals("2026-10-12T21:00:00Z", motis.requests.last { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters["time"])
        }
    }

    @Test
    fun `departures of buses only do not look for the trains around the stop`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "modes" to listOf("BUS")))

            assertNull(result.isError, result.text())
            assertEquals(1, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" })
        }
    }

    @Test
    fun `first page of departures of a railway station lists the lines of the station`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303"))

            val probes = motis.requests.filter { it.url.parameters["fetchStops"] == "false" }
            // concurrent requests, in any order
            assertEquals(
                setOf(
                    listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL"),
                    listOf("REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"),
                    listOf("SUBWAY", "METRO"),
                    listOf("TRAM"),
                    listOf("BUS", "COACH"),
                ),
                probes.map { it.url.parameters["mode"]!!.split(",") }.toSet(),
            )
            assertTrue(probes.all { it.url.parameters["radius"] == "200" && it.url.parameters["n"] == "40" && it.url.parameters["pageCursor"] == null })
            assertEquals(
                listOf(StationLineDto("HIGHSPEED_RAIL", "TGV INOUI", "SNCF VOYAGEURS")),
                result.data(DeparturesResult.serializer()).stationLines?.map { it.copy(routeColor = null, routeTextColor = null) },
            )
            assertTrue(result.text().endsWith("- HIGHSPEED_RAIL: TGV INOUI (SNCF VOYAGEURS)"), result.text())
        }
    }

    /** A station with the trains of the fixture and a bus line; [failing]: its departures of several families fail. */
    private fun stationWithBuses(failing: Boolean = false): MockMotis =
        MockMotis { request ->
            val path = request.url.encodedPath
            val modes = request.url.parameters["mode"]?.split(",")
            when {
                path != "/api/v6/stoptimes" -> respondJson(fixture(FIXTURES.getValue(path)))
                failing && modes != null && modes.size > 3 -> respondJson("{}", HttpStatusCode.BadRequest)
                modes == listOf("BUS", "COACH") -> respondJson(fixture("stoptimes").replace("\"HIGHSPEED_RAIL\"", "\"BUS\"").replace("\"TGV INOUI\"", "\"24\""))
                modes != null && "HIGHSPEED_RAIL" !in modes -> respondJson(JsonObject(Json.parseToJsonElement(fixture("stoptimes")).jsonObject + ("stopTimes" to JsonArray(emptyList()))).toString())
                else -> respondJson(fixture("stoptimes"))
            }
        }

    @Test
    fun `departures of a station with tabs give the board of the first one to the view only`() {
        withMcpClient(stationWithBuses()) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "stop", "language" to "fr"))
            assertNull(result.structuredContent!!["firstTab"])
            val tab = Json.decodeFromJsonElement(DeparturesResult.serializer(), ToolOutput.viewData(result)!!).firstTab
            assertNotNull(tab)
            assertEquals(listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN"), tab.modes)
            // the same as the tool called with the arguments of the tab, as the view did
            val asked = client.callTool("departures", mapOf("stopId" to "stop", "station" to true, "modes" to tab.modes, "language" to "fr"))
            assertEquals(Json.decodeFromJsonElement(DeparturesResult.serializer(), ToolOutput.viewData(asked)!!), tab.board)
            assertNull(Json.decodeFromJsonElement(DeparturesResult.serializer(), ToolOutput.viewData(asked)!!).firstTab)
        }
    }

    @Test
    fun `departures asked without language leave the board of the first tab to the view, which asks it in its own`() {
        withMcpClient(stationWithBuses()) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "stop"))
            assertEquals(2, result.data(DeparturesResult.serializer()).stationLines?.size)
            assertNull(ToolOutput.viewData(result)?.get("firstTab"))
        }
    }

    @Test
    fun `departures of a station are given without the board of its first tab when it fails`() {
        withMcpClient(stationWithBuses(failing = true)) { client ->
            // all the stops of the station: its trains around it, of several families too, are not asked
            val result = client.callTool("departures", mapOf("stopId" to "stop", "station" to true, "language" to "fr"))
            assertNotEquals(true, result.isError)
            val data = Json.decodeFromJsonElement(DeparturesResult.serializer(), ToolOutput.viewData(result)!!)
            assertTrue(data.stopTimes.isNotEmpty() && data.stationLines!!.size == 2)
            assertNull(data.firstTab)
        }
    }

    @Test
    fun `departures of lines of a station read the pages of the station until enough stop times`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            // as a tab of the view: the lines and their modes
            val result =
                client.callTool(
                    "departures",
                    mapOf(
                        "stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303",
                        "station" to true,
                        "lines" to listOf("TGV INOUI"),
                        "modes" to listOf("HIGHSPEED_RAIL"),
                        "count" to 5,
                    ),
                )

            val requests = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }
            // the same 3 trains on each page of the fixture: 4 pages read, without the probes of the station lines
            assertEquals(4, requests.size)
            assertTrue(requests.all { it.url.parameters["radius"] == "200" && it.url.parameters["fetchStops"] == "true" })
            assertEquals(listOf(null, "LATER|1791864300", "LATER|1791864300", "LATER|1791864300"), requests.map { it.url.parameters["pageCursor"] })
            val data = result.data(DeparturesResult.serializer())
            assertEquals(listOf("6633", "9852", "6602"), data.stopTimes.map { it.trainNumber })
            assertNull(data.stationLines)
        }
    }

    @Test
    fun `more pages are read for an empty tab of a station, not for a line asked by the model`() {
        fun pages(modes: List<String>?): Int {
            val motis = transitous()
            withMcpClient(motis) { client ->
                val args = mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "lines" to listOf("Eurostar"), "count" to 5)
                val result = client.callTool("departures", if (modes == null) args else args + ("modes" to modes))
                assertEquals(emptyList(), result.data(DeparturesResult.serializer()).stopTimes)
            }
            return motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["pageCursor"] != null }
        }

        // after the first page
        assertEquals(11, pages(listOf("HIGHSPEED_RAIL")))
        assertEquals(3, pages(null))
    }

    @Test
    fun `departures of lines of a station asked without modes read the pages of their modes`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "departures",
                    mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "lines" to listOf("TGV INOUI"), "count" to 5),
                )

            val requests = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }
            // the lines of the station (one probe per family), then its pages of the family of the TGV INOUI only
            val pages = requests.filter { it.url.parameters["fetchStops"] == "true" }
            assertEquals(5, requests.size - pages.size)
            assertEquals(4, pages.size)
            assertTrue(pages.all { it.url.parameters["mode"] == "HIGHSPEED_RAIL,LONG_DISTANCE,NIGHT_RAIL" }, pages.map { it.url.parameters["mode"] }.toString())
            assertEquals(listOf("6633", "9852", "6602"), result.data(DeparturesResult.serializer()).stopTimes.map { it.trainNumber })
        }
    }

    @Test
    fun `departures of unknown lines of a station asked without modes read the pages of all the modes`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "lines" to listOf("X")))

            val pages = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["fetchStops"] == "true" }
            assertTrue(pages.all { it.url.parameters["mode"] == null }, pages.map { it.url.parameters["mode"] }.toString())
        }
    }

    @Test
    fun `departures of other lines of a station`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "departures",
                    mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "lines" to listOf("A"), "pageCursor" to "EARLIER|1"),
                )

            assertEquals(emptyList(), result.data(DeparturesResult.serializer()).stopTimes)
            // the pages of the board, after the probes of the lines of the station (the line A is not one of them)
            val cursors =
                motis.requests
                    .filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["fetchStops"] == "true" }
                    .map { it.url.parameters["pageCursor"] }
            assertEquals(listOf("EARLIER|1", "EARLIER|1791839700", "EARLIER|1791839700", "EARLIER|1791839700"), cursors)
        }
    }

    @Test
    fun `departures through a station read the pages of the station until enough stop times`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "departures",
                    mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "arriveBy" to true, "via" to "Paris", "count" to 5),
                )

            // only the train 6633 comes from Paris in the fixture: the board, its 3 next pages, the lines of the station
            val pages = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["fetchStops"] == "true" }
            assertEquals(4, pages.size)
            val data = result.data(DeparturesResult.serializer())
            assertEquals(listOf("6633"), data.stopTimes.map { it.trainNumber })
            assertEquals(listOf("TGV INOUI"), data.stationLines?.map { it.line })
            assertTrue(result.text().startsWith("Arrivals at ") && result.text().lines().first().endsWith(" from Paris:"), result.text())
        }
    }

    @Test
    fun `departures through a place that none reaches list the destinations and lines read instead`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "via" to "Nowhere at all", "count" to 5))

            val data = result.data(DeparturesResult.serializer())
            assertTrue(data.stopTimes.isEmpty())
            val unmatched = assertNotNull(data.unmatched)
            assertTrue(unmatched.directions.isNotEmpty() && unmatched.lines.isNotEmpty(), unmatched.toString())
            assertTrue("Destinations of the next ones: " in result.text(), result.text())
        }
    }

    @Test
    fun `departures of a stop through a station read its pages until enough stop times`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "arriveBy" to true, "via" to "Paris", "count" to 5))

            assertEquals(listOf("6633"), result.data(DeparturesResult.serializer()).stopTimes.map { it.trainNumber })
            val pages = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["fetchStops"] == "true" }
            assertTrue(pages.size > 1, pages.size.toString())
        }
    }

    @Test
    fun `departures of a station without lines filter`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true))

            val data = result.data(DeparturesResult.serializer())
            assertEquals(3, data.stopTimes.size)
            // the lines of the station, for the tabs: the board, then one probe per family of lines
            assertEquals(1 + 5, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" })
            assertEquals(listOf("TGV INOUI"), data.stationLines?.map { it.line })
        }
    }

    @Test
    fun `departures of modes of a station do not list the lines of the station`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool("departures", mapOf("stopId" to "es-RENFE-Larga-Distancia-y-AVE_87303", "station" to true, "modes" to listOf("HIGHSPEED_RAIL")))

            assertNull(result.data(DeparturesResult.serializer()).stationLines)
            assertEquals(1, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" })
        }
    }

    @Test
    fun `departures requires a stop`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val result = client.callTool("departures", emptyMap())

            assertEquals(true, result.isError)
            assertEquals("Invalid argument: 'stopId' or 'stop' is required", result.text())
        }
    }

    @Test
    fun `departures of an unknown stop id are a tool error`() {
        val motis = MockMotis { respondJson("""{"error":"no radius: stop_found=false, center_parsed=false"}""", HttpStatusCode.BadRequest) }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "fr-horaires-sncf_XXX"))

            assertEquals(true, result.isError)
            assertEquals(
                "Unknown stop id \"fr-horaires-sncf_XXX\": get a valid one from search_places or explore_area, or give the stop name in 'stop'.",
                result.text(),
            )
        }
    }

    @Test
    fun `departures of an unknown stop id fall back to the stop name`() {
        val motis =
            MockMotis { request ->
                if (request.url.encodedPath == "/api/v6/stoptimes" && request.url.parameters["stopId"] == "fr-horaires-sncf_XXX") {
                    respondJson("""{"error":"no radius: stop_found=false, center_parsed=false"}""", HttpStatusCode.BadRequest)
                } else {
                    respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stopId" to "fr-horaires-sncf_XXX", "stop" to "Lyon Part-Dieu"))

            assertNull(result.isError, result.text())
            assertEquals(
                listOf("fr-horaires-sncf_XXX", "es-RENFE-Larga-Distancia-y-AVE_87303"),
                motis.requests
                    .filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["radius"] == null }
                    .map { it.url.parameters["stopId"] },
            )
        }
    }

    @Test
    fun `trip_details lists the stops of the trip`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val tripId = "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392"
            val result = client.callTool("trip_details", mapOf("tripId" to tripId))

            val trip = result.data(TripResult.serializer())
            assertEquals(tripId, trip.tripId)
            val leg = trip.itinerary.legs.single()
            assertEquals("TGV INOUI 6633", leg.line)
            assertEquals("Paris Gare de Lyon Hall 1 - 2", leg.from.name)
            assertEquals("Lyon Perrache", leg.to.name)
            assertEquals(3, leg.intermediateStops?.size)
            assertEquals(8640, trip.itinerary.durationSeconds)
            assertEquals(tripId, motis.request("/api/v6/trip").url.parameters["tripId"])
            assertTrue(result.text().contains("Lyon Perrache"), result.text())
            assertFalse("polyline" in assertNotNull(result.structuredContent)["itinerary"]!!.jsonObject["legs"]!!.jsonArray.single().jsonObject)
            val path = assertNotNull(result.meta)["legPolylines"]!!.jsonObject["itinerary"]!!.jsonArray.single().jsonObject
            assertTrue((path["points"] as JsonPrimitive).content.isNotEmpty())
        }
    }

    @Test
    fun `trip_details finds a train by its number at a station, its trains around the time asked`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            // the leading zeros of a number are not significant
            val result = client.callTool("trip_details", mapOf("train" to "06633", "stopId" to "stop", "time" to "2026-10-12T21:00:00Z"))

            val trip = result.data(TripResult.serializer())
            val tripId = "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392"
            assertEquals(tripId, trip.tripId)
            assertNull(trip.otherTrains)
            // asked at Lyon Part Dieu, its fourth stop
            assertEquals(3, trip.atStop)
            assertEquals(tripId, motis.request("/api/v6/trip").url.parameters["tripId"])
            // the trains of the whole station, from two hours before the time asked, for 8 hours
            val stopTimes = motis.request("/api/v6/stoptimes").url.parameters
            assertEquals("2026-10-12T19:00:00Z", stopTimes["time"])
            assertEquals("28800", stopTimes["window"])
            assertEquals("200", stopTimes["radius"])
            assertTrue(stopTimes["mode"]!!.contains("HIGHSPEED_RAIL"), stopTimes["mode"])
        }
    }

    @Test
    fun `trip_details gives the run of a train closest to the time asked, and the other trains of its number`() {
        val stopTimes = json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val train = stopTimes.getValue("stopTimes").jsonArray.first().jsonObject
        fun JsonObject.with(vararg fields: Pair<String, String>) = JsonObject(this + fields.map { [k, v] -> k to JsonPrimitive(v) })
        val place = train.getValue("place").jsonObject
        // the same train the next day, and another train of this number (another operator and destination)
        val tomorrow = JsonObject(train.with("tripId" to "tomorrow") + ("place" to place.with("departure" to "2026-10-13T21:16:00Z", "scheduledDeparture" to "2026-10-13T21:16:00Z")))
        val other =
            JsonObject(
                train.with("tripId" to "other", "agencyName" to "Trenitalia France", "headsign" to "Milano Porta Garibaldi") +
                    ("place" to place.with("departure" to "2026-10-12T05:40:00Z", "scheduledDeparture" to "2026-10-12T05:40:00Z")),
            )
        val answer = JsonObject(stopTimes + ("stopTimes" to JsonArray(listOf(tomorrow, other, train))))
        val motis =
            MockMotis { request ->
                respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") answer.toString() else fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("trip_details", mapOf("train" to "6633", "stopId" to "stop", "time" to "2026-10-12T22:00:00Z"))

            val trip = result.data(TripResult.serializer())
            assertEquals("20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392", trip.tripId)
            assertEquals(listOf("other"), trip.otherTrains?.map { it.tripId })
            assertEquals("Milano Porta Garibaldi", trip.otherTrains?.single()?.headsign)
            assertTrue(result.text().lines().last().startsWith("Other trains of this number at the stop: 07:40 "), result.text())
        }
    }

    @Test
    fun `trip_details finds a RER by its mission code, or by one of its two numbers, the run closest to the time asked`() {
        val stopTimes = json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val train = stopTimes.getValue("stopTimes").jsonArray.first().jsonObject
        fun JsonObject.with(vararg fields: Pair<String, JsonElement>) = JsonObject(this + fields)
        val place = train.getValue("place").jsonObject
        // the RER C "JILL" to Juvisy: its number changes on its way, the next run a quarter of an hour later
        fun run(tripId: String, number: String, departure: String) =
            train.with(
                "tripId" to JsonPrimitive(tripId),
                "tripShortName" to JsonPrimitive(number),
                "displayName" to JsonPrimitive("C"),
                "routeShortName" to JsonPrimitive("C"),
                "headsign" to JsonPrimitive("JILL"),
                "agencyName" to JsonPrimitive("RER"),
                "mode" to JsonPrimitive("REGIONAL_RAIL"),
                "tripTo" to train.getValue("tripTo").jsonObject.with("name" to JsonPrimitive("Juvisy")),
                "place" to place.with("departure" to JsonPrimitive(departure), "scheduledDeparture" to JsonPrimitive(departure)),
            )
        val runs = listOf(run("first", "147238-147239", "2026-10-12T21:09:00Z"), run("next", "147240-147241", "2026-10-12T21:24:00Z"))
        val answer = JsonObject(stopTimes + ("stopTimes" to JsonArray(runs + train)))
        val motis =
            MockMotis { request ->
                respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") answer.toString() else fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        withMcpClient(motis) { client ->
            suspend fun tripOf(train: String, time: String) =
                client.callTool("trip_details", mapOf("train" to train, "stopId" to "stop", "time" to time)).data(TripResult.serializer())

            assertEquals("first", tripOf("JILL", "2026-10-12T21:05:00Z").tripId)
            assertEquals("next", tripOf("jill", "2026-10-12T21:20:00Z").tripId)
            // the runs of the same mission: not other trains
            assertNull(tripOf("JILL", "2026-10-12T21:20:00Z").otherTrains)
            assertEquals("next", tripOf("147241", "2026-10-12T21:05:00Z").tripId)
            assertEquals("first", tripOf("147238", "2026-10-12T21:05:00Z").tripId)
        }
    }

    @Test
    fun `trip_details reports a train not found at its station, after the whole day`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("trip_details", mapOf("train" to "1234", "stopId" to "stop", "time" to "2026-10-12T21:00:00Z"))

            assertEquals(true, result.isError)
            assertTrue(result.text().startsWith("No train 1234 found"), result.text())
            // two windows, their departures and arrivals
            assertEquals(4, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" })
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v6/trip" })
            // neither an id nor a number with its station
            assertEquals(true, client.callTool("trip_details", mapOf("train" to "1234")).isError)
            assertEquals(true, client.callTool("trip_details", emptyMap()).isError)
        }
    }

    /** The coach 931 of BreizhGo from Brest to Quimper, its two ends named alike; [ends]: their positions, [reverse]: the answer of the geocoder. */
    private fun coach(ends: Pair<Pair<Double, Double>, Pair<Double, Double>>, headsign: String, reverse: MockRequestHandleScope.(String) -> HttpResponseData): MockMotis {
        val trip = json.parseToJsonElement(fixture("trip")).jsonObject
        val leg = trip.getValue("legs").jsonArray.single().jsonObject

        fun end(field: String, id: String, position: Pair<Double, Double>) =
            JsonObject(
                leg.getValue(field).jsonObject +
                    mapOf(
                        "name" to JsonPrimitive("Gare Routière SNCF"),
                        "stopId" to JsonPrimitive(id),
                        "lat" to JsonPrimitive(position.first),
                        "lon" to JsonPrimitive(position.second),
                    ),
            )
        val from = end("from", "BRE5C3", ends.first)
        val to = end("to", "QPR1A3", ends.second)
        val coach = leg + mapOf("mode" to JsonPrimitive("BUS"), "from" to from, "to" to to, "tripFrom" to from, "tripTo" to to, "headsign" to JsonPrimitive(headsign))
        val body = JsonObject(trip + ("legs" to JsonArray(listOf(JsonObject(coach))))).toString()
        return MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v6/trip" -> respondJson(body)
                "/api/v1/reverse-geocode" -> reverse(request.url.parameters["place"].orEmpty())
                else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
            }
        }
    }

    private fun MockRequestHandleScope.brestOrQuimper(place: String): HttpResponseData =
        respondJson(fixture("reverse").replace("\"Lyon\"", if (place.startsWith("48.38")) "\"Brest\"" else "\"Quimper\""))

    @Test
    fun `trip_details gives the cities of the ends of a coach named alike in two cities`() {
        withMcpClient(coach(BREST to QUIMPER, headsign = "Gare Routière SNCF") { brestOrQuimper(it) }) { client ->
            // the names in French of the stations do not drop the name of the stop after its city
            for (args in listOf(mapOf("tripId" to "931"), mapOf("tripId" to "931", "language" to "fr"))) {
                val leg = client.callTool("trip_details", args).data(TripResult.serializer()).itinerary.legs.single()
                assertEquals("Brest - Gare Routière SNCF", leg.from.name)
                assertEquals("Quimper - Gare Routière SNCF", leg.to.name)
                assertEquals("Quimper - Gare Routière SNCF", leg.headsign)
            }
        }
    }

    @Test
    fun `trip_details keeps the headsign of a coach with ends named alike`() {
        withMcpClient(coach(BREST to QUIMPER, headsign = "Quimper") { brestOrQuimper(it) }) { client ->
            val leg = client.callTool("trip_details", mapOf("tripId" to "931")).data(TripResult.serializer()).itinerary.legs.single()
            assertEquals("Quimper", leg.headsign)
        }
    }

    @Test
    fun `trip_details keeps the names of the ends of a loop, of one city, or when the geocoder fails`() {
        fun names(motis: MockMotis) =
            withMcpClient(motis) { client ->
                val leg = client.callTool("trip_details", mapOf("tripId" to "931")).data(TripResult.serializer()).itinerary.legs.single()
                assertEquals(listOf("Gare Routière SNCF", "Gare Routière SNCF"), listOf(leg.from.name, leg.to.name))
            }
        val loop = coach(BREST to (BREST.first + 0.0005 to BREST.second), headsign = "Brest") { brestOrQuimper(it) }
        names(loop)
        assertTrue(loop.requests.none { it.url.encodedPath == "/api/v1/reverse-geocode" })
        names(coach(BREST to QUIMPER, headsign = "Quimper") { respondJson(fixture("reverse")) })
        names(coach(BREST to QUIMPER, headsign = "Quimper") { respondJson("[]") })
        names(coach(BREST to QUIMPER, headsign = "Quimper") { respondJson("", HttpStatusCode.BadRequest) })
    }

    @Test
    fun `trip_details gives the trip asked alone, not joined with the trip of the same vehicle before it`() {
        // the Trenitalia trains Paris → Lyon then Lyon → Paris of the same train set: two legs without joinInterlinedLegs
        val trip = json.parseToJsonElement(fixture("trip")).jsonObject
        val leg = trip.getValue("legs").jsonArray.single().jsonObject
        val returnLeg = JsonObject(leg + mapOf("tripId" to JsonPrimitive("return"), "interlineWithPreviousLeg" to JsonPrimitive(true)))
        val joined = JsonObject(trip + ("legs" to JsonArray(listOf(leg, returnLeg))) + ("transfers" to JsonPrimitive(1)))
        val motis = MockMotis { respondJson(joined.toString()) }
        withMcpClient(motis) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "return"))

            val itinerary = result.data(TripResult.serializer()).itinerary
            assertEquals(listOf("return"), itinerary.legs.map { it.tripId })
            assertEquals(0, itinerary.transfers)
            assertEquals("false", motis.request("/api/v6/trip").url.parameters["joinInterlinedLegs"])

            // a trip id of another form than the ones of the legs: the whole trip
            val other = client.callTool("trip_details", mapOf("tripId" to "other")).data(TripResult.serializer()).itinerary
            assertEquals(2, other.legs.size)
            assertEquals(1, other.transfers)
        }
    }

    @Test
    fun `trip_details reports the error of MOTIS, and an unexpected status`() {
        withMcpClient(MockMotis { respondJson("""{"error": "trip not found"}""", HttpStatusCode.NotFound) }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "gone"))

            assertEquals(true, result.isError)
            assertEquals("MOTIS error: trip not found", result.text())
        }
        withMcpClient(MockMotis { respondJson("", HttpStatusCode.Forbidden) }) { client ->
            assertEquals(true, client.callTool("trip_details", mapOf("tripId" to "trip")).isError)
        }
    }

    @Test
    fun `trip_details finds the trip given recently for another start time, but not when MOTIS fails otherwise`() {
        val given = "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392"
        val copied = given.replace("21:00", "21:30")
        val stopTimes = fixture("stoptimes").replace(Regex("""("tripId"\s*:\s*)"[^"]*"""")) { "${it.groupValues[1]}\"$given\"" }

        fun motis(status: HttpStatusCode, error: String) =
            MockMotis { request ->
                when {
                    request.url.encodedPath == "/api/v6/stoptimes" -> respondJson(stopTimes)
                    request.url.encodedPath != "/api/v6/trip" -> respondJson("[]")
                    request.url.parameters["tripId"] == given -> respondJson(fixture("trip"))
                    else -> respondJson("""{"error": "$error"}""", status)
                }
            }
        val departures = mapOf("stopId" to "fr-horaires-sncf_StopArea:OCE87686006")
        withMcpClient(motis(HttpStatusCode.NotFound, "trip not found: tripId=$copied")) { client ->
            client.callTool("departures", departures)
            assertEquals(given, client.callTool("trip_details", mapOf("tripId" to copied)).data(TripResult.serializer()).itinerary.legs.single().tripId)
        }
        val overloaded = motis(HttpStatusCode.InternalServerError, "overloaded")
        withMcpClient(overloaded) { client ->
            client.callTool("departures", departures)
            val result = client.callTool("trip_details", mapOf("tripId" to copied))
            assertEquals("MOTIS error: overloaded", result.text())
        }
    }

    @Test
    fun `plan_journey resolves the places and returns the itineraries`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "plan_journey",
                    mapOf(
                        "from" to "45.7605,4.8597",
                        "to" to "Lyon Part-Dieu",
                        "time" to "2026-10-12T22:00:00+02:00",
                        "arriveBy" to true,
                        "modes" to listOf("BUS", "TRAM"),
                        "maxTransfers" to 2,
                        "maxWalkMinutes" to 10,
                        "count" to 3,
                    ),
                )

            val journey = result.data(JourneyResult.serializer())
            assertEquals(3, journey.itineraries.size)
            val first = journey.itineraries.first()
            assertEquals(listOf("WALK", "BUS", "WALK"), first.legs.map { it.mode })
            assertEquals("C23", first.legs[1].line)
            assertNotNull(journey.nextPageCursor)
            // for the options of the view
            assertEquals(10, journey.maxWalkMinutes)
            // the paths of the legs are for the view only: in _meta, not in the structured content (read by some models)
            val itineraries = assertNotNull(result.structuredContent)["itineraries"]!!.jsonArray
            assertTrue(itineraries.all { it.jsonObject["legs"]!!.jsonArray.none { leg -> "polyline" in leg.jsonObject } })
            val polylines = assertNotNull(result.meta)["legPolylines"]!!.jsonObject["itineraries"]!!.jsonArray
            assertEquals(journey.itineraries.map { it.legs.size }, polylines.map { it.jsonArray.size })
            assertTrue(polylines.all { it.jsonArray.all { p -> p.jsonObject["points"] is JsonPrimitive } })

            val request = motis.request("/api/v6/plan")
            assertEquals("45.7605,4.8597", request.url.parameters["fromPlace"])
            assertEquals("es-RENFE-Larga-Distancia-y-AVE_87303", request.url.parameters["toPlace"])
            assertEquals("true", request.url.parameters["arriveBy"])
            assertEquals("2", request.url.parameters["maxTransfers"])
            assertEquals("3", request.url.parameters["numItineraries"])
            assertEquals("2026-10-12T20:00:00Z", request.url.parameters["time"])
            assertEquals("BUS,TRAM", request.url.parameters["transitModes"])
            assertEquals("600", request.url.parameters["maxPreTransitTime"])
            assertEquals("600", request.url.parameters["maxPostTransitTime"])
            assertEquals("false", request.url.parameters["useRoutedTransfers"])
            assertNull(request.url.parameters["maxMatchingDistance"])
            assertTrue(result.text().startsWith("From 45.7605,4.8597 to Lyon-Part-Dieu: 3 itinerary(ies).\n1. "), result.text())
        }
    }

    @Test
    fun `plan_journey until gives every itinerary leaving in the window, and the fastest`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "plan_journey",
                    mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "time" to "2026-10-12T22:00", "until" to "2026-10-12T23:16"),
                )

            val request = motis.request("/api/v6/plan")
            assertEquals("2026-10-12T20:00:00Z", request.url.parameters["time"])
            assertEquals("4560", request.url.parameters["searchWindow"])
            assertEquals("${MotisGateway.MAX_WINDOW_ITINERARIES}", request.url.parameters["maxItineraries"])
            val text = result.text()
            // the third one, leaving at 23:18, is after the window widened by MOTIS
            assertTrue(text.startsWith("From 45.7605,4.8597 to Lyon-Part-Dieu: 2 itinerary(ies) leaving from 22:00 to 23:16.\n"), text)
            assertTrue(text.endsWith("\nFastest: 1 (22 min)."), text)
        }
    }

    @Test
    fun `plan_journey without until searches the default window`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu"))

            val request = motis.request("/api/v6/plan")
            assertEquals("900", request.url.parameters["searchWindow"])
            assertNull(request.url.parameters["maxItineraries"])
        }
    }

    @Test
    fun `plan_journey refuses an until before the time, too far, with arriveBy or with a cursor`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            suspend fun error(vararg args: Pair<String, Any>) =
                client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", *args)).text()

            assertEquals(
                "Invalid argument: 'until' must come after 'time'",
                error("time" to "2026-10-12T22:00:00+02:00", "until" to "2026-10-12T06:00:00+02:00"),
            )
            assertEquals(
                "Invalid argument: 'until' must be at most 24 h after 'time'",
                error("time" to "2026-10-12T06:00:00+02:00", "until" to "2026-10-13T07:00:00+02:00"),
            )
            assertEquals(
                "Invalid argument: 'until' is the latest departure, not with 'arriveBy'",
                error("time" to "2026-10-12T06:00:00+02:00", "until" to "2026-10-12T22:00:00+02:00", "arriveBy" to true),
            )
            assertEquals(
                "Invalid argument: 'until' already gives every itinerary in between, not with 'pageCursor'",
                error("until" to "2099-10-12T22:00:00+02:00", "pageCursor" to "CURSOR"),
            )
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v6/plan" })
        }
    }

    /**
     * Transitous, with a stop of the plan named in Japanese unless English is asked, and a Shinkansen never translated (the
     * Japanese feed, translated in English only).
     */
    private fun japaneseNamesMotis() =
        MockMotis { request ->
            val path = request.url.encodedPath
            val english = request.url.parameters["language"]?.split(',')?.contains("en") == true
            val body = fixture(FIXTURES[path] ?: error("unexpected ${request.url}"))
            if (path != "/api/v6/plan") return@MockMotis respondJson(body)
            val shinkansen = body.replace("\"C23\"", "\"のぞみ340号\"")
            respondJson(if (english) shinkansen else shinkansen.replace("Hôtel de Ville L. Pradel", "新大阪"))
        }

    @Test
    fun `plan_journey asks the names again with English as a fallback when they are not in Latin letters`() {
        val motis = japaneseNamesMotis()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "language" to "fr"))

            val plans = motis.requests.filter { it.url.encodedPath == "/api/v6/plan" }
            assertEquals(listOf("fr", "fr,en"), plans.map { it.url.parameters["language"] })
            val names = result.data(JourneyResult.serializer()).itineraries.flatMap { it.legs }.flatMap { listOf(it.from.name, it.to.name) }
            assertTrue(names.none { it.hasNonLatinLetters() }, names.toString())
            assertEquals("Nozomi 340", result.data(JourneyResult.serializer()).itineraries.first().legs[1].line)
        }
    }

    @Test
    fun `plan_journey keeps the names in the script of the language of the user`() {
        val motis = japaneseNamesMotis()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "language" to "ja"))

            assertEquals("のぞみ340号", result.data(JourneyResult.serializer()).itineraries.first().legs[1].line)
            assertEquals(listOf("ja"), motis.requests.filter { it.url.encodedPath == "/api/v6/plan" }.map { it.url.parameters["language"] })
        }
    }

    @Test
    fun `plan_journey does not ask English for names in Latin letters`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "language" to "it"))

            // English would replace the names of the feeds translated in English only ("Brux.-Midi/Brus.-Zuid")
            assertEquals(listOf("it"), motis.requests.filter { it.url.encodedPath == "/api/v6/plan" }.map { it.url.parameters["language"] })
        }
    }

    /** Places geocoded as [type] with [category] (journeys between cities: see CityJourneysTest); the first itinerary of the plan takes a high-speed train. */
    private fun citiesMotis(type: String, category: String?) =
        MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v1/geocode" -> {
                    val text = request.url.parameters["text"]!!
                    val lat = if (text == "Paris") 48.85 else 47.21
                    respondJson(
                        """[{"type":"$type",${category?.let { "\"category\":\"$it\"," } ?: ""}"name":"$text","id":"node/$text",""" +
                            """"lat":$lat,"lon":2.35,"score":0.0,"tokens":[],"areas":[],"tz":"Europe/Paris"}]""",
                    )
                }
                "/api/v6/plan" -> respondJson(fixture("plan").replaceFirst("\"mode\": \"BUS\"", "\"mode\": \"HIGHSPEED_RAIL\""))
                else -> error("unexpected ${request.url}")
            }
        }

    /** Geocoding: a station named [stopName] first, then the [city] (by default Strasbourg, 1.3 km away). */
    private fun stationBeforeCityMotis(
        stopName: String,
        city: String =
            """{"type":"PLACE","category":"place_6","name":"Strasbourg","id":"node/26686563","lat":48.584614,"lon":7.7507127,"score":-21.46,"tokens":[],"areas":[]}""",
    ) =
        MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        """
                        [
                          {"type":"STOP","name":"$stopName","id":"de-DELFI_fr:24067:1284","lat":48.58534,"lon":7.73407,"score":-21.57,"tokens":[],"areas":[]},
                          $city
                        ]
                        """.trimIndent(),
                    )
                "/api/v6/plan" -> respondJson(fixture("plan"))
                else -> error("unexpected ${request.url}")
            }
        }

    @Test
    fun `plan_journey sends the coordinates near the prime meridian without exponent`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "51.4779,0.0005", "to" to "Lyon Part-Dieu"))

            // not 5.0E-4: unreadable by MOTIS, and by parseCoordinates for the places near the origin
            assertEquals("51.4779,0.0005", motis.request("/api/v1/geocode").url.parameters["place"])
            assertEquals("51.4779,0.0005", motis.request("/api/v6/plan").url.parameters["fromPlace"])
        }
    }

    @Test
    fun `plan_journey refuses a cursor of the journeys between two cities for other places`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val cursor = StationPairsCursor(listOf(StationPair("a", "b", "c"))).encode()
            val result = client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "pageCursor" to cursor))

            assertEquals(true, result.isError)
            assertTrue(result.text().contains("'pageCursor' was returned for the journeys between two cities"), result.text())
            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v6/plan" })
        }
    }

    @Test
    fun `plan_journey takes the city rather than its station of the same name`() {
        val motis = stationBeforeCityMotis("Strasbourg")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "48.39,-4.48", "to" to "Strasbourg"))

            assertEquals("48.584614,7.7507127", motis.request("/api/v6/plan").url.parameters["toPlace"])
            // the default walk of the server, for the options of the view
            assertEquals(MotisGateway.DEFAULT_MAX_WALK_MINUTES, result.data(JourneyResult.serializer()).maxWalkMinutes)
        }
    }

    @Test
    fun `plan_journey takes the city rather than a mere stop of its name near the other end of the journey`() {
        // Transitous, "La Rochelle" near Paris: the station and the city, then a stop of Juilly (Seine-et-Marne)
        val city =
            """{"type":"PLACE","category":"place_6","name":"La Rochelle","id":"node/1","lat":46.159732,"lon":-1.1515951,"score":-22.89,"tokens":[],"areas":[]},""" +
                """{"type":"STOP","name":"La Rochelle","id":"juilly","lat":49.010567,"lon":2.7011826,"score":-22.1,"tokens":[],"areas":[]}"""
        val motis = MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        """[{"type":"STOP","name":"La Rochelle","id":"station","lat":46.152705,"lon":-1.145853,"score":-23.0,"tokens":[],"areas":[]},$city]""",
                    )
                "/api/v6/plan" -> respondJson(fixture("plan"))
                else -> error("unexpected ${request.url}")
            }
        }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "48.844,2.374", "to" to "La Rochelle"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("46.159732,-1.1515951", motis.request("/api/v6/plan").url.parameters["toPlace"])
        }
    }

    @Test
    fun `plan_journey keeps a station named otherwise than the city`() {
        val motis = stationBeforeCityMotis("Strasbourg Port du Rhin")
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "48.39,-4.48", "to" to "Strasbourg Port du Rhin"))

            assertEquals("de-DELFI_fr:24067:1284", motis.request("/api/v6/plan").url.parameters["toPlace"])
        }
    }

    @Test
    fun `plan_journey keeps the station when the place of the same name is not its city`() {
        listOf(
            // not a city
            """{"type":"PLACE","category":"museum_16","name":"Strasbourg","id":"node/1","lat":48.584614,"lon":7.7507127,"score":-21.46,"tokens":[],"areas":[]}""",
            // no category
            """{"type":"PLACE","name":"Strasbourg","id":"node/2","lat":48.584614,"lon":7.7507127,"score":-21.46,"tokens":[],"areas":[]}""",
            // much less likely
            """{"type":"PLACE","category":"place_6","name":"Strasbourg","id":"node/3","lat":48.584614,"lon":7.7507127,"score":-25.0,"tokens":[],"areas":[]}""",
            // a stop, not a place
            """{"type":"STOP","name":"Strasbourg","id":"other","lat":48.584614,"lon":7.7507127,"score":-21.46,"tokens":[],"areas":[]}""",
        ).forEach { city ->
            val motis = stationBeforeCityMotis("Strasbourg", city)
            withMcpClient(motis) { client ->
                client.callTool("plan_journey", mapOf("from" to "48.39,-4.48", "to" to "Strasbourg"))

                assertEquals("de-DELFI_fr:24067:1284", motis.request("/api/v6/plan").url.parameters["toPlace"], city)
            }
        }
    }

    @Test
    fun `plan_journey between addresses or points of interest goes door to door`() {
        listOf("ADDRESS" to null, "PLACE" to "museum_16", "PLACE" to "place_of_worship_16").forEach { [type, category] ->
            withMcpClient(citiesMotis(type, category)) { client ->
                val result = client.callTool("plan_journey", mapOf("from" to "Paris", "to" to "Nantes"))

                val journey = result.data(JourneyResult.serializer())
                assertEquals(listOf("WALK", "HIGHSPEED_RAIL", "WALK"), journey.itineraries.first().legs.map { it.mode }, "$type $category")
                assertTrue(!result.text().contains("stations of"), result.text())
            }
        }
    }

    @Test
    fun `plan_journey walks up to 25 minutes to the first stop and from the last stop by default`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "45.19,5.71"))

            val request = motis.request("/api/v6/plan")
            assertEquals("1500", request.url.parameters["maxPreTransitTime"])
            assertEquals("1500", request.url.parameters["maxPostTransitTime"])
        }
    }

    @Test
    fun `plan_journey sends the journey options to MOTIS`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result =
                client.callTool(
                    "plan_journey",
                    mapOf(
                        "from" to "45.7605,4.8597",
                        "to" to "Lyon Part-Dieu",
                        "walkingSpeed" to "slow",
                        "wheelchair" to true,
                        "transferMargin" to "COMFORTABLE",
                        "bike" to "ON_BOARD",
                    ),
                )

            val parameters = motis.request("/api/v6/plan").url.parameters
            assertEquals("0.8", parameters["pedestrianSpeed"])
            assertEquals("WHEELCHAIR", parameters["pedestrianProfile"])
            assertEquals("5", parameters["additionalTransferTime"])
            assertEquals("true", parameters["requireBikeTransport"])
            assertEquals("BIKE", parameters["preTransitModes"])
            assertEquals("BIKE", parameters["postTransitModes"])
            assertEquals("BIKE", parameters["directModes"])
            // the bike is ridden from/to coordinates: the destination stop is sent as its coordinates
            assertTrue(MotisGateway.parseCoordinates(parameters["toPlace"]!!) != null, parameters["toPlace"])
            assertTrue(
                result.text().contains("Options: walking speed SLOW, wheelchair, transfer margin COMFORTABLE, bike ON_BOARD."),
                result.text(),
            )
        }
    }

    @Test
    fun `plan_journey rides the bike from the origin only to a station`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "bike" to "TO_STATION"))

            val parameters = motis.request("/api/v6/plan").url.parameters
            assertEquals("es-RENFE-Larga-Distancia-y-AVE_87303", parameters["toPlace"])
            assertEquals("BIKE", parameters["preTransitModes"])
            assertEquals("WALK", parameters["postTransitModes"])
            assertEquals("WALK,BIKE", parameters["directModes"])
            assertEquals("false", parameters["requireBikeTransport"])
            assertNull(parameters["pedestrianSpeed"])
            assertNull(parameters["pedestrianProfile"])
        }
    }

    @Test
    fun `plan_journey rejects unknown option values`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Lyon", "to" to "Grenoble", "bike" to "TANDEM"))

            assertEquals(true, result.isError)
            assertEquals("Invalid argument: 'bike' must be one of NONE, TO_STATION, ON_BOARD", result.text())
        }
    }

    @Test
    fun `unknown places are tool errors`() {
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson("[]")
                    // not a stop id either
                    else -> respondJson("""{"error":"unknown feed id \"Nowhere\""}""", HttpStatusCode.NotFound)
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Nowhere", "to" to "45.7,4.8"))

            assertEquals(true, result.isError)
            assertEquals("No place found for \"Nowhere\"", result.text())
            // to tell it in the language of the reader
            assertEquals("""{"input":"Nowhere","argument":"from"}""", result.meta!!["notFound"].toString())
        }
    }

    @Test
    fun `plan_journey starts from the position of the user and searches the destination near the origin`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("position" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "language" to "fr"))

            assertNull(result.isError, result.text())
            assertEquals("45.7605,4.8597", motis.request("/api/v6/plan").url.parameters["fromPlace"])
            val geocode = motis.request("/api/v1/geocode").url.parameters
            assertEquals("45.7605,4.8597", geocode["place"])
            assertEquals("fr", geocode["language"])
        }
    }

    @Test
    fun `plan_journey searches the origin near the position of the user`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "Lyon Part-Dieu", "to" to "45.19,5.71", "position" to "45.75,4.85"))

            assertEquals("45.75,4.85", motis.request("/api/v1/geocode").url.parameters["place"])
            assertEquals("es-RENFE-Larga-Distancia-y-AVE_87303", motis.request("/api/v6/plan").url.parameters["fromPlace"])
        }
    }

    @Test
    fun `plan_journey requires an origin`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val missing = client.callTool("plan_journey", mapOf("to" to "Grenoble"))
            assertEquals("Invalid argument: 'from' or 'position' is required", missing.text())

            val invalid = client.callTool("plan_journey", mapOf("position" to "Lyon", "to" to "Grenoble"))
            assertEquals("Invalid argument: 'position' must be 'lat,lon'", invalid.text())
        }
    }

    @Test
    fun `plan_journey asks for the origin when the model writes one without knowing it`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            for (from in listOf("here", "Ma position", "current location", "Aquí")) {
                val result = client.callTool("plan_journey", mapOf("from" to from, "to" to "Grenoble"))
                assertEquals(true, result.isError, from)
                assertEquals(
                    "Invalid argument: 'from' is unknown (no position of the user): ask the user where they leave from",
                    result.text(),
                    from,
                )
            }
        }
    }

    @Test
    fun `plan_journey starts from the position of the user when the model writes here`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "here", "position" to "45.7605,4.8597", "to" to "Lyon Part-Dieu"))

            assertNull(result.isError, result.text())
            assertEquals("45.7605,4.8597", motis.request("/api/v6/plan").url.parameters["fromPlace"])
        }
    }

    @Test
    fun `the places are not taken for an unknown origin`() {
        assertTrue(isUnknownOrigin("Où je suis ?"))
        assertTrue(isUnknownOrigin("my current location"))
        assertFalse(isUnknownOrigin("Lyon Part-Dieu"))
        assertFalse(isUnknownOrigin("45.75,4.85"))
        assertFalse(isUnknownOrigin("Hier-Station"))
    }

    @Test
    fun `plan_journey explains that a geocoder id is not usable`() {
        withMcpClient(MockMotis { error("no MOTIS call expected") }) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "node/26692491", "to" to "Grenoble"))
            assertEquals(
                "\"node/26692491\" ('from') is the id of an address or point of interest, unknown to this tool: " +
                    "give its 'lat,lon' (given by search_places) or its name instead.",
                result.text(),
            )
        }
    }

    @Test
    fun `stop ids are resolved as stops, as the geocoder does not search them`() {
        val stopId = "es-RENFE-Larga-Distancia-y-AVE_87303"
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson("[]")
                    else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to stopId, "to" to "45.19,5.71"))

            assertNull(result.isError, result.text())
            assertEquals(stopId, motis.request("/api/v6/plan").url.parameters["fromPlace"])
            assertEquals(stopId, motis.request("/api/v6/stoptimes").url.parameters["stopId"])
        }
    }

    @Test
    fun `the id of a stop is not searched as a name`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            // the geocoder finds a place that looks like it: "Seft Trafik" for se-Trafiklab_740000001
            val result = client.callTool("reachability", mapOf("place" to "es-RENFE-Larga-Distancia-y-AVE_87303"))

            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v1/geocode" })
            assertNotEquals(true, result.isError, result.text())
            assertEquals("es-RENFE-Larga-Distancia-y-AVE_87303", motis.request("/api/v6/one-to-all").url.parameters["one"])
        }
    }

    @Test
    fun `unknown stop ids are tool errors`() {
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson("[]")
                    else -> respondJson("""{"error":"unknown feed id \"nope\""}""", HttpStatusCode.NotFound)
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("reachability", mapOf("place" to "nope_123"))

            assertEquals(true, result.isError)
            assertEquals("No place found for \"nope_123\"", result.text())
        }
    }

    @Test
    fun `stop ids are not reported unknown when MOTIS is unavailable`() {
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson("[]")
                    else -> respondJson("", HttpStatusCode.ServiceUnavailable)
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("reachability", mapOf("place" to "fr-horaires-sncf_87723197"))

            assertEquals(true, result.isError)
            assertEquals("Transitous servers temporarily unavailable (HTTP status 503): retry in a moment", result.text())
        }
    }

    @Test
    fun `plan_journey tells the area of the places asked by name`() {
        val match =
            """
            [{"id":"bordeaux","name":"Saint Michel","type":"STOP","lat":44.834,"lon":-0.563,"score":-21.85,
              "areas":[{"name":"Bordeaux","adminLevel":8,"matched":false,"default":true}],"tokens":[]}]
            """.trimIndent()
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> respondJson(match)
                    else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Saint-Michel", "to" to "45.19,5.71"))

            val journey = result.data(JourneyResult.serializer())
            assertEquals("Bordeaux", journey.from.area)
            assertNull(journey.to.area)
            assertTrue(result.text().startsWith("From Saint Michel (Bordeaux) to 45.19,5.71: "), result.text())
        }
    }

    @Test
    fun `ambiguous places are tool errors listing the candidates`() {
        // homonyms in different cities with the same score, and a platform of the best match (not a rival)
        val matches =
            """
            [
              {"id":"bordeaux","name":"Saint Michel","type":"STOP","lat":44.834,"lon":-0.563,"score":-21.85,"areas":[{"name":"Bordeaux","adminLevel":8,"matched":false,"default":true}],"tokens":[]},
              {"id":"bordeaux-2","name":"Saint Michel","type":"STOP","lat":44.835,"lon":-0.564,"score":-21.85,"areas":[],"tokens":[]},
              {"id":"bourges","name":"Saint Michel","type":"STOP","lat":47.105,"lon":2.424,"score":-21.5,"areas":[{"name":"Bourges","adminLevel":8,"matched":false,"default":true}],"tokens":[]},
              {"id":"paris","name":"Saint-Michel Notre-Dame","type":"STOP","lat":48.853,"lon":2.344,"score":-20.0,"areas":[],"tokens":[]}
            ]
            """.trimIndent()
        val motis = MockMotis { respondJson(matches) }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Saint-Michel"))

            assertEquals(true, result.isError)
            assertEquals(
                """
                "Saint-Michel" ('stop') is ambiguous, candidates:
                - Saint Michel — Bordeaux (44.834,-0.563): stopId="bordeaux"
                - Saint Michel — Bourges (47.105,2.424): stopId="bourges"
                Call this tool again with the argument of the intended candidate (no other tool is needed), or ask the user which one they mean when the conversation does not tell.
                """.trimIndent(),
                result.text(),
            )
            assertEquals("10", motis.requests.first { it.url.encodedPath == "/api/v1/geocode" }.url.parameters["numResults"])
        }
    }

    @Test
    fun `homonym cities a bit less likely than the best match are ambiguous`() {
        // Transitous in French: Brest, Belarus before Brest, France by 0.754
        val matches =
            """
            [
              {"id":"by","name":"Brest","type":"PLACE","category":"place_6","lat":52.094,"lon":23.685,"score":-17.702,"areas":[{"name":"Bélarus","adminLevel":2,"matched":false,"default":true}],"tokens":[]},
              {"id":"fr","name":"Brest","type":"PLACE","category":"place_6","lat":48.391,"lon":-4.485,"score":-16.948,"areas":[{"name":"France","adminLevel":2,"matched":false,"default":true}],"tokens":[]}
            ]
            """.trimIndent()
        withMcpClient(MockMotis { respondJson(matches) }) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Brest", "to" to "48.58,7.73"))

            assertEquals(true, result.isError)
            assertTrue(result.text().startsWith("\"Brest\" ('from') is ambiguous, candidates:\n"), result.text())
            assertTrue(result.text().contains("- Brest — France (48.391,-4.485): from=\"Brest@48.391,-4.485\"\n"), result.text())
        }
    }

    @Test
    fun `an ambiguous city, its own default area, is told by its country, its candidates in the meta of the error`() {
        fun versailles(id: String, lat: Double, lon: Double, region: String, country: String) =
            """{"id":"$id","name":"Versailles","type":"PLACE","lat":$lat,"lon":$lon,"score":-10.0,"tokens":[],"areas":[""" +
                """{"name":"$country","adminLevel":2,"matched":false,"default":false},""" +
                """{"name":"$region","adminLevel":4,"matched":false,"default":false},""" +
                """{"name":"Versailles","adminLevel":8,"matched":false,"default":true}]}"""
        val matches =
            "[" + versailles("fr", 48.80, 2.13, "Île-de-France", "France") + "," +
                versailles("us", 38.05, -84.73, "Kentucky", "États-Unis") + "]"
        withMcpClient(MockMotis { respondJson(matches) }) { client ->
            val result = client.callTool("explore_area", mapOf("place" to "Versailles"))

            assertEquals(true, result.isError)
            assertTrue(result.text().contains("- Versailles — France (48.8,2.13): place=\"Versailles@48.8,2.13\"\n"), result.text())
            val ambiguous = result.meta!!["ambiguous"]!!.jsonObject
            assertEquals("Versailles", ambiguous["input"]!!.jsonPrimitive.content)
            assertEquals("place", ambiguous["argument"]!!.jsonPrimitive.content)
            assertEquals(
                listOf("Versailles, France", "Versailles, États-Unis"),
                ambiguous["candidates"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content },
            )
            // at their position: their text, searched again, is not always found
            assertEquals(
                listOf("Versailles@48.8,2.13", "Versailles@38.05,-84.73"),
                ambiguous["candidates"]!!.jsonArray.map { it.jsonObject["place"]!!.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `ambiguous cities of the same country are told by their region`() {
        fun saintDenis(id: String, lat: Double, lon: Double, region: String) =
            """{"id":"$id","name":"Saint-Denis","type":"PLACE","lat":$lat,"lon":$lon,"score":-10.0,"tokens":[],"areas":[""" +
                """{"name":"France","adminLevel":2,"matched":false,"default":false},""" +
                """{"name":"$region","adminLevel":4,"matched":false,"default":false},""" +
                """{"name":"Saint-Denis","adminLevel":8,"matched":false,"default":true}]}"""
        val matches = "[" + saintDenis("idf", 48.94, 2.36, "Île-de-France") + "," + saintDenis("re", -20.88, 55.45, "La Réunion") + "]"
        withMcpClient(MockMotis { respondJson(matches) }) { client ->
            val result = client.callTool("explore_area", mapOf("place" to "Saint-Denis"))

            assertEquals(true, result.isError)
            assertEquals(
                listOf("Saint-Denis, Île-de-France", "Saint-Denis, La Réunion"),
                result.meta!!["ambiguous"]!!.jsonObject["candidates"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `a city, its own default area, has its country as area, not its region`() {
        // Transitous in French: Amsterdam in Hollande-Septentrionale, Pays-Bas
        val match =
            """{"id":"node/1","name":"Amsterdam","type":"PLACE","lat":52.37,"lon":4.89,"score":-10.0,"tokens":[],"areas":[""" +
                """{"name":"Pays-Bas","adminLevel":2,"matched":false,"default":false},""" +
                """{"name":"Hollande-Septentrionale","adminLevel":4,"matched":false,"default":false},""" +
                """{"name":"Amsterdam","adminLevel":8,"matched":false,"default":true}]}"""
        withMcpClient(MockMotis { respondJson("[$match]") }) { client ->
            val result = client.callTool("search_places", mapOf("text" to "Amsterdam"))

            assertEquals("Pays-Bas", result.data(SearchResult.serializer()).matches.single().area)
        }
    }

    @Test
    fun `a city searched with its region has the region as area, not also its own name`() {
        // "Versailles, Île-de-France": the region matched, the city its own default area
        val match =
            """{"id":"node/26692491","name":"Versailles","type":"PLACE","lat":48.80,"lon":2.13,"score":-10.0,"tokens":[],"areas":[""" +
                """{"name":"France","adminLevel":2,"matched":false,"default":false},""" +
                """{"name":"Île-de-France","adminLevel":4,"matched":true,"default":false},""" +
                """{"name":"Versailles","adminLevel":7,"matched":false,"default":false},""" +
                """{"name":"Versailles","adminLevel":8,"matched":false,"default":true}]}"""
        withMcpClient(MockMotis { respondJson("[$match]") }) { client ->
            val result = client.callTool("search_places", mapOf("text" to "Versailles, Île-de-France"))

            assertEquals("Île-de-France", result.data(SearchResult.serializer()).matches.single().area)
        }
    }

    /** Geocoding of `Brest`: the cities of Belarus and France, the plan otherwise. */
    private fun brestMotis() =
        MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        """
                        [
                          {"id":"by","name":"Brest","type":"PLACE","category":"place_6","lat":52.094,"lon":23.685,"score":-17.702,"areas":[{"name":"Bélarus","adminLevel":2,"matched":false,"default":true}],"tokens":[]},
                          {"id":"fr","name":"Brest","type":"PLACE","category":"place_6","lat":48.391,"lon":-4.485,"score":-16.948,"areas":[{"name":"France","adminLevel":2,"matched":false,"default":true}],"tokens":[]}
                        ]
                        """.trimIndent(),
                    )
                "/api/v6/plan" -> respondJson(fixture("plan"))
                else -> error("unexpected ${request.url}")
            }
        }

    @Test
    fun `an ambiguous city retried with the value of its candidate is still the city`() {
        val motis = brestMotis()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Brest@48.391,-4.485", "to" to "48.58,7.73"))

            assertNotEquals(true, result.isError, result.text())
            val geocode = motis.request("/api/v1/geocode").url.parameters
            assertEquals("Brest", geocode["text"])
            assertEquals("48.391,-4.485", geocode["place"])
            assertEquals("48.391,-4.485", motis.request("/api/v6/plan").url.parameters["fromPlace"])
            assertEquals("Brest", result.data(JourneyResult.serializer()).from.name)
            // the stations are told from/to a city only
            assertTrue(result.text().contains("Departure stations differ"), result.text())
        }
    }

    @Test
    fun `a named place without match at its coordinates keeps its name`() {
        val motis = brestMotis()
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Brest@47.0,-1.0", "to" to "48.58,7.73"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("47,-1", motis.request("/api/v6/plan").url.parameters["fromPlace"])
            assertEquals("Brest", result.data(JourneyResult.serializer()).from.name)
            assertFalse(result.text().contains("Departure stations differ"), result.text())
        }
    }

    /**
     * Geocoding of a city named [city] at [cityAt] (45.75,4.83 by default): the city first without type; the stops of
     * that name elsewhere first by name, then [byName]; around the city, its stops [nearCity] (see [station]) among a
     * bus stop elsewhere. [otherCity]: a city of the same name, after the first one.
     */
    private fun cityMotis(
        city: String,
        vararg nearCity: String,
        otherCity: String? = null,
        cityAt: Pair<Double, Double> = 45.75 to 4.83,
        byName: List<String> = emptyList(),
        onMap: List<String>? = null,
    ) =
        MockMotis { request ->
            val params = request.url.parameters
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        when {
                            params["type"] == null ->
                                listOfNotNull(
                                    """{"type":"PLACE","category":"place_6","name":"$city","id":"node/1","lat":${cityAt.first},"lon":${cityAt.second},"score":-20.0,"tokens":[],"areas":[]}""",
                                    otherCity,
                                ).joinToString(",", "[", "]")
                            params["place"] == null ->
                                (
                                    listOf(
                                        """{"type":"STOP","name":"$city","id":"ottawa","lat":45.41,"lon":-75.70,"score":-20.0,"tokens":[],"areas":[],"modes":["BUS"]}""",
                                        """{"type":"STOP","name":"$city","id":"marles","lat":50.50,"lon":2.49,"score":-20.1,"tokens":[],"areas":[],"modes":["BUS"]}""",
                                    ) + byName
                                ).joinToString(",", "[", "]")
                            else ->
                                (
                                    listOf(
                                        """{"type":"STOP","name":"$city","id":"ottawa","lat":45.41,"lon":-75.70,"score":-20.0,"tokens":[],"areas":[],"modes":["TRAM"]}""",
                                        """{"type":"STOP","name":"ENS $city","id":"ens","lat":45.73,"lon":4.82,"score":-21.0,"tokens":[],"areas":[],"modes":["TRAM","BUS"]}""",
                                    ) + nearCity
                                ).joinToString(",", "[", "]")
                        },
                    )
                "/api/v6/stoptimes" -> respondJson(fixture("stoptimes"))
                // without stations on the map: MOTIS fails, the stations found by name are used
                "/api/v6/map/stops" ->
                    onMap?.let { respondJson(it.joinToString(",", "[", "]")) }
                        ?: respondJson("""{"error":"unavailable"}""", HttpStatusCode.InternalServerError)
                else -> error("unexpected ${request.url}")
            }
        }

    /** A station of the map ("/api/v6/map/stops"). */
    private fun mapStation(id: String, name: String, lat: Double, lon: Double, vararg modes: String) =
        """{"name":"$name","stopId":"$id","lat":$lat,"lon":$lon,"modes":[${modes.joinToString(",") { "\"$it\"" }}]}"""

    private fun station(id: String, name: String, lat: Double, lon: Double, vararg modes: String) =
        """{"type":"STOP","name":"$name","id":"$id","lat":$lat,"lon":$lon,"score":-22.0,"tokens":[],"areas":[],"modes":[${modes.joinToString(",") { "\"$it\"" }}]}"""

    @Test
    fun `the stop of a city is one of its main railway stations, not a stop of that name elsewhere`() {
        val motis =
            cityMotis(
                "Lyon",
                station("vaise", "Lyon Vaise", 45.78, 4.80, "REGIONAL_RAIL"),
                station("perrache", "Lyon Perrache", 45.748, 4.825, "HIGHSPEED_RAIL", "REGIONAL_RAIL", "BUS"),
                station("part-dieu", "Lyon Part-Dieu", 45.76, 4.86, "HIGHSPEED_RAIL", "BUS"),
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Lyon"))

            assertEquals(true, result.isError)
            assertTrue(
                result.text().startsWith(
                    """
                    "Lyon" ('stop') is ambiguous, candidates:
                    - Lyon Perrache (45.748,4.825): stopId="perrache"
                    - Lyon Part-Dieu (45.76,4.86): stopId="part-dieu"
                    Call this tool again
                    """.trimIndent(),
                ),
                result.text(),
            )
            assertEquals("45.75,4.83", motis.requests.last { it.url.encodedPath == "/api/v1/geocode" }.url.parameters["place"])
        }
    }

    @Test
    fun `the stop of a city with one main railway station is that station`() {
        val motis = cityMotis("Bordeaux", station("st-jean", "Bordeaux-St-Jean", 45.75, 4.84, "HIGHSPEED_RAIL", "REGIONAL_RAIL"))
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Bordeaux"))

            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "st-jean" })
        }
    }

    @Test
    fun `search_places of stops lists the railway stations of a city first, the main ones first`() {
        val motis =
            cityMotis(
                "Lyon",
                station("vaise", "Lyon Vaise", 45.78, 4.80, "REGIONAL_RAIL"),
                station("part-dieu", "Lyon Part-Dieu", 45.76, 4.86, "LONG_DISTANCE", "BUS"),
                // a station of that name too far from the city
                station("far", "Lyon Saint-Exupéry", 45.72, 5.08, "HIGHSPEED_RAIL"),
            )
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Lyon", "types" to listOf("STOP"), "limit" to 4)).data(SearchResult.serializer())

            assertEquals(listOf("part-dieu", "vaise", "ottawa", "marles"), search.matches.map { it.id })
        }
    }

    @Test
    fun `the stop of a city is its high speed station, kept once when in two feeds`() {
        val motis =
            cityMotis(
                "Marseille",
                station("blancarde", "Marseille-Blancarde", 45.745, 4.85, "LONG_DISTANCE", "REGIONAL_RAIL"),
                // the same station in two feeds, 40 m apart
                station("renfe", "Marseille St Charles", 45.7535, 4.8322, "HIGHSPEED_RAIL", "LONG_DISTANCE"),
                station("swiss", "Marseille-Saint-Charles", 45.7538, 4.8319, "HIGHSPEED_RAIL", "SUBWAY"),
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Marseille"))

            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "renfe" })
        }
    }

    @Test
    fun `close stations of different names are not merged, the same station of other names is`() {
        val motis =
            cityMotis(
                "Paris",
                station("nord", "Paris Nord", 45.7539, 4.8303, "HIGHSPEED_RAIL"),
                // 520 m from Paris Nord
                station("est", "Paris-Est", 45.75, 4.8341, "HIGHSPEED_RAIL"),
                station("nord-2", "Gare du Nord", 45.7541, 4.8305, "HIGHSPEED_RAIL", "SUBURBAN"),
                station("lyon", "Paris Gare de Lyon", 45.745, 4.84, "HIGHSPEED_RAIL"),
                station("lyon-2", "Gare de Lyon", 45.7452, 4.8402, "HIGHSPEED_RAIL"),
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Paris"))

            assertEquals(true, result.isError)
            val candidates = result.text().lines().filter { it.startsWith("- ") }.map { it.substringAfter("stopId=") }
            assertEquals(listOf("\"nord\"", "\"est\"", "\"lyon\""), candidates)
        }
    }

    @Test
    fun `the stations of the map around a city named after it complete those the geocoder finds`() {
        val motis =
            cityMotis(
                "Paris",
                station("nord", "Paris Nord", 45.7539, 4.8303, "HIGHSPEED_RAIL"),
                onMap =
                    listOf(
                        // the same station as found by name, of another feed
                        mapStation("nord-2", "Paris Gare du Nord", 45.7541, 4.8305, "HIGHSPEED_RAIL", "REGIONAL_RAIL"),
                        mapStation("lyon", "Paris Gare de Lyon Hall 1 - 2", 45.745, 4.84, "HIGHSPEED_RAIL", "REGIONAL_RAIL"),
                        mapStation("lyon-ch", "Paris Gare de Lyon", 45.7452, 4.8402, "HIGHSPEED_RAIL"),
                        mapStation("saint-lazare", "Paris Saint-Lazare", 45.76, 4.82, "REGIONAL_RAIL"),
                        // close to the city, not named after it
                        mapStation("saint-denis", "Saint-Denis", 45.77, 4.83, "HIGHSPEED_RAIL"),
                        // named after the city, too far
                        mapStation("far", "Paris Far", 46.5, 4.83, "HIGHSPEED_RAIL"),
                    ),
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Paris"))

            assertEquals(true, result.isError)
            val candidates = result.text().lines().filter { it.startsWith("- ") }.map { it.substringAfter("stopId=") }
            assertEquals(listOf("\"nord\"", "\"lyon\""), candidates)
            val map = motis.requests.first { it.url.encodedPath == "/api/v6/map/stops" }.url.parameters
            assertEquals("true", map["grouped"])
            // a single comma-separated value: MOTIS (Transitous) reads the first one of repeated modes only
            assertEquals(
                listOf("HIGHSPEED_RAIL,LONG_DISTANCE,NIGHT_RAIL,REGIONAL_FAST_RAIL,REGIONAL_RAIL,SUBURBAN"),
                map.getAll("modes"),
            )
        }
    }

    @Test
    fun `a station of the map named after the city in the language of the feed is one of its stations`() {
        val motis =
            cityMotis(
                "München",
                station("ost", "München Ost", 48.1274, 11.6046, "HIGHSPEED_RAIL"),
                // "Munich Hbf" in French
                onMap = listOf(mapStation("hbf", "München Hbf", 48.14023, 11.55834, "HIGHSPEED_RAIL", "REGIONAL_RAIL")),
                cityAt = 48.137 to 11.575,
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "München", "language" to "de"))

            assertEquals(true, result.isError)
            val candidates = result.text().lines().filter { it.startsWith("- ") }.map { it.substringAfter("stopId=") }
            assertEquals(listOf("\"ost\"", "\"hbf\""), candidates)
        }
    }

    @Test
    fun `search_places of stops by a name lists a station of two feeds once`() {
        val motis =
            MockMotis { _ ->
                respondJson(
                    listOf(
                        station("eurostar", "Paris Nord", 48.8809, 2.3553, "HIGHSPEED_RAIL"),
                        station("sncf", "Paris Nord (FR)", 48.8801, 2.3549, "HIGHSPEED_RAIL", "REGIONAL_RAIL"),
                        // the stops of a street, on each side: two stops
                        station("bus-1", "Paris Nord", 48.8810, 2.3560, "BUS"),
                        station("bus-2", "Paris Nord", 48.8811, 2.3561, "BUS"),
                    ).joinToString(",", "[", "]"),
                )
            }
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Paris Nord", "types" to listOf("STOP"))).data(SearchResult.serializer())

            assertEquals(listOf("eurostar", "bus-1", "bus-2"), search.matches.map { it.id })
        }
    }

    @Test
    fun `search_places does not repeat the area a stop is named after`() {
        val area = """[{"name":"Paris","adminLevel":8.0,"matched":false,"default":true}]"""
        val motis =
            MockMotis { _ ->
                respondJson(
                    """[{"type":"STOP","name":"Paris-Est","id":"est","lat":48.877,"lon":2.359,"score":-20.0,"tokens":[],"areas":$area},""" +
                        """{"type":"STOP","name":"Saint-Lazare","id":"lazare","lat":48.876,"lon":2.325,"score":-21.0,"tokens":[],"areas":$area}]""",
                )
            }
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Paris", "types" to listOf("STOP"))).data(SearchResult.serializer())

            assertEquals(listOf(null, "Paris"), search.matches.map { it.area })
        }
    }

    @Test
    fun `a station of two feeds 430 m apart is kept once, another station as close is kept`() {
        val motis =
            cityMotis(
                "Lille",
                station("flandres", "Lille Flandres", 45.7533, 4.833, "HIGHSPEED_RAIL"),
                station("flandres-be", "Lille Flandres (FR)", 45.75, 4.83, "REGIONAL_RAIL"),
                station("europe", "Lille Europe", 45.7559, 4.8387, "HIGHSPEED_RAIL"),
            )
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Lille", "types" to listOf("STOP"), "limit" to 3)).data(SearchResult.serializer())

            assertEquals(listOf("flandres", "europe"), search.matches.map { it.id }.take(2))
            assertFalse(search.matches.any { it.id == "flandres-be" }, search.matches.toString())
        }
    }

    @Test
    fun `the board of a station put at the wrong place by its feed is the one of the other feeds`() {
        val far = station("nl-OpenOV_stoparea:28347", "Moutiers-Salins-Brides", 45.48052, 6.5214, "HIGHSPEED_RAIL")
        val sncf = station("fr-horaires-sncf_1", "Moûtiers-Salins-Brides-les-B.", 45.48647, 6.5314, "HIGHSPEED_RAIL", "REGIONAL_RAIL")
        val motis =
            MockMotis { request ->
                when (request.url.encodedPath) {
                    // the station is found by its name only, near its place
                    "/api/v1/geocode" -> respondJson(if (request.url.parameters["place"] != null) "[$sncf]" else "[$far]")
                    "/api/v6/stoptimes" -> respondJson(fixture("stoptimes"))
                    else -> error("unexpected ${request.url}")
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Moutiers Salins Brides"))

            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "fr-horaires-sncf_1" })
        }
    }

    @Test
    fun `search_places lists once a station of the same code, at its place`() {
        val motis =
            MockMotis { _ ->
                respondJson(
                    listOf(
                        station("nl-OpenOV_stoparea:28347", "Moutiers-Salins-Brides", 45.48052, 6.5214, "HIGHSPEED_RAIL"),
                        station("fr-horaires-sncf_1", "Moûtiers-Salins-Brides-les-B.", 45.48647, 6.5314, "HIGHSPEED_RAIL", "REGIONAL_RAIL"),
                    ).joinToString(",", "[", "]"),
                )
            }
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Moutiers Salins", "types" to listOf("STOP"))).data(SearchResult.serializer())

            assertEquals(listOf("fr-horaires-sncf_1"), search.matches.map { it.id })
        }
    }

    @Test
    fun `a station of two feeds named otherwise is kept once`() {
        val motis =
            cityMotis(
                "Strasbourg",
                station("sncf", "Strasbourg", 48.58497, 7.73458, "HIGHSPEED_RAIL"),
                // a word for station after the city
                station("db", "Strasbourg Bahnhof", 48.5853, 7.7341, "HIGHSPEED_RAIL", "REGIONAL_RAIL"),
                // the abbreviation of a word for station
                station("bf", "Strasbourg Bf", 48.5851, 7.7344, "HIGHSPEED_RAIL"),
                cityAt = 48.5846 to 7.7507,
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Strasbourg"))

            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "sncf" })
        }
    }

    @Test
    fun `a station unknown to the stations of the application, followed by a word for station, is kept once`() {
        val motis =
            cityMotis(
                "Utopia",
                station("a", "Utopia", 10.0, 10.0, "HIGHSPEED_RAIL"),
                station("b", "Utopia Bf", 10.001, 10.001, "HIGHSPEED_RAIL"),
                cityAt = 10.0 to 10.0,
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Utopia"))

            assertNotEquals(true, result.isError, result.text())
        }
    }

    @Test
    fun `search_places of stops does not list again the copy of a station of the city`() {
        val copy = station("flandres-be", "Lille Flandres (FR)", 45.75, 4.83, "REGIONAL_RAIL")
        val motis = cityMotis("Lille", station("flandres", "Lille Flandres", 45.7533, 4.833, "HIGHSPEED_RAIL"), copy, byName = listOf(copy))
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Lille", "types" to listOf("STOP"))).data(SearchResult.serializer())

            assertEquals(listOf("flandres", "ottawa", "marles"), search.matches.map { it.id })
        }
    }

    @Test
    fun `a failure of the search of the city leaves the stops found by name`() {
        val motis =
            MockMotis { request ->
                when {
                    // not a 429, which pauses the calls (UpstreamGuardTest)
                    request.url.encodedPath == "/api/v1/geocode" && request.url.parameters["type"] == null ->
                        respondJson("", HttpStatusCode.BadGateway)
                    request.url.encodedPath == "/api/v1/geocode" ->
                        respondJson("""[{"type":"STOP","name":"Lyon","id":"marles","lat":50.50,"lon":2.49,"score":-20.0,"tokens":[],"areas":[],"modes":["BUS"]}]""")
                    request.url.encodedPath == "/api/v6/stoptimes" -> respondJson(fixture("stoptimes"))
                    // the main station of Lyon, not found by name: none on this map
                    request.url.encodedPath.endsWith("/map/stops") -> respondJson("[]")
                    else -> error("unexpected ${request.url}")
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Lyon"))
            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "marles" })

            val search = client.callTool("search_places", mapOf("text" to "Lyon", "types" to listOf("STOP"))).data(SearchResult.serializer())
            assertEquals(listOf("marles"), search.matches.map { it.id })
        }
    }

    @Test
    fun `a stop id given as the stop name is not looked for as a city`() {
        val motis = cityMotis("Lyon", station("part-dieu", "Lyon Part-Dieu", 45.76, 4.86, "HIGHSPEED_RAIL"))
        withMcpClient(motis) { client ->
            client.callTool("departures", mapOf("stop" to "fr-horaires-sncf_FR::LMU:8d3fa4b0"))

            assertTrue(motis.requests.none { it.url.encodedPath == "/api/v1/geocode" && it.url.parameters["type"] == null })
        }
    }

    /** A village of the same name as the city of [cityMotis], almost as likely, at 51.24,4.82. */
    private val homonymVillage: String =
        """{"type":"PLACE","category":"place_8","name":"Lille","id":"node/2","lat":51.24,"lon":4.82,"score":-20.75,"tokens":[],"areas":[]}"""

    @Test
    fun `a homonym city without railway station does not compete with the stations of the city`() {
        val motis = cityMotis("Lille", station("flandres", "Lille Flandres", 45.7533, 4.833, "HIGHSPEED_RAIL"), otherCity = homonymVillage)
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Lille"))

            assertNotEquals(true, result.isError, result.text())
            assertTrue(motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.all { it.url.parameters["stopId"] == "flandres" })
        }
    }

    @Test
    fun `the stations of homonym cities almost as likely are ambiguous`() {
        val motis =
            cityMotis(
                "Lille",
                station("flandres", "Lille Flandres", 45.7533, 4.833, "HIGHSPEED_RAIL"),
                station("village", "Lille", 51.241, 4.821, "REGIONAL_RAIL"),
                otherCity = homonymVillage,
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Lille"))

            assertEquals(true, result.isError)
            val candidates = result.text().lines().filter { it.startsWith("- ") }.map { it.substringAfter("stopId=") }
            assertEquals(listOf("\"flandres\"", "\"village\""), candidates)
        }
    }

    @Test
    fun `search_places of stops near a position does not put the stations of a city of that name first`() {
        val motis = cityMotis("Lyon", station("part-dieu", "Lyon Part-Dieu", 45.76, 4.86, "LONG_DISTANCE"))
        withMcpClient(motis) { client ->
            val search =
                client
                    .callTool("search_places", mapOf("text" to "Lyon", "types" to listOf("STOP"), "near" to "48.84,2.37"))
                    .data(SearchResult.serializer())

            // the order of the geocoder near the position
            assertEquals(listOf("ottawa", "ens", "part-dieu"), search.matches.map { it.id })
            assertTrue(motis.requests.none { it.url.parameters["type"] == null })
        }
    }

    @Test
    fun `search_places of all the types does not look for the stations of a city`() {
        val motis = cityMotis("Lyon", station("part-dieu", "Lyon Part-Dieu", 45.76, 4.86, "LONG_DISTANCE"))
        withMcpClient(motis) { client ->
            val search = client.callTool("search_places", mapOf("text" to "Lyon")).data(SearchResult.serializer())

            assertEquals(listOf("node/1"), search.matches.map { it.id })
            assertEquals(1, motis.requests.size)
        }
    }

    @Test
    fun `ambiguous candidates without area are listed with their stop id`() {
        val matches =
            """
            [
              {"id":"lyon","name":"Gare","type":"STOP","lat":45.76,"lon":4.86,"score":-20.0,"areas":[],"tokens":[]},
              {"id":"paris","name":"GARE","type":"STOP","lat":48.84,"lon":2.37,"score":-20.1,"areas":[],"tokens":[]}
            ]
            """.trimIndent()
        withMcpClient(MockMotis { respondJson(matches) }) { client ->
            val result = client.callTool("departures", mapOf("stop" to "Gare"))

            assertEquals(true, result.isError)
            assertTrue(result.text().contains("- Gare (45.76,4.86): stopId=\"lyon\"\n- Gare (48.84,2.37): stopId=\"paris\"\n"), result.text())
        }
    }

    /**
     * Geocoding of `Brest` (Belarus before France, as Transitous in French) and of [others] (`name lat,lon`), the countries
     * of their coordinates (Belarus beyond 51° north, Spain south of 43.5°, France else), the plan otherwise.
     */
    private fun brestMotis(vararg others: Pair<String, String>) =
        MockMotis { request ->
            fun place(id: String, name: String, lat: Double, lon: Double) =
                """{"type":"PLACE","category":"place_6","name":"$name","id":"$id","lat":$lat,"lon":$lon,"score":-17.0,"tokens":[],"areas":[]}"""
            when (request.url.encodedPath) {
                "/api/v1/geocode" -> {
                    val text = request.url.parameters["text"].orEmpty()
                    val other = others.firstOrNull { it.first.equals(text, ignoreCase = true) }
                    respondJson(
                        if (other == null) {
                            "[" + place("by", "Brest", 52.094, 23.685) + "," + place("fr", "Brest", 48.391, -4.485) + "]"
                        } else {
                            val (lat, lon) = other.second.split(",").map(String::toDouble)
                            "[" + place(other.first, other.first, lat, lon) + "]"
                        },
                    )
                }
                "/api/v1/reverse-geocode" -> {
                    val (lat, lon) = request.url.parameters["place"]!!.split(",").map(String::toDouble)
                    val country = if (lat > 51) "BY" else if (lat < 43.5) "ES" else "FR"
                    respondJson("[" + place("r", "here", lat, lon).dropLast(1) + ""","country":"$country"}]""")
                }
                "/api/v6/plan" -> respondJson(fixture("plan"))
                else -> error("unexpected ${request.url}")
            }
        }

    @Test
    fun `an ambiguous origin is the only candidate in the country of the destination`() {
        val motis = brestMotis("Strasbourg" to "48.585,7.735")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Brest", "to" to "Strasbourg"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("48.391,-4.485", motis.request("/api/v6/plan").url.parameters["fromPlace"])
        }
    }

    @Test
    fun `an ambiguous destination is the only candidate in the country of the origin`() {
        val motis = brestMotis("Strasbourg" to "48.585,7.735")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Strasbourg", "to" to "Brest"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("48.391,-4.485", motis.request("/api/v6/plan").url.parameters["toPlace"])
        }
    }

    @Test
    fun `an ambiguous origin without candidate in the country of the destination is still ambiguous`() {
        withMcpClient(brestMotis("Madrid" to "40.417,-3.704")) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Brest", "to" to "Madrid"))

            assertEquals(true, result.isError)
            assertTrue(result.text().startsWith("\"Brest\" ('from') is ambiguous, candidates:\n"), result.text())
        }
    }

    @Test
    fun `a city named as a station of the metro of the origin is the city`() {
        // from Paris, "Rennes" is a station of its metro, and a city
        val motis =
            MockMotis { request ->
                fun place(id: String, name: String, type: String, lat: Double, lon: Double) =
                    """{"type":"$type","category":"place_6","name":"$name","id":"$id","lat":$lat,"lon":$lon,"score":-10.0,"tokens":[],"areas":[]}"""
                when (request.url.encodedPath) {
                    "/api/v1/geocode" -> {
                        val text = request.url.parameters["text"].orEmpty()
                        val near = request.url.parameters["place"]
                        respondJson(
                            when {
                                text == "Paris" -> "[" + place("paris", "Paris", "PLACE", 48.857, 2.352) + "]"
                                near != null && near.startsWith("48.85") -> "[" + place("rennes-metro", "Rennes", "STOP", 48.848, 2.328) + "]"
                                else -> "[" + place("rennes", "Rennes", "PLACE", 48.111, -1.680) + "]"
                            },
                        )
                    }
                    "/api/v6/plan" -> respondJson(fixture("plan"))
                    else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "Paris", "to" to "Rennes"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("48.111,-1.68", motis.request("/api/v6/plan").url.parameters["toPlace"])
        }
    }

    @Test
    fun `a journey from a place to the same place asks the origin`() {
        val motis = brestMotis("Lyon" to "45.76,4.83")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "lyon", "to" to "Lyon"))

            assertEquals(true, result.isError)
            assertTrue(result.text().contains("'from' and 'to' are the same place (\"Lyon\")"), result.text())
            assertTrue(motis.requests.isEmpty())
        }
    }

    /** Geocoding of `Versailles`: [matches] as `name lat,lon` places of equal score, the plan otherwise. */
    private fun versaillesMotis(vararg matches: Pair<String, String>) =
        MockMotis { request ->
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        matches.joinToString(",", "[", "]") { [area, coordinates] ->
                            val (lat, lon) = coordinates.split(",")
                            """{"type":"PLACE","name":"Versailles","id":"$area","lat":$lat,"lon":$lon,"score":-10.0,""" +
                                """"tokens":[],"areas":[{"name":"$area","adminLevel":8,"matched":false,"default":true}]}"""
                        },
                    )
                "/api/v6/plan" -> respondJson(fixture("plan"))
                else -> error("unexpected ${request.url}")
            }
        }

    @Test
    fun `plan_journey ignores the homonyms far from the other end of the journey`() {
        // the closest one wins even when not the best match of the geocoder
        val motis = versaillesMotis("Kentucky" to "38.05,-84.73", "Yvelines" to "48.80,2.13", "Missouri" to "38.43,-92.84")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "48.844,2.374", "to" to "Versailles"))

            assertNotEquals(true, result.isError, result.text())
            assertEquals("48.8,2.13", motis.request("/api/v6/plan").url.parameters["toPlace"])
        }
    }

    @Test
    fun `plan_journey lists the homonyms close to the other end of the journey`() {
        val motis = versaillesMotis("Yvelines" to "48.80,2.13", "Eure" to "49.10,1.15", "Kentucky" to "38.05,-84.73")
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "48.844,2.374", "to" to "Versailles"))

            assertEquals(true, result.isError)
            assertTrue(result.text().startsWith("\"Versailles\" ('to') is ambiguous, candidates:\n"), result.text())
            assertTrue(result.text().contains("- Versailles — Yvelines (48.8,2.13): to=\"Versailles@48.8,2.13\"\n"), result.text())
            assertTrue(result.text().contains("- Versailles — Eure (49.1,1.15): to=\"Versailles@49.1,1.15\"\n"), result.text())
            assertFalse(result.text().contains("Kentucky"), result.text())
        }
    }

    @Test
    fun `MOTIS failures without error body are tool errors`() {
        withMcpClient(MockMotis { respondJson("oops", HttpStatusCode.InternalServerError) }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "trip"))

            assertEquals(true, result.isError)
            assertEquals("Transitous servers unreachable or invalid response: retry in a moment", result.text())
        }
    }

    @Test
    fun `MOTIS unavailable is told to the pages of the views, with its name`() {
        withMcpClient(MockMotis { respondJson("", HttpStatusCode.TooManyRequests) }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "trip"))

            assertEquals("Transitous servers overloaded (rate limit reached): retry in a moment", result.text())
            assertEquals("""{"server":"Transitous"}""", result.meta!!["unavailable"].toString())

            // the trips are paused for a moment, not sent
            val paused = client.callTool("trip_details", mapOf("tripId" to "trip"))
            assertEquals(
                "Transitous servers overloaded, they asked to slow down: retry in ${DEFAULT_RATE_LIMIT_PAUSE.inWholeSeconds} s",
                paused.text(),
            )
            assertEquals(
                """{"server":"Transitous","retryAfterSeconds":${DEFAULT_RATE_LIMIT_PAUSE.inWholeSeconds}}""",
                paused.meta!!["unavailable"].toString(),
            )
        }
    }

    @Test
    fun `plan_journey asks MOTIS once for the same journey within a minute`() {
        val motis = transitous()
        withMcpClient(motis) { client ->
            val args = mapOf("from" to "45.7605,4.8597", "to" to "Lyon Part-Dieu", "time" to "2026-10-12T22:00:00+02:00")
            val first = client.callTool("plan_journey", args)
            // the same minute
            val second = client.callTool("plan_journey", args + ("time" to "2026-10-12T22:00:40+02:00"))
            client.callTool("plan_journey", args + ("count" to 3))

            assertEquals(first.text(), second.text())
            assertEquals(2, motis.requests.count { it.url.encodedPath == "/api/v6/plan" })
        }
    }

    @Test
    fun `network errors are tool errors asking to retry`() {
        withMcpClient(MockMotis { throw java.io.IOException("connection reset") }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "trip"))

            assertEquals(true, result.isError)
            assertEquals("Transitous servers unreachable or invalid response: retry in a moment", result.text())
        }
    }

    @Test
    fun `transient HTTP statuses are tool errors asking to retry`() {
        withMcpClient(MockMotis { respondJson("", HttpStatusCode.ServiceUnavailable) }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "trip"))

            assertEquals(true, result.isError)
            assertEquals("Transitous servers temporarily unavailable (HTTP status 503): retry in a moment", result.text())
        }
        withMcpClient(MockMotis { respondJson("", HttpStatusCode.TooManyRequests) }) { client ->
            val result = client.callTool("trip_details", mapOf("tripId" to "trip"))

            assertEquals("Transitous servers overloaded (rate limit reached): retry in a moment", result.text())
        }
    }

    @Test
    fun `data_sources without place lists the sources of the server`() {
        val motis = MockMotis { error("no MOTIS call expected") }
        withMcpClient(motis) { client ->
            val result = client.callTool("data_sources", emptyMap())

            val sources = result.data(DataSourcesResult.serializer())
            assertNull(sources.area)
            assertEquals(
                listOf("Transitous", "OpenStreetMap", "SNCF open data (transport.data.gouv.fr)", "Trenitalia France open data (transport.data.gouv.fr)", "Renfe Data", "© OpenStreetMap (https://www.openstreetmap.org/copyright) contributors"),
                sources.sources.map { it.name },
            )
            assertEquals("https://transitous.org/sources/", sources.sources.first().url)
            assertTrue(sources.feeds.isEmpty())
            assertTrue(result.text().contains("Give a place to know the feeds and operators covering it."), result.text())
        }
    }

    @Test
    fun `data_sources of a place lists its feeds, the operators of their main stops and the rental providers`() {
        val rentals = MotisToolsTest::class.java.getResource("/rentals-paris.json")!!.readText()
        val motis =
            MockMotis { request ->
                when {
                    request.url.encodedPath == "/api/v1/rentals" -> respondJson(rentals)
                    // one feed failing does not fail the tool
                    request.url.parameters["stopId"] == "it-trenitalia_870072319" -> respondJson("""{"error":"failure"}""", HttpStatusCode.InternalServerError)
                    else -> respondJson(fixture(FIXTURES.getValue(request.url.encodedPath)))
                }
            }
        withMcpClient(motis) { client ->
            val result = client.callTool("data_sources", mapOf("place" to "45.7605,4.8597", "radiusKm" to 0.5))

            val sources = result.data(DataSourcesResult.serializer())
            assertEquals("45.7605,4.8597 (0.5 km)", sources.area)
            assertEquals("fr-lyon-tcl", sources.feeds.first().id)
            assertEquals(7, sources.feeds.first().stops)
            assertEquals(listOf("BUS", "TRAM"), sources.feeds.first().modes)
            assertEquals(5, sources.feeds.size)
            // the departures of the main stop of the first feeds: one call per feed
            val sampled = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" }.map { it.url.parameters["stopId"] }
            assertEquals(5, sampled.size)
            assertEquals(sources.feeds.map { it.id }.toSet(), sampled.map { feedOf(it) }.toSet())
            // the operators deduplicated, with the feed of their line; the SNCF real time is kept where the SNCF runs
            assertEquals(listOf("SNCF VOYAGEURS" to "fr-horaires-sncf"), sources.operators.map { it.name to it.feed })
            assertNull(sources.operators.single().url)
            assertTrue(sources.sources.any { it.name.startsWith("SNCF") })
            assertEquals(listOf("Lime Paris Proper", "Paris", "Zeus Konstanz"), sources.rentalProviders.map { it.name })
            assertNull(sources.rentalProviders.first().operator)
            val text = result.text()
            assertTrue(text.contains("- fr-lyon-tcl: 7 stop(s), BUS,TRAM\n"), text)
            assertTrue(text.contains("- SNCF VOYAGEURS, feed fr-horaires-sncf\n"), text)
        }
    }
}
