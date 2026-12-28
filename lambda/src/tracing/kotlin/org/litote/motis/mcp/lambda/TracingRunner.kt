package org.litote.motis.mcp.lambda

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.ZoneOffset

// place of the traced calls: stops, routes and rentals around it
private const val PLACE: String = "Lyon Part-Dieu"

/**
 * Replays MCP requests through the Lambda handler, calling every tool against the MOTIS server, so that the
 * native-image agent records the reflection and resources metadata used at runtime (`./gradlew :lambda:tracing -Pagent`).
 */
fun main() {
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    val lambda = createMcpLambda()
    var id = 0

    // the id of a JSON-RPC request is a number or a string (ChatGPT: "openai-mcp-discover"), two types of the SDK
    fun request(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        path: String = "/mcp",
        protocol: String = "2025-11-25",
        stringId: Boolean = false,
    ): JsonObject {
        val rpc =
            buildJsonObject {
                put("jsonrpc", "2.0")
                id++
                if (stringId) put("id", "trace-$id") else put("id", id)
                put("method", method)
                put("params", params)
            }
        val event =
            FunctionUrlEvent(
                requestContext = FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http("POST", path)),
                headers =
                    mapOf(
                        "host" to "example.lambda-url.eu-west-3.on.aws",
                        "content-type" to "application/json",
                        "accept" to "application/json, text/event-stream",
                        "mcp-protocol-version" to protocol,
                        "mcp-method" to method,
                        "mcp-name" to ((params["uri"] ?: params["name"]) as? JsonPrimitive)?.content.orEmpty(),
                    ).filterValues { it.isNotEmpty() },
                body = rpc.toString(),
            )
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(lambdaJson.encodeToString(event)))
        val body = response.body?.let { lambdaJson.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
        val error = (body["result"] as? JsonObject)?.get("isError") ?: body["error"]
        println("$method ${params["name"] ?: ""} -> ${response.statusCode}${error?.let { " error: $it" } ?: ""}")
        return body
    }

    fun callTool(name: String, vararg arguments: Pair<String, Any>): JsonObject =
        request(
            "tools/call",
            buildJsonObject {
                put("name", name)
                putJsonObject("arguments") {
                    arguments.forEach { [key, value] ->
                        when (value) {
                            is Number -> put(key, value)
                            is Boolean -> put(key, value)
                            else -> put(key, value.toString())
                        }
                    }
                }
            },
        )

    request(
        "initialize",
        buildJsonObject {
            put("protocolVersion", "2025-11-25")
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", "tracing")
                put("version", "1.0")
            }
        },
    )
    request("ping")
    request("ping", stringId = true)
    request("tools/list")
    request("resources/list")
    request("resources/templates/list")
    // the URIs without version, of another version and of the former views: read through the resource templates
    listOf("ui://motis/app.html", "ui://motis/0123456789ab/app.html", "ui://motis/explorer.html", "ui://motis/0123456789ab/departures.html").forEach { uri ->
        request("resources/read", buildJsonObject { put("uri", uri) })
    }
    // the view of Claude, not minified: another file
    request("resources/read", buildJsonObject { put("uri", "ui://motis/app.html") }, path = "/mcp/claude")
    // JSON-RPC errors: unknown resource, unknown method
    request("resources/read", buildJsonObject { put("uri", "ui://motis/unknown.html") })
    request("prompts/list")
    request("prompts/list", stringId = true)
    // the stateless protocol: no initialize, its version and client in each request
    fun modern(method: String, vararg params: Pair<String, JsonElement>) =
        request(
            method,
            buildJsonObject {
                params.forEach { [key, value] -> put(key, value) }
                putJsonObject("_meta") {
                    put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                    putJsonObject("io.modelcontextprotocol/clientCapabilities") {}
                    putJsonObject("io.modelcontextprotocol/clientInfo") {
                        put("name", "tracing")
                        put("version", "1.0")
                    }
                }
            },
            path = "/mcp/chatgpt",
            protocol = "2026-07-28",
            stringId = true,
        )
    modern("server/discover")
    modern("tools/list")
    modern("resources/list")
    modern("resources/templates/list")
    modern("resources/read", "uri" to JsonPrimitive("ui://motis/app.html"))
    modern("resources/read", "uri" to JsonPrimitive("ui://motis/unknown.html"))
    modern("prompts/list")
    modern("tools/call", "name" to JsonPrimitive("data_sources"), "arguments" to JsonObject(emptyMap()))

    callTool("server_info")
    callTool("search_places", "text" to PLACE)
    callTool("search_places", "text" to "45.7605,4.8597")
    val area = callTool("explore_area", "place" to PLACE, "radiusKm" to 1)
    area.firstValue("routeIdx")?.let { callTool("route_details", "routeIdx" to it.content.toLong()) }
    val departures = callTool("departures", "stop" to PLACE, "count" to 5)
    departures.firstValue("tripId")?.let { callTool("trip_details", "tripId" to it.content) }
    callTool("plan_journey", "from" to PLACE, "to" to "Villeurbanne")
    // journey options: walking profile, transfer margin, bike (ends sent as coordinates)
    callTool(
        "plan_journey",
        "from" to PLACE,
        "to" to "Villeurbanne",
        "maxWalkMinutes" to 10,
        "walkingSpeed" to "SLOW",
        "wheelchair" to true,
        "transferMargin" to "COMFORTABLE",
        "bike" to "ON_BOARD",
    )
    // journeys between cities, in the day (only coaches at night): discovery of the stations, then from station to
    // station, next page (cursor of the pairs)
    val morning = LocalDate.now(ZoneOffset.UTC).plusDays(1).atTime(8, 0).toInstant(ZoneOffset.UTC).toString()
    val cities = arrayOf("from" to "Paris", "to" to "Nantes", "time" to morning)
    callTool("plan_journey", *cities)
    callTool("plan_journey", *cities).firstValue("nextPageCursor")?.let { callTool("plan_journey", *cities, "pageCursor" to it.content) }
    callTool("reachability", "place" to PLACE)
    callTool("rentals", "place" to PLACE, "radiusKm" to 1)
    // error path: MOTIS error and invalid arguments
    callTool("trip_details", "tripId" to "unknown")
    callTool("departures")
}

/** First primitive value of [key], searched depth-first. */
private fun JsonElement.firstValue(key: String): JsonPrimitive? =
    when (this) {
        is JsonObject -> (this[key] as? JsonPrimitive) ?: values.firstNotNullOfOrNull { it.firstValue(key) }
        is JsonArray -> firstNotNullOfOrNull { it.firstValue(key) }
        else -> null
    }
