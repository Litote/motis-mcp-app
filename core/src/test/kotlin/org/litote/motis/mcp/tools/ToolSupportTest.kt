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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.litote.motis.client.model.Mode
import org.litote.motis.mcp.InMemoryTransport
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.reports.ErrorReports
import org.litote.motis.mcp.reports.ProblemReport
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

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

    private fun checkDate(vararg arguments: Pair<String, String>, declared: Set<String> = setOf("from", "to", "time", "until", "language")) =
        checkNoUnknownDate("plan_journey", JsonObject(arguments.toMap().mapValues { JsonPrimitive(it.value) }), declared)

    @Test
    fun `a date in an argument that does not exist is refused, not ignored for now`() {
        val error = assertFailsWith<MotisToolException> { checkDate("from" to "paris", "departureTime" to "2026-12-29T18:00") }
        assertEquals(
            "Invalid argument: 'departureTime' is not an argument of plan_journey: give the date and the hour in 'time', ISO-8601, e.g. 2026-12-29T08:00",
            error.message,
        )
        // the date known, no date, or a tool without time: the unknown arguments stay ignored
        checkDate("day" to "2026-12-29")
        checkDate("departureTime" to "2026-12-29", "time" to "2026-12-29T08:00")
        checkDate("from" to "2026-12-29", "limit" to "5")
        checkDate("departureTime" to "2026-12-29", declared = setOf("text"))
    }

    @Test
    fun `a date without hour is from 8 o'clock, from now when it is today at the place`() =
        runBlocking {
            // the 29th already in Tokyo, still the 28th in Paris
            val now = Instant.parse("2026-12-28T20:00:00Z")
            suspend fun time(zone: String, vararg arguments: Pair<String, String>): Pair<String?, String?> {
                val args = Args(JsonObject(arguments.toMap().mapValues { JsonPrimitive(it.value) }))
                return args.time(now) { zone }?.toString() to args.resolvedTime
            }
            for (name in listOf("day", "date", "time")) {
                assertEquals("2026-12-29T07:00:00Z" to "2026-12-29T08:00", time("Europe/Paris", name to "2026-12-29"))
                assertEquals(null to "", time("Asia/Tokyo", name to "2026-12-29"))
            }
            assertEquals("2026-12-29T17:00:00Z" to "2026-12-29T18:00", time("Europe/Paris", "day" to "2026-12-29T18:00"))
            assertEquals("2026-12-30T17:00:00Z" to null, time("Europe/Paris", "day" to "2026-12-29", "time" to "2026-12-30T18:00"))
            assertEquals(null to null, time("Europe/Paris", "from" to "paris"))
            assertFailsWith<MotisToolException> { time("Europe/Paris", "day" to "tomorrow") }
            Unit
        }

    @Test
    fun `an unknown date is a tool error, the tool not called`() =
        runBlocking {
            withTimeout(30.seconds) {
                val server =
                    Server(
                        Implementation("tests", "1.0"),
                        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                    ).apply {
                        motisTool(
                            name = "dated",
                            labels = ToolLabels("Dated", "Running…", "Done"),
                            description = "Has a time.",
                            output = OutputSchema(SearchResult.serializer()),
                            schema = { string("time", "Date-time.") },
                        ) { error("called") }
                    }
                val (clientTransport, serverTransport) = InMemoryTransport.pair()
                server.createSession(serverTransport)
                val client = Client(Implementation("tests", "1.0"))
                client.connect(clientTransport)
                try {
                    val result = client.callTool("dated", mapOf("departureTime" to "2026-12-29"))

                    assertEquals(true, result.isError)
                    assertTrue((result.content.single() as TextContent).text.startsWith("Invalid argument: 'departureTime' is not an argument of dated"))
                } finally {
                    client.close()
                }
            }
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
            val (clientTransport, serverTransport) = InMemoryTransport.pair()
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
}
