package org.litote.motis.mcp

import io.modelcontextprotocol.kotlin.sdk.server.RegisteredTool
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Collections

/**
 * Checks the `structuredContent` of every successful tool call of [server] against the `outputSchema` of the tool, and
 * records the mismatches in [errors]. Stricter than JSON schema: a property missing from the schema is a mismatch too
 * (the schema is generated from the results, it must describe all of them).
 */
class OutputSchemaCheck(server: Server) {
    val errors: MutableList<String> = Collections.synchronizedList(mutableListOf())

    init {
        val tools = server.tools.values.toList()
        tools.forEach { server.removeTool(it.tool.name) }
        server.addTools(
            tools.map { registered ->
                RegisteredTool(registered.tool) { request ->
                    registered.handler(this, request).also { result ->
                        val schema = registered.tool.outputSchema
                        val content = result.structuredContent
                        when {
                            result.isError == true -> {}
                            schema == null -> errors += "${registered.tool.name}: no outputSchema"
                            content == null -> errors += "${registered.tool.name}: no structuredContent"
                            else -> check(registered.tool.name, content, schema)
                        }
                    }
                }
            },
        )
    }

    private fun check(tool: String, content: JsonObject, schema: ToolSchema) {
        val root =
            JsonObject(
                buildMap {
                    put("type", JsonPrimitive("object"))
                    schema.properties?.let { put("properties", it) }
                    schema.required?.let { put("required", JsonArray(it.map(::JsonPrimitive))) }
                },
            )
        validate(content, root, schema.defs ?: JsonObject(emptyMap()), tool)
    }

    private fun validate(value: JsonElement, schema: JsonObject, defs: JsonObject, path: String) {
        schema["\$ref"]?.let { ref ->
            val name = ref.jsonPrimitive.content.removePrefix("#/\$defs/")
            val def = defs[name]?.jsonObject ?: return run { errors += "$path: unknown \$ref $name" }
            return validate(value, def, defs, path)
        }
        val type = schema["type"]?.jsonPrimitive?.content
        val ok =
            when (type) {
                null -> true
                "object" -> value is JsonObject
                "array" -> value is JsonArray
                "string" -> value is JsonPrimitive && value.isString
                "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                "integer" -> value is JsonPrimitive && !value.isString && value.longOrNull != null
                "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull != null
                else -> false
            }
        if (!ok || value is JsonNull) return run { errors += "$path: $value is not a $type" }
        schema["enum"]?.jsonArray?.let { values ->
            if (values.none { it.jsonPrimitive.contentOrNull == value.jsonPrimitive.contentOrNull }) errors += "$path: $value not in $values"
        }
        when (value) {
            is JsonObject -> {
                val properties = schema["properties"]?.jsonObject
                val additional = schema["additionalProperties"]?.jsonObject
                schema["required"]?.jsonArray?.forEach { name ->
                    if (name.jsonPrimitive.content !in value) errors += "$path: missing ${name.jsonPrimitive.content}"
                }
                value.forEach { (key, element) ->
                    val property = properties?.get(key)?.jsonObject ?: additional
                    if (property == null) errors += "$path.$key: not in the schema" else validate(element, property, defs, "$path.$key")
                }
            }
            is JsonArray -> schema["items"]?.jsonObject?.let { items -> value.forEachIndexed { i, e -> validate(e, items, defs, "$path[$i]") } }
            else -> {}
        }
    }
}
