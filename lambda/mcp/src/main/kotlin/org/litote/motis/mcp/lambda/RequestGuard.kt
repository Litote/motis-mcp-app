package org.litote.motis.mcp.lambda

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.litote.motis.mcp.tools.REPORT_ERROR_TOOL
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import org.litote.motis.mcp.render.IMAGES_PATH
import org.litote.motis.mcp.tools.REPORT_PROBLEM_TOOL
import kotlin.io.encoding.Base64

private val logger: KLogger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.RequestGuard") }

/** Secret sent by CloudFront to the function URL in [ORIGIN_SECRET_HEADER]: when set, the other requests are rejected. */
internal const val ORIGIN_SECRET_ENV: String = "MOTIS_ORIGIN_SECRET"

/** Tool calls a minute of a client (IPv4 address, IPv6 /64) on one Lambda instance; 0 or not set: no limit. */
internal const val RATE_LIMIT_ENV: String = "MOTIS_RATE_LIMIT_PER_MINUTE"

/** Custom origin header of the CloudFront distribution (infra/web.tf). */
internal const val ORIGIN_SECRET_HEADER: String = "x-origin-verify"

/** Address of the viewer added by CloudFront (`<ip>:<port>`), forwarded by the origin request policy. */
internal const val VIEWER_ADDRESS_HEADER: String = "cloudfront-viewer-address"

/** Markers of the log lines counted by the CloudWatch metric filters of the alarms (infra/alerts.tf). */
internal const val ORIGIN_REJECTED_MARKER: String = "ORIGIN_REJECTED"
internal const val RATE_LIMITED_MARKER: String = "RATE_LIMITED"

private const val WINDOW_MILLIS: Long = 60_000L

/** Problem reports an hour of a client on one Lambda instance: a bound of the reports one user can send. */
internal const val REPORTS_PER_HOUR: Int = 5

/**
 * Error reports an hour of a client on one Lambda instance, sent by the views without the user: apart from the problem
 * reports, so that the errors do not use those of the user.
 */
internal const val ERROR_REPORTS_PER_HOUR: Int = 10

private const val REPORT_WINDOW_MILLIS: Long = 3_600_000L

/** Clients tracked in a window: beyond, new clients are not limited (bounded memory). */
private const val MAX_CLIENTS: Int = 10_000

private const val CONTENT_TYPE_HEADER: String = "content-type"

/**
 * Checks a request before the MCP server, at the lowest cost (no MOTIS call):
 * - with an [originSecret], the requests that do not come through CloudFront (the function URL called directly) are
 *   rejected (403);
 * - with a [toolCallsPerMinute] limit, the tool calls of a client above it are answered by a tool error, so that the
 *   assistant can tell the user to retry. The images (`/img`, a tool call each) count as tool calls, answered by a 429
 *   above the limit. The other requests (initialize, tools/list…) are not limited.
 * - the problem reports (`report_problem`) of a client above [reportsPerHour], and its error reports (`report_error`)
 *   above [errorReportsPerHour], are answered by a tool error.
 *
 * The counters are in memory, per Lambda instance: as the requests of a client are spread over the instances, the
 * effective limit is between 1 and [the reserved concurrency] times [toolCallsPerMinute], and a cold start resets them.
 * A rejection is logged once per minute (origin) or once per client and per minute (rate limit), with a marker counted
 * by an alarm: no IP address is logged, only a pseudonym of the client (a hash, salted with the secret).
 */
