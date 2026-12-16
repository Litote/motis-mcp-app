package org.litote.motis.mcp.tools

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.litote.motis.mcp.APP_VERSION
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.apps.ToolVisibility
import org.litote.motis.mcp.reports.ErrorReports
import org.litote.motis.mcp.reports.MAX_ERROR_DESCRIPTION_LENGTH
import org.litote.motis.mcp.reports.MAX_STACK_LENGTH
import org.litote.motis.mcp.reports.ProblemReport
import org.litote.motis.mcp.reports.ProblemReports
import org.litote.motis.mcp.reports.Screenshot
import org.litote.motis.mcp.reports.TooManyReportsException
import java.util.Base64
import java.util.UUID

private val logger: KLogger = KotlinLogging.logger {}

/** Name of the tool of the problem reports, reserved to the views and the web chat. */
const val REPORT_PROBLEM_TOOL: String = "report_problem"

/** Name of the tool of the errors of the scripts of the views and of the web chat, sent without the user. */
const val REPORT_ERROR_TOOL: String = "report_error"

internal const val MAX_DESCRIPTION_LENGTH: Int = 4000
internal const val MAX_CONTEXT_LENGTH: Int = 8000
private const val MAX_CONTACT_LENGTH: Int = 200
private const val MAX_SHORT_LENGTH: Int = 100
private const val MAX_ERROR_CONTEXT_LENGTH: Int = 4000

/** Sources of a report: a view (its name in lowercase, e.g. `journey-planner`), or the web chat. */
private val SOURCE: Regex = Regex("[a-z][a-z0-9_-]{0,39}")

/** An e-mail address, loosely: a mistyped one is the user's business, the length is bounded. */
private val CONTACT: Regex = Regex("""[^\s@]+@[^\s@]+\.[^\s@]+""")

@Serializable
data class ReportResult(val id: String)

/** Whether an error report was kept: not when already reported this hour, or without storage. */
@Serializable
data class ErrorReportResult(val kept: Boolean)

/**
 * The tool `report_problem`: a problem met by a user, sent from a view or the web chat with what it showed, kept by
 * [reports]. Reserved to the views (visibility `app`): the hosts do not offer it to the model.
 */
