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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.InMemoryTransport
import org.litote.motis.mcp.reports.ErrorReports
import org.litote.motis.mcp.reports.ProblemReport
import org.litote.motis.mcp.reports.ReportSink
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ErrorReportToolTest {
    private val stored: MutableList<ProblemReport> = Collections.synchronizedList(mutableListOf())
    private val sink: ReportSink = ReportSink { report, _ -> stored += report }
    private val initial: ErrorReports = ErrorReports.current

    @AfterTest
    fun restore() {
        ErrorReports.current = initial
    }

    private fun withClient(errors: ErrorReports = ErrorReports(sink, "https://api.transitous.org/"), block: suspend (Client) -> Unit) =
        runBlocking {
            withTimeout(30.seconds) {
                val server =
                    Server(
                        Implementation("tests", "1.0"),
                        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                    ).apply { addErrorReportTool { errors } }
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

    private fun CallToolResult.kept(): Boolean = structuredContent!!.jsonObject.getValue("kept").jsonPrimitive.boolean

    @Test
    fun `the tool is reserved to the views`() =
        withClient { client ->
            val tool = client.listTools().tools.single()
            assertEquals("report_error", tool.name)
            assertEquals(listOf("app"), tool.meta!!["ui"]!!.jsonObject["visibility"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("private", tool.meta!!["openai/visibility"]!!.jsonPrimitive.content)
        }

    @Test
    fun `an error of a view is kept once, with its source, its stack and its context`() =
        withClient { client ->
            val arguments =
                mapOf(
                    "source" to "Departures",
                    "message" to "TypeError: board is undefined",
                    "stack" to "TypeError: board is undefined\n    at render (app.html:1:200)",
                    "context" to "view: departures\ntool: departures",
                    "language" to "fr",
                    "host" to "Claude 1.0",
                )
            val result = client.callTool(REPORT_ERROR_TOOL, arguments)
            assertEquals(false, result.isError ?: false)
            assertTrue(result.kept())
            val report = stored.single()
            assertEquals("departures-error", report.source)
            assertEquals("TypeError: board is undefined", report.description)
            assertEquals("view: departures\ntool: departures\n\nTypeError: board is undefined\n    at render (app.html:1:200)", report.context)
            assertEquals("fr", report.language)
            assertEquals("Claude 1.0", report.host)

            // the same error again: received, not kept
            val again = client.callTool(REPORT_ERROR_TOOL, arguments)
            assertEquals(false, again.isError ?: false)
            assertEquals(false, again.kept())
            assertEquals(1, stored.size)
        }

    @Test
    fun `invalid errors are refused without being kept`() =
        withClient { client ->
            listOf(
                mapOf("source" to "web"),
                mapOf("source" to "not a source!", "message" to "Error"),
                mapOf("source" to "web", "message" to "x".repeat(501)),
                mapOf("source" to "web", "message" to "Error", "stack" to "x".repeat(8001)),
            ).forEach { arguments ->
                val result = client.callTool(REPORT_ERROR_TOOL, arguments)
                assertEquals(true, result.isError, arguments.toString())
                assertTrue(result.text().startsWith("Invalid argument"), result.text())
            }
            assertTrue(stored.isEmpty())
        }

    @Test
    fun `without storage, the errors are received and not kept`() =
        withClient(ErrorReports(null, "https://api.transitous.org/")) { client ->
            val result = client.callTool(REPORT_ERROR_TOOL, mapOf("source" to "web", "message" to "Error"))
            assertEquals(false, result.isError ?: false)
            assertEquals(false, result.kept())
        }
}
