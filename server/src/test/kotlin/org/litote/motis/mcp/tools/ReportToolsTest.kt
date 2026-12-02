package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.APP_VERSION
import org.litote.motis.mcp.InMemoryTransport
import org.litote.motis.mcp.reports.ProblemReport
import org.litote.motis.mcp.reports.ProblemReports
import org.litote.motis.mcp.reports.ReportSink
import org.litote.motis.mcp.reports.S3ReportSink
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ReportToolsTest {
    private val stored: MutableList<ProblemReport> = Collections.synchronizedList(mutableListOf())
    private val sink = ReportSink { stored += it }

    private class TestClock(var now: Instant) : Clock {
        override fun now(): Instant = now
    }

    private val clock = TestClock(Instant.parse("2026-12-02T10:15:00Z"))

    private fun withClient(reports: ProblemReports = ProblemReports(sink, clock = clock), block: suspend (Client) -> Unit) =
        runBlocking {
            withTimeout(30.seconds) {
                val server =
                    Server(
                        Implementation("tests", "1.0"),
                        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                    ).apply { addReportTools(reports, "https://api.transitous.org/") }
                val (clientTransport, serverTransport) = InMemoryTransport.pair()
                server.createSession(serverTransport)
                val client = Client(Implementation("tests", "1.0"))
                client.connect(clientTransport)
                try {
                    block(client)
                } finally {
                    client.close()
                }
            }
        }

    private fun CallToolResult.text(): String = (content.single() as TextContent).text.orEmpty()

    @Test
    fun `the tool is reserved to the views`() =
        withClient { client ->
            val tool = client.listTools().tools.single()
            assertEquals("report_problem", tool.name)
            val meta = tool.meta!!
            assertEquals(listOf("app"), meta["ui"]!!.jsonObject["visibility"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("private", meta["openai/visibility"]!!.jsonPrimitive.content)
            assertEquals(false, tool.annotations?.readOnlyHint)
        }

    @Test
    fun `a report is stored with the version, the MOTIS server and its time of reception`() =
        withClient { client ->
            val result =
                client.callTool(
                    "report_problem",
                    mapOf(
                        "description" to "  The 8:12 train is missing  ",
                        "source" to "departures",
                        "context" to "departures {\"stop\":\"Lyon Part-Dieu\"}",
                        "contact" to "someone@example.org",
                        "language" to "fr",
                        "host" to "Claude 1.0",
                    ),
                )
            assertTrue(result.isError != true, result.text())
            val report = stored.single()
            assertEquals("The 8:12 train is missing", report.description)
            assertEquals("departures", report.source)
            assertEquals("someone@example.org", report.contact)
            assertEquals(APP_VERSION, report.version)
            assertEquals("https://api.transitous.org/", report.motis)
            assertEquals("2026-12-02T10:15:00Z", report.receivedAt)
            assertEquals(report.id, result.structuredContent!!["id"]!!.jsonPrimitive.content)
            assertEquals("reports/2026/12/02/${report.id}.json", S3ReportSink.key(report))
        }

    @Test
    fun `invalid reports are refused without being stored`() =
        withClient { client ->
            listOf(
                mapOf("source" to "web"),
                mapOf("description" to " ", "source" to "web"),
                mapOf("description" to "x".repeat(MAX_DESCRIPTION_LENGTH + 1), "source" to "web"),
                mapOf("description" to "bug", "source" to "web", "context" to "x".repeat(MAX_CONTEXT_LENGTH + 1)),
                mapOf("description" to "bug", "source" to "../etc"),
                mapOf("description" to "bug", "source" to "web", "contact" to "not an address"),
            ).forEach { args ->
                val result = client.callTool("report_problem", args)
                assertEquals(true, result.isError, "$args")
                assertTrue(result.text().startsWith("Invalid argument"), result.text())
            }
            assertEquals(emptyList(), stored.toList())
        }

    @Test
    fun `the reports are bounded each hour`() =
        withClient(ProblemReports(sink, maxPerHour = 2, clock = clock)) { client ->
            val args = mapOf("description" to "bug", "source" to "web")
            repeat(2) { assertTrue(client.callTool("report_problem", args).isError != true) }
            assertEquals(true, client.callTool("report_problem", args).isError)
            clock.now += 60.minutes
            assertTrue(client.callTool("report_problem", args).isError != true)
            assertEquals(3, stored.size)
        }

    @Test
    fun `a storage failure is a tool error without its details`() =
        withClient(ProblemReports({ error("S3 down") }, clock = clock)) { client ->
            val result = client.callTool("report_problem", mapOf("description" to "bug", "source" to "web"))
            assertEquals(true, result.isError)
            assertNull(Regex("S3").find(result.text()))
        }
}
