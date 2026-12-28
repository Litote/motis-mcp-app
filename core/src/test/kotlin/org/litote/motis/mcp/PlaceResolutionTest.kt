package org.litote.motis.mcp

import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import org.litote.motis.mcp.dto.SearchResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The places meant by a name that the geocoder does not find, or not first. */
class PlaceResolutionTest {
    /** Geocoding of [stops] (type STOP), of [places] (any type), those near a position being [near]; [map]: the stops of the map. */
    private fun motis(
        stops: List<String> = emptyList(),
        places: List<String> = emptyList(),
        near: List<String> = places,
        map: List<String> = emptyList(),
    ): MockMotis =
        MockMotis { request ->
            val params = request.url.parameters
            when (request.url.encodedPath) {
                "/api/v1/geocode" ->
                    respondJson(
                        when {
                            params["type"] != null -> stops
                            params["place"] != null -> near
                            else -> places
                        }.joinToString(",", "[", "]"),
                    )
                "/api/v6/map/stops" -> respondJson(map.joinToString(",", "[", "]"))
                "/api/v6/plan" -> respondJson(fixture("plan"))
                "/api/v6/stoptimes" -> respondJson(fixture("stoptimes"))
                else -> error("unexpected ${request.url}")
            }
        }

    private fun match(type: String, id: String, name: String, lat: Double, lon: Double, mode: String? = null, area: String = "x"): String =
        """{"type":"$type","name":"$name","id":"$id","lat":$lat,"lon":$lon,"score":-20.0,"tokens":[],""" +
            """"areas":[{"name":"$area","adminLevel":8,"matched":false,"default":true}]""" +
            (if (type == "PLACE") ""","category":"place_6"""" else "") +
            """${mode?.let { ""","modes":["$it"]""" } ?: ""}}"""

    private fun mapStation(id: String, name: String, lat: Double, lon: Double, mode: String): String =
        """{"name":"$name","stopId":"$id","lat":$lat,"lon":$lon,"level":0.0,"modes":["$mode"]}"""

    private fun CallToolResult.text(): String = (content.single() as TextContent).text

    private fun CallToolResult.assertSucceeded() = assertNotEquals(true, isError, text())

    private fun CallToolResult.ids(): List<String?> =
        Json.decodeFromJsonElement(SearchResult.serializer(), structuredContent!!).matches.map { it.id }

    private fun CallToolResult.names(): List<String> =
        Json.decodeFromJsonElement(SearchResult.serializer(), structuredContent!!).matches.map { it.name }

    private val reimsVille: String = mapStation("reims-ville", "Reims", 49.2590, 4.0244, "REGIONAL_RAIL")

    @Test
    fun `a station that the geocoder misses is found on the map by its name`() {
        val motis = motis(stops = listOf(match("STOP", "bus", "Reims Ville Bus", 49.25, 4.03, "BUS")), places = listOf(match("PLACE", "street", "Reims Ville", 48.0, 1.0)), map = listOf(reimsVille))
        withMcpClient(motis) { client ->
            assertEquals(listOf("reims-ville", "bus"), client.callTool("search_places", mapOf("text" to "Reims Ville", "types" to listOf("STOP"))).ids())

            client.callTool("departures", mapOf("stop" to "Reims Ville"))
            assertEquals("reims-ville", motis.requests.last { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters["stopId"])

            client.callTool("plan_journey", mapOf("from" to "Reims Ville", "to" to "48.844,2.374"))
            assertEquals("reims-ville", motis.requests.last().url.parameters["fromPlace"])

            // chosen among the suggestions
            client.callTool("departures", mapOf("stop" to "Reims Ville@49.2590,4.0244"))
            assertEquals("reims-ville", motis.requests.last { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters["stopId"])
        }
    }

    @Test
    fun `a city in the language of the user is searched by its local name`() {
        val motis = motis(stops = listOf(match("STOP", "centralna", "Warszawa Centralna", 52.2288, 21.0031, "LONG_DISTANCE")))
        withMcpClient(motis) { client ->
            assertEquals(listOf("centralna"), client.callTool("search_places", mapOf("text" to "Varsovie", "types" to listOf("STOP"))).ids())
            assertTrue(motis.requests.any { it.url.parameters["text"] == "Warszawa" })

            client.callTool("departures", mapOf("stop" to "Varsovie")).assertSucceeded()
        }
    }

    @Test
    fun `a city is proposed beside the metro station of its name near the origin`() {
        val motis =
            motis(
                places = listOf(match("PLACE", "city", "Rennes", 48.11, -1.68, area = "Bretagne")),
                near = listOf(match("STOP", "metro", "Rennes", 48.848, 2.328, "SUBWAY", area = "Paris")),
            )
        withMcpClient(motis) { client ->
            val result = client.callTool("plan_journey", mapOf("from" to "48.844,2.374", "to" to "Rennes"))

            assertEquals(true, result.isError)
            assertTrue(result.text().contains("to=\"Rennes@48.11,-1.68\""), result.text())
            assertTrue(result.text().contains("(48.848,2.328)"), result.text())
        }
    }

    @Test
    fun `the names that only look like the one typed are left out`() {
        val motis = motis(places = listOf(match("PLACE", "latores", "Latores", 43.35, -5.89), match("PLACE", "lahore", "Lahore", 31.55, 74.34)))
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "31.6,74.4", "to" to "Lahore"))
            assertEquals("31.55,74.34", motis.requests.last().url.parameters["toPlace"])
        }
    }

