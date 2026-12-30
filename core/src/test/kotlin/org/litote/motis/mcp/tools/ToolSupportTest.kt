package org.litote.motis.mcp.tools

import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.SearchResult
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.dto.TrainDto
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ResultMeta
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.ktor.http.parametersOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.litote.motis.client.model.Mode
import org.litote.motis.mcp.InMemoryTransport
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.reports.ErrorReports
import org.litote.motis.mcp.reports.ProblemReport
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun stopTime(mode: String, line: String, agency: String) =
    StopTimeDto(time = null, scheduledTime = null, realTime = false, cancelled = false, mode = mode, line = line, headsign = "A", agency = agency, tripId = line)

class ToolSupportTest {
    @Test
    fun `the trains and the board of a result go to the views only, put back as they were`() {
        val result =
            DeparturesResult(
                stop = PlaceDto(name = "Gare", lat = 0.0, lon = 0.0),
                arriveBy = false,
                stopTimes =
                    listOf(
                        stopTime("BUS", "24", "RATP"),
                        stopTime("HIGHSPEED_RAIL", "TGV INOUI 6633", "SNCF").copy(train = TrainDto("TGV INOUI", "6633", "inoui")),
                    ),
                board = "sncf",
            )
        val output = ToolOutput.of("text", DeparturesResult.serializer(), result)
        val structured = output.structured!!.toString()
        assertFalse(structured.contains("\"train\"") || structured.contains("\"board\""), structured)
        val viewData = ToolOutput.viewData(CallToolResult(content = emptyList(), structuredContent = output.structured, meta = output.meta?.let(::ResultMeta)))!!
        assertEquals(result, dtoJson.decodeFromJsonElement(DeparturesResult.serializer(), viewData))
        // nor in the schema of the result given to the model
        val schema = OutputSchema(DeparturesResult.serializer()).schema.toString()
        assertFalse(schema.contains("\"train\"") || schema.contains("\"board\"") || schema.contains("TrainDto"), schema)
    }

    @Test
    fun `the times of a result are given with the offset of the time zone of their place, not in UTC`() {
        val result =
            DeparturesResult(
                stop = PlaceDto(name = "Porchefontaine", lat = 0.0, lon = 0.0, tz = "Europe/Paris"),
                arriveBy = false,
                stopTimes = listOf(stopTime("BUS", "171", "Rive Gauche").copy(time = "2026-12-09T17:35:00Z", scheduledTime = "2026-12-09T17:29:00Z")),
            )
        val structured = ToolOutput.of("text", DeparturesResult.serializer(), result).structured!!.toString()
        assertTrue(structured.contains("\"time\":\"2026-12-09T18:35:00+01:00\""), structured)
        assertTrue(structured.contains("\"scheduledTime\":\"2026-12-09T18:29:00+01:00\""), structured)
        assertFalse(structured.contains(":00Z\""), structured)
        // in summer, the offset of daylight saving time; without a time zone, UTC as it was
        val paris = java.time.ZoneId.of("Europe/Paris")
        assertEquals(JsonPrimitive("2026-07-01T12:00:00+02:00"), ToolOutput.localTimes(JsonPrimitive("2026-07-01T10:00:00Z"), paris))
        assertEquals(JsonPrimitive("2026-07-01T10:00:00Z"), ToolOutput.localTimes(JsonPrimitive("2026-07-01T10:00:00Z"), null))
    }

    @Test
    fun `the logged arguments have rounded coordinates and truncated values`() {
        val arguments =
            buildJsonObject {
                put("from", "Paris")
                put("position", "48.85341, 2.34880")
                put("to", "45.7605,4.8597")
                put("count", 5)
                put("wheelchair", true)
                putJsonArray("modes") {
                    add("RAIL")
                    add("BUS")
                }
                put("pageCursor", "x".repeat(150))
            }

        assertEquals(
            "from=\"Paris\", position=\"48.85,2.35\", to=\"45.76,4.86\", count=5, wheelchair=true, modes=[\"RAIL\",\"BUS\"], " +
                "pageCursor=\"${"x".repeat(100)}\"",
            arguments.forLog(),
        )
        assertEquals("near -33.87,151.21 and 1.5", roundCoordinates("near -33.8688,151.2093 and 1.5"))
    }

