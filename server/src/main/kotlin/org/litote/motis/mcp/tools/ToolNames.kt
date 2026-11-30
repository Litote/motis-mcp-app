package org.litote.motis.mcp.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.litote.motis.mcp.McpHost

/**
 * Names of the tools in this server. The texts (descriptions, instructions, summaries, errors) name the tools by their
 * verb_noun names; [LEGACY] gives the tools and these texts their first names instead, for the endpoints of Claude and
 * ChatGPT ([McpHost]): their connectors (permissions per tool, apps reviewed with their tools) know these names.
 */
enum class ToolNames {
    /** verb_noun names, on the generic endpoint. */
    CURRENT,

    /** First names, on the endpoints of the assistants. */
    LEGACY,
    ;

    /** Name of the tool named [current] here. */
    fun name(current: String): String = if (this == LEGACY) LEGACY_TOOL_NAMES[current] ?: current else current

    /** The tool named [current], to register here. */
    fun tool(current: String): ToolName = ToolName(current, this)

    /** [text] naming the tools by their names here. */
    fun text(text: String): String = if (this == LEGACY) RENAMED.replace(text) { LEGACY_TOOL_NAMES.getValue(it.value) } else text

    /** [element] with the tool names of its strings replaced, for the descriptions of a schema. */
    fun json(element: JsonElement): JsonElement =
        if (this == CURRENT) {
            element
        } else {
            when (element) {
                is JsonObject -> buildJsonObject { element.forEach { (key, value) -> put(key, json(value)) } }
                is JsonArray -> JsonArray(element.map(::json))
                is JsonPrimitive -> if (element.isString) JsonPrimitive(text(element.content)) else element
            }
        }

    /**
     * [html] of a view, given the names of the tools it calls when they are not the verb_noun ones: the views call
     * the tools by their verb_noun names, and read this table (`motis-tools`) to call them here.
     */
    fun view(html: String): String =
        if (this == CURRENT) {
            html
        } else {
            val table = buildJsonObject { LEGACY_TOOL_NAMES.forEach { (current, legacy) -> put(current, JsonPrimitive(legacy)) } }
            html.replaceFirst("<head>", """<head><script type="application/json" id="motis-tools">$table</script>""")
        }

    companion object {
        fun of(host: McpHost?): ToolNames = if (host == null) CURRENT else LEGACY
    }
}

/** A tool to register: its verb_noun name, [current], and the [names] of the tools in its server. */
data class ToolName(val current: String, val names: ToolNames = ToolNames.CURRENT) {
    /** Name of the tool in its server. */
    val name: String get() = names.name(current)
}

/** First name of the renamed tools, by verb_noun name. */
internal val LEGACY_TOOL_NAMES =
    mapOf(
        "get_departures" to "departures",
        "get_trip" to "trip_details",
        "get_route" to "route_details",
        "get_reachable_area" to "reachability",
        "find_rentals" to "rentals",
        "list_data_sources" to "data_sources",
        "get_server_info" to "server_info",
    )

/** The verb_noun names in a text (a name is never part of a longer word: `_` is a word character). */
private val RENAMED = Regex("""\b(${LEGACY_TOOL_NAMES.keys.joinToString("|")})\b""")