    private fun MockMotis.toPlace(): String? = requests.last { it.url.encodedPath == "/api/v6/plan" }.url.parameters["toPlace"]

    @Test
    fun `an address is in its city, not at the same number in another one`() {
        val motis =
            motis(
                places =
                    listOf(
                        match("ADDRESS", "touquet", "7 Rue de la Paix", 50.52, 1.58, area = "Le Touquet-Paris-Plage"),
                        match("ADDRESS", "paris", "Rue de la Paix", 48.869, 2.331, area = "Paris"),
                    ),
            )
        withMcpClient(motis) { client ->
            assertEquals(listOf("Rue de la Paix", "7 Rue de la Paix"), client.callTool("search_places", mapOf("text" to "7 rue de la Paix, 75002 Paris")).names())
            // the geocoder does not find the street with the postcode
            assertEquals("7 rue de la Paix, Paris", motis.requests.first().url.parameters["text"])

            client.callTool("plan_journey", mapOf("from" to "48.844,2.374", "to" to "7 rue de la Paix, Paris")).assertSucceeded()
            assertEquals("48.869,2.331", motis.toPlace())
        }
    }

    @Test
    fun `an address missing in its city is searched around it`() {
        val motis =
            motis(
                // the search of the city, by type
                stops = listOf(match("PLACE", "city", "Lyon", 45.758, 4.832, area = "Lyon")),
                places = listOf(match("ADDRESS", "givors", "12 Rue Victor Hugo", 45.588, 4.771, area = "Givors")),
                near = listOf(match("ADDRESS", "feyzin", "12 Rue Victor Hugo", 45.675, 4.865, area = "Feyzin"), match("ADDRESS", "lyon", "Rue Victor Hugo", 45.752, 4.828, area = "Lyon")),
            )
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "45.76,4.86", "to" to "12 rue Victor Hugo, Lyon")).assertSucceeded()
            assertEquals("45.752,4.828", motis.toPlace())
        }
    }

    @Test
    fun `an address whose municipality is not known is the one near its city`() {
        fun address(id: String, lat: Double, lon: Double, area: String, level: Int) =
            match("ADDRESS", id, "1600 Pennsylvania Avenue Northwest", lat, lon, area = area).replace("\"adminLevel\":8", "\"adminLevel\":$level")
        val motis =
            motis(
                stops = listOf(match("PLACE", "city", "Washington", 38.895, -77.036, area = "District of Columbia")),
                places = listOf(match("ADDRESS", "roslyn", "Pennsylvania Lane", 47.2, -121.0, area = "Roslyn")),
                near =
                    listOf(
                        address("arlington", 38.88, -77.1, "Arlington", 8),
                        address("atlanta", 33.78, -84.4, "Fulton County", 6),
                        address("house", 38.8975, -77.0365, "Ward 2", 9),
                    ),
            )
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "38.9,-77.0", "to" to "1600 Pennsylvania Avenue NW, Washington")).assertSucceeded()
            assertEquals("38.8975,-77.0365", motis.toPlace())
        }
    }

    @Test
    fun `an address with all its words is kept without another search`() {
        val westminster =
            match("ADDRESS", "ten", "10 Downing Street", 51.5033, -0.1276)
                .replace("""{"name":"x","adminLevel":8,"matched":false,"default":true}""", """{"name":"Greater London","adminLevel":5,"matched":true},{"name":"City of Westminster","adminLevel":8,"matched":true}""")
        val motis = motis(places = listOf(westminster))
        withMcpClient(motis) { client ->
            assertEquals(listOf("10 Downing Street"), client.callTool("search_places", mapOf("text" to "10 Downing Street, London")).names())
            assertEquals(1, motis.requests.size)
        }
    }

    @Test
    fun `the first matches of an address are given when the search around its city fails`() {
        val givors = match("ADDRESS", "givors", "12 Rue Victor Hugo", 45.588, 4.771, area = "Givors")
        val motis =
            MockMotis { request ->
                if (request.url.parameters["type"] == null) respondJson("[$givors]") else respondJson("{}", HttpStatusCode.InternalServerError)
            }
        withMcpClient(motis) { client ->
            assertEquals(listOf("12 Rue Victor Hugo"), client.callTool("search_places", mapOf("text" to "12 rue Victor Hugo, Lyon")).names())
        }
    }

    @Test
    fun `the main station of a city is found when the geocoder only knows a homonym`() {
        val motis =
            motis(
                stops = listOf(match("STOP", "bus", "Valence", 44.10, 0.89, "BUS")),
                places = listOf(match("PLACE", "valencia", "Valence", 39.47, -0.38, area = "Espagne")),
                map = listOf(mapStation("valence-ville", "Valence Ville", 44.928, 4.893, "REGIONAL_RAIL")),
            )
        withMcpClient(motis) { client ->
            assertEquals("valence-ville", client.callTool("search_places", mapOf("text" to "Valence", "types" to listOf("STOP"))).ids().first())

            client.callTool("departures", mapOf("stop" to "Valence")).assertSucceeded()
            assertEquals("valence-ville", motis.requests.last { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters["stopId"])

            // from Lyon, not Valencia
            client.callTool("plan_journey", mapOf("from" to "45.76,4.86", "to" to "Valence")).assertSucceeded()
            assertEquals("valence-ville", motis.requests.last { it.url.encodedPath == "/api/v6/plan" }.url.parameters["toPlace"])
        }
    }

    @Test
    fun `a station comes before the hotel named after it`() {
        val motis =
            motis(
                places =
                    listOf(
                        match("PLACE", "hotel", "Scandic Göteborg Central", 57.7095, 11.9720),
                        match("STOP", "station", "Göteborg Central", 57.7089, 11.9735, "LONG_DISTANCE"),
                    ),
            )
        withMcpClient(motis) { client ->
            client.callTool("plan_journey", mapOf("from" to "55.60,13.00", "to" to "Göteborg Central")).assertSucceeded()
            assertEquals("station", motis.requests.last { it.url.encodedPath == "/api/v6/plan" }.url.parameters["toPlace"])
        }
    }
}