    private fun modes(vararg values: String): List<Mode>? =
        Args(buildJsonObject { putJsonArray("modes") { values.forEach { add(it) } } }).modes("modes")

    @Test
    fun `transit modes follow the MOTIS modes, street modes excluded`() {
        assertTrue("METRO" in TRANSIT_MODES && "CABLE_CAR" in TRANSIT_MODES && "TRANSIT" in TRANSIT_MODES)
        assertTrue("WALK" !in TRANSIT_MODES && "AREAL_LIFT" !in TRANSIT_MODES && "UNKNOWN_" !in TRANSIT_MODES)
        assertEquals(listOf(Mode.METRO, Mode.BUS), modes("metro", "BUS"))
        val error = assertFailsWith<MotisToolException> { modes("WALK") }
        assertTrue(error.message!!.startsWith("Invalid argument: unknown mode 'WALK'"), error.message)
    }

    @Test
    fun `unexpected exceptions are generic tool errors, reported with their arguments`() =
        runBlocking {
            val stored = Collections.synchronizedList(mutableListOf<ProblemReport>())
            val initial = ErrorReports.current
            ErrorReports.current = ErrorReports({ report, _ -> stored += report }, "https://api.transitous.org/")
            try {
                brokenToolCall()
            } finally {
                ErrorReports.current = initial
            }
            val report = stored.single()
            assertEquals("server-error", report.source)
            assertEquals("java.lang.IllegalStateException: secret details", report.description)
            assertTrue(report.context!!.startsWith("Tool broken failed unexpectedly\nArguments: stop=\"Lyon\""), report.context)
        }

    private suspend fun brokenToolCall() =
        withTimeout(30.seconds) {
            val server =
                Server(
                    Implementation("tests", "1.0"),
                    ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                ).apply {
                    motisTool(
                        name = "broken",
                        labels = ToolLabels("Broken", "Failing…", "Failed"),
                        description = "Fails.",
                        output = OutputSchema(SearchResult.serializer()),
                    ) { error("secret details") }
                }
            val [clientTransport, serverTransport] = InMemoryTransport.pair()
            server.createSession(serverTransport)
            val client = Client(Implementation("tests", "1.0"))
            client.connect(clientTransport)
            try {
                val result = client.callTool("broken", mapOf("stop" to "Lyon"))

                assertEquals(true, result.isError)
                assertEquals("Internal error of the tool broken", (result.content.single() as TextContent).text)
            } finally {
                client.close()
            }
        }

    @Test
    fun `the arguments of a call made for someone whose trips are not logged are left out of its report`() =
        runBlocking {
            val stored = Collections.synchronizedList(mutableListOf<ProblemReport>())
            val initial = ErrorReports.current
            ErrorReports.current = ErrorReports({ report, _ -> stored += report }, "https://api.transitous.org/")
            try {
                val server =
                    Server(
                        Implementation("tests", "1.0"),
                        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                    ).apply {
                        motisTool(
                            name = "trip_details",
                            labels = ToolLabels("Broken", "Failing…", "Failed"),
                            description = "Fails.",
                            output = OutputSchema(SearchResult.serializer()),
                        ) { error("broken") }
                    }
                val images = SharedImages(server, null, null, null)
                withContext(UnloggedArguments()) { images.attachment("trip", parametersOf("train" to listOf("8414"), "stop" to listOf("Bordeaux"))) }
            } finally {
                ErrorReports.current = initial
            }
            val context = stored.single().context!!
            assertTrue(context.startsWith("Tool trip_details failed unexpectedly"), context)
            assertFalse("8414" in context || "Bordeaux" in context, context)
        }
}
