package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * JSON schema of the `structuredContent` of a tool (its `outputSchema`), from the serializer of its result: the
 * [ToolOutput.of] encoding, without the fields for the views only ([viewFields], and [ToolOutput.VIEW_KEYS] at any
 * depth), and with [modelFields] in place of some of them (the schema of the value left to the model, see [ToolOutput.of]).
 *
 * The nested classes are in `$defs`. With `encodeDefaults` and without `explicitNulls` ([dtoJson]), a non-nullable
 * field is always present (required), a nullable one is omitted when null.
 */
@OptIn(ExperimentalSerializationApi::class)
class OutputSchema(
    serializer: KSerializer<*>,
    viewFields: Set<String> = emptySet(),
    modelFields: Map<String, JsonObject> = emptyMap(),
) {
    private val defs: LinkedHashMap<String, JsonObject> = linkedMapOf()

    /** Name in `$defs` of each class: its simple name, followed by a number if another class has it. */
    private val defNames: MutableMap<String, String> = mutableMapOf()

    val schema: ToolSchema

    init {
        val root = serializer.descriptor
        val properties = linkedMapOf<String, JsonElement>()
        val required = mutableListOf<String>()
        for (i in 0 until root.elementsCount) {
            val name = root.getElementName(i)
            val element = root.getElementDescriptor(i)
            val property =
                when (name) {
                    in modelFields -> modelFields.getValue(name)
                    in viewFields, in ToolOutput.VIEW_KEYS -> continue
                    else -> schemaOf(element)
                }
            properties[name] = property
            if (!element.isNullable && name !in modelFields) required += name
        }
        schema =
            ToolSchema(
                properties = JsonObject(properties),
                required = required.ifEmpty { null },
                defs = JsonObject(defs).takeIf { defs.isNotEmpty() },
            )
    }

    private fun schemaOf(descriptor: SerialDescriptor): JsonObject =
        when (descriptor.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")
            PrimitiveKind.BOOLEAN -> type("boolean")
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> type("integer")
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")
            SerialKind.ENUM ->
                buildJsonObject {
                    put("type", "string")
                    putJsonArray("enum") { (0 until descriptor.elementsCount).forEach { add(descriptor.getElementName(it)) } }
                }
            StructureKind.LIST ->
                buildJsonObject {
                    put("type", "array")
                    put("items", schemaOf(descriptor.getElementDescriptor(0)))
                }
            StructureKind.MAP ->
                buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", schemaOf(descriptor.getElementDescriptor(1)))
                }
            StructureKind.CLASS, StructureKind.OBJECT -> ref(descriptor)
            // polymorphic or contextual values: any JSON (none in the results today)
            else -> JsonObject(emptyMap())
        }

    /** Reference to the definition of a class, added once (a recursive class refers to itself). */
    private fun ref(descriptor: SerialDescriptor): JsonObject {
        val serialName = descriptor.serialName.removeSuffix("?")
        val name =
            defNames[serialName] ?: run {
                val simple = serialName.substringAfterLast('.')
                val name = generateSequence(1) { it + 1 }.map { if (it == 1) simple else "$simple$it" }.first { it !in defs }
                defNames[serialName] = name
                defs[name] = JsonObject(emptyMap())
                defs[name] = classSchema(descriptor)
                name
            }
        return buildJsonObject { put("\$ref", "#/\$defs/$name") }
    }

    private fun classSchema(descriptor: SerialDescriptor): JsonObject {
        val fields = (0 until descriptor.elementsCount).filter { descriptor.getElementName(it) !in ToolOutput.VIEW_KEYS }
        val required = fields.filter { !descriptor.getElementDescriptor(it).isNullable }
        return buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                fields.forEach { i -> put(descriptor.getElementName(i), schemaOf(descriptor.getElementDescriptor(i))) }
            }
            if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(descriptor.getElementName(it)) } }
        }
    }

    private fun type(name: String): JsonObject = buildJsonObject { put("type", name) }
}