fun Server.addReportTools(reports: ProblemReports, motisBaseUrl: String) {
    val labels = ToolLabels("Report a problem", "📝 Sending the report…", "📝 Report sent")
    val schema =
        SchemaBuilder().apply {
            string("description", "What went wrong, in the words of the user (at most $MAX_DESCRIPTION_LENGTH characters)", required = true)
            string("source", "Where the report comes from: the view (e.g. departures, journey-planner) or web", required = true)
            string("context", "What the view or the chat showed, checked by the user (at most $MAX_CONTEXT_LENGTH characters)")
            string("contact", "E-mail address of the user, to answer the report (optional)")
            string("language", "Language of the interface")
            string("host", "Host showing the view (e.g. its name and version)")
            string("screenshot", "Image of the problem, checked by the user: a JPEG, PNG or WebP data URL or base64 (at most ${Screenshot.MAX_BYTES / 1000} kB)")
        }
    addTool(
        Tool(
            name = REPORT_PROBLEM_TOOL,
            title = labels.title,
            description =
                "Use this only from the views of this server, when the user reports a problem with what they show. " +
                    "Never call it from the model.",
            inputSchema = schema.build(),
            outputSchema = OutputSchema(ReportResult.serializer()).schema,
            annotations =
                ToolAnnotations(title = labels.title, readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
            meta = JsonObject(appOnlyMeta() + labels.statusMeta()),
        ),
    ) { request ->
        val args = Args(request.arguments ?: JsonObject(emptyMap()))
        try {
            val screenshot = args.screenshot()
            val report = reports.submit(screenshot) { receivedAt -> args.toReport(receivedAt.toString(), motisBaseUrl) }
            CallToolResult(
                content = listOf(TextContent("Report ${report.id} received, thank you.")),
                structuredContent = dtoJson.encodeToJsonElement(ReportResult.serializer(), ReportResult(report.id)).jsonObject,
            )
        } catch (e: MotisToolException) {
            CallToolResult(content = listOf(TextContent(e.message ?: "error")), isError = true)
        } catch (e: TooManyReportsException) {
            CallToolResult(content = listOf(TextContent("Too many reports received: retry in an hour.")), isError = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "Report not stored" }
            CallToolResult(content = listOf(TextContent("The report could not be stored: retry later.")), isError = true)
        }
    }
}

/**
 * The tool `report_error`: an unexpected error of the scripts of a view or of the web chat (an exception not caught),
 * sent by them without the user, kept by [errors] (once an hour each). Reserved to the views (visibility `app`).
 */
fun Server.addErrorReportTool(errors: () -> ErrorReports = { ErrorReports.current }) {
    val labels = ToolLabels("Report an error", "📝 Sending the error…", "📝 Error sent")
    val schema =
        SchemaBuilder().apply {
            string("source", "Where the error comes from: the view (e.g. departures, journey-planner) or web", required = true)
            string("message", "The error: its type and message (at most $MAX_ERROR_DESCRIPTION_LENGTH characters)", required = true)
            string("stack", "Its stack trace (at most $MAX_STACK_LENGTH characters)")
            string("context", "What the view or the chat showed, without what the user wrote (at most $MAX_ERROR_CONTEXT_LENGTH characters)")
            string("language", "Language of the interface")
            string("host", "Host showing the view (e.g. its name and version)")
        }
    addTool(
        Tool(
            name = REPORT_ERROR_TOOL,
            title = labels.title,
            description =
                "Use this only from the views of this server, on an unexpected error of their scripts. " +
                    "Never call it from the model.",
            inputSchema = schema.build(),
            outputSchema = OutputSchema(ErrorReportResult.serializer()).schema,
            annotations =
                ToolAnnotations(title = labels.title, readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
            meta = JsonObject(appOnlyMeta() + labels.statusMeta()),
        ),
    ) { request ->
        val args = Args(request.arguments ?: JsonObject(emptyMap()))
        try {
            val report =
                errors().report(
                    source = args.requireSource(),
                    description = args.bounded("message", MAX_ERROR_DESCRIPTION_LENGTH) ?: args.invalid("'message' is required"),
                    stack = args.bounded("stack", MAX_STACK_LENGTH),
                    context = args.bounded("context", MAX_ERROR_CONTEXT_LENGTH),
                    language = args.bounded("language", MAX_SHORT_LENGTH),
                    host = args.bounded("host", MAX_SHORT_LENGTH),
                )
            // kept or not (disabled, already reported this hour): the views do not show it
            CallToolResult(
                content = listOf(TextContent(report?.let { "Error ${it.id} received." } ?: "Error received.")),
                structuredContent = dtoJson.encodeToJsonElement(ErrorReportResult.serializer(), ErrorReportResult(kept = report != null)).jsonObject,
            )
        } catch (e: MotisToolException) {
            CallToolResult(content = listOf(TextContent(e.message ?: "error")), isError = true)
        }
    }
}

/** The source of a report: a view name or web, in lowercase. */
private fun Args.requireSource(): String =
    requireString("source").lowercase().also { if (!SOURCE.matches(it)) invalid("'source' must be a view name or web") }

/** `_meta` of a tool reserved to the views: MCP Apps visibility, and its ChatGPT equivalent. */
private fun appOnlyMeta(): JsonObject =
    buildJsonObject {
        putJsonObject("ui") { putJsonArray("visibility") { add(ToolVisibility.APP.value) } }
        put("openai/visibility", "private")
        put("openai/widgetAccessible", true)
    }

private fun Args.toReport(receivedAt: String, motisBaseUrl: String): ProblemReport {
    val source = requireSource()
    val contact = bounded("contact", MAX_CONTACT_LENGTH)
    if (contact != null && !CONTACT.matches(contact)) invalid("'contact' must be an e-mail address")
    return ProblemReport(
        id = UUID.randomUUID().toString(),
        receivedAt = receivedAt,
        version = APP_VERSION,
        motis = motisBaseUrl,
        source = source,
        description = bounded("description", MAX_DESCRIPTION_LENGTH) ?: invalid("'description' is required"),
        context = bounded("context", MAX_CONTEXT_LENGTH),
        contact = contact,
        language = bounded("language", MAX_SHORT_LENGTH),
        host = bounded("host", MAX_SHORT_LENGTH),
    )
}

/** The image of the report, from a data URL or plain base64: refused when too large or not an image. */
private fun Args.screenshot(): Screenshot? {
    val value = string("screenshot") ?: return null
    val base64 = value.substringAfter("base64,")
    val tooLarge = "'screenshot' must be at most ${Screenshot.MAX_BYTES / 1000} kB"
    // before decoding: a bound of the memory
    if (base64.length > (Screenshot.MAX_BYTES + 2) / 3 * 4 + 1000) invalid(tooLarge)
    val bytes = runCatching { Base64.getDecoder().decode(base64.filterNot { it.isWhitespace() }) }.getOrNull()
        ?: invalid("'screenshot' must be base64")
    if (bytes.size > Screenshot.MAX_BYTES) invalid(tooLarge)
    return Screenshot.of(bytes) ?: invalid("'screenshot' must be a JPEG, PNG or WebP image")
}

/** The text [name], at most [max] characters: refused beyond, the views bound their fields. */
private fun Args.bounded(name: String, max: Int): String? =
    string(name)?.also { if (it.length > max) invalid("'$name' must be at most $max characters") }
