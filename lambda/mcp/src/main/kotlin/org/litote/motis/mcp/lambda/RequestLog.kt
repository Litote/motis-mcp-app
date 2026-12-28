package org.litote.motis.mcp.lambda

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

/** Longest client name or protocol version in a line: they are given by the client. */
private const val CLIENT_FIELD_LENGTH: Int = 40

/** Keys of the `_meta` of the requests of the stateless protocol (2026-07-28). */
private const val PROTOCOL_VERSION_META: String = "io.modelcontextprotocol/protocolVersion"
private const val CLIENT_INFO_META: String = "io.modelcontextprotocol/clientInfo"

/**
 * Line of a request for the logger `org.litote.motis.mcp.requests`, without its arguments nor any identifier of the
 * user: e.g. `POST /mcp/claude initialize 200 in 12 ms client=claude-ai protocol=2025-11-25`. The JSON-RPC method(s)
 * of the body (`-` without one, e.g. a GET), and the name of the client software and its protocol version when the
 * request gives them: an `initialize`, or any request of the stateless protocol (2026-07-28, which has no `initialize`).
 * To see which clients connect, and what they ask besides the tool calls.
 */
internal fun requestLine(event: FunctionUrlEvent, statusCode: Int, durationMs: Long): String {
    val messages = rpcMessages(event)
    val methods = messages.mapNotNull { it.string("method") }.ifEmpty { listOf("-") }.joinToString(",")
    val client = messages.firstNotNullOfOrNull { clientFields(it) }.orEmpty()
    return "${event.requestContext.http.method} ${event.rawPath} $methods $statusCode in $durationMs ms$client"
}

/** The client software and protocol version given by [message]: in its `params` (`initialize`) or their `_meta`, if any. */
private fun clientFields(message: JsonObject): String? {
    val params = message["params"] as? JsonObject ?: return null
    val meta = params["_meta"] as? JsonObject
    val [info, protocol] =
        when {
            message.string("method") == "initialize" -> params["clientInfo"] to params.string("protocolVersion")
            meta?.get(PROTOCOL_VERSION_META) != null -> meta[CLIENT_INFO_META] to meta.string(PROTOCOL_VERSION_META)
            else -> return null
        }
    return " client=${(info as? JsonObject)?.string("name").forLine()} protocol=${protocol.forLine()}"
}

/** The JSON-RPC messages of the body: one, a batch, or none (no body, or not JSON). */
private fun rpcMessages(event: FunctionUrlEvent): List<JsonObject> {
    val body = event.body ?: return emptyList()
    val json =
        runCatching {
            lambdaJson.parseToJsonElement(if (event.base64Encoded) Base64.decode(body).decodeToString() else body)
        }.getOrNull()
    return when (json) {
        is JsonObject -> listOf(json)
        is JsonArray -> json.filterIsInstance<JsonObject>()
        else -> emptyList()
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** One word, at most [CLIENT_FIELD_LENGTH] characters, `-` when missing: the line stays parsable. */
private fun String?.forLine(): String =
    this?.replace(Regex("""\s+"""), "_")?.take(CLIENT_FIELD_LENGTH)?.ifEmpty { null } ?: "-"