internal class RequestGuard(
    originSecret: String?,
    private val toolCallsPerMinute: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { message -> logger.warn { message } },
    reportsPerHour: Int = REPORTS_PER_HOUR,
    errorReportsPerHour: Int = ERROR_REPORTS_PER_HOUR,
) {
    /** The reports an hour of a client, by tool. */
    private val reportLimits: Map<String, Int> = mapOf(REPORT_PROBLEM_TOOL to reportsPerHour, REPORT_ERROR_TOOL to errorReportsPerHour)

    private val secret: ByteArray? = originSecret?.takeIf { it.isNotEmpty() }?.encodeToByteArray()

    // pseudonyms stable across the instances when the secret is set
    private val salt: ByteArray = secret ?: ByteArray(32).also { SecureRandom().nextBytes(it) }

    private var window: Long = -1L
    private val toolCalls: HashMap<String, Int> = HashMap()

    private var reportWindow: Long = -1L

    /** The reports of the hour, by tool and client. */
    private val reports: HashMap<String, Int> = HashMap()

    private var originRejected: Int = 0
    private var originLoggedAt: Long? = null

    private var viewerAddressMissingLogged: Boolean = false

    init {
        require(toolCallsPerMinute >= 0) { "$RATE_LIMIT_ENV must be positive or 0: $toolCallsPerMinute" }
    }

    /** The response to the rejected [event], or null when it can be handled. */
    @Synchronized
    fun check(event: FunctionUrlEvent): FunctionUrlResponse? =
        when {
            !fromOrigin(event) -> rejectOrigin()
            else -> limitReports(event) ?: if (toolCallsPerMinute > 0) limitToolCalls(event) else null
        }

    private fun fromOrigin(event: FunctionUrlEvent): Boolean =
        secret == null ||
            event.header(ORIGIN_SECRET_HEADER)?.let { MessageDigest.isEqual(it.encodeToByteArray(), secret) } == true

    private fun rejectOrigin(): FunctionUrlResponse {
        originRejected++
        val now = clock()
        if (originLoggedAt.let { it == null || now - it >= WINDOW_MILLIS }) {
            log("$ORIGIN_REJECTED_MARKER: $originRejected request(s) without the origin header of CloudFront (function URL called directly)")
            originRejected = 0
            originLoggedAt = now
        }
        return FunctionUrlResponse(statusCode = 403, headers = mapOf(CONTENT_TYPE_HEADER to "text/plain"), body = "Forbidden")
    }

    private fun limitToolCalls(event: FunctionUrlEvent): FunctionUrlResponse? {
        val image = event.rawPath.startsWith("$IMAGES_PATH/")
        val request = if (image) null else toolCall(event) ?: return null
        val client = clientKey(event) ?: return null
        val now = clock()
        val current = now / WINDOW_MILLIS
        if (current != window) {
            window = current
            toolCalls.clear()
        }
        if (client !in toolCalls && toolCalls.size >= MAX_CLIENTS) return null
        val count = toolCalls.merge(client, 1, Int::plus)!!
        if (count <= toolCallsPerMinute) return null
        if (count == toolCallsPerMinute + 1) {
            log("$RATE_LIMITED_MARKER: client ${pseudonym(client)} above $toolCallsPerMinute tool calls a minute")
        }
        val retryAfter = ((current + 1) * WINDOW_MILLIS - now + 999) / 1000
        return if (request == null) {
            FunctionUrlResponse(
                statusCode = 429,
                headers = mapOf(CONTENT_TYPE_HEADER to "text/plain", "retry-after" to retryAfter.toString()),
                body = "Too many requests: retry in $retryAfter seconds",
            )
        } else {
            rateLimited(request["id"] ?: JsonNull, retryAfter)
        }
    }

    private fun limitReports(event: FunctionUrlEvent): FunctionUrlResponse? {
        val request = toolCall(event) ?: return null
        val tool = request.toolName() ?: return null
        val limit = reportLimits[tool] ?: return null
        val client = clientKey(event)?.let { "$tool $it" } ?: return null
        val current = clock() / REPORT_WINDOW_MILLIS
        if (current != reportWindow) {
            reportWindow = current
            reports.clear()
        }
        if (client !in reports && reports.size >= MAX_CLIENTS) return null
        if (reports.merge(client, 1, Int::plus)!! <= limit) return null
        return toolError(request["id"] ?: JsonNull, "Too many reports sent: retry in an hour", retryAfter = null)
    }

    private fun JsonObject.toolName(): String? = ((this["params"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content

    /** The JSON-RPC request of a tool call, or null (another method, or a body the MCP server will reject). */
    private fun toolCall(event: FunctionUrlEvent): JsonObject? {
        val body = event.body ?: return null
        return runCatching {
            val text = if (event.base64Encoded) Base64.decode(body).decodeToString() else body
            lambdaJson.parseToJsonElement(text) as? JsonObject
        }.getOrNull()?.takeIf { (it["method"] as? JsonPrimitive)?.content == "tools/call" }
    }

    /** The client: its IPv4 address, or the /64 network of its IPv6 address (one per subscriber). */
    private fun clientKey(event: FunctionUrlEvent): String? {
        val viewer = event.header(VIEWER_ADDRESS_HEADER)?.substringBeforeLast(':')
        if (viewer == null && secret != null && !viewerAddressMissingLogged) {
            viewerAddressMissingLogged = true
            log("No $VIEWER_ADDRESS_HEADER header: the rate limit applies to the source IP (CloudFront), check the origin request policy")
        }
        val ip = (viewer ?: event.requestContext.http.sourceIp)?.removeSurrounding("[", "]") ?: return null
        val bytes = runCatching { InetAddress.ofLiteral(ip).address }.getOrNull() ?: return ip
        return if (bytes.size == 16) "${bytes.copyOf(8).toHexString()}/64" else ip
    }

    private fun pseudonym(client: String): String =
        MessageDigest.getInstance("SHA-256").run {
            update(salt)
            digest(client.encodeToByteArray())
        }.copyOf(6).toHexString()

    private fun rateLimited(id: JsonElement, retryAfter: Long): FunctionUrlResponse =
        toolError(id, "Rate limit of the server reached ($toolCallsPerMinute tool calls a minute): retry in $retryAfter seconds", retryAfter)

    private fun toolError(id: JsonElement, message: String, retryAfter: Long?): FunctionUrlResponse {
        val body =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("result") {
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", message)
                        }
                    }
                    put("isError", true)
                    // for the views to show it in their language (see ui/.../app.ts failureReason)
                    retryAfter?.let { seconds -> putJsonObject("_meta") { putJsonObject("rateLimited") { put("retryAfterSeconds", seconds) } } }
                }
            }
        return FunctionUrlResponse(
            statusCode = 200,
            headers = mapOf(CONTENT_TYPE_HEADER to "application/json") + listOfNotNull(retryAfter?.let { "retry-after" to it.toString() }),
            body = body.toString(),
        )
    }

    companion object {
        /** Guard configured from the environment (see [ORIGIN_SECRET_ENV] and [RATE_LIMIT_ENV]). */
        fun fromEnv(env: Map<String, String>): RequestGuard {
            val limit =
                env[RATE_LIMIT_ENV]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    requireNotNull(it.toIntOrNull()) { "$RATE_LIMIT_ENV must be an integer: \"$it\"" }
                } ?: 0
            return RequestGuard(env[ORIGIN_SECRET_ENV], limit)
        }
    }
}
