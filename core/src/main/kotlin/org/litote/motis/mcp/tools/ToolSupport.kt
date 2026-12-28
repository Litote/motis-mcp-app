package org.litote.motis.mcp.tools

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import org.litote.motis.mcp.reports.errorReported
import java.time.format.DateTimeFormatter
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ResultMeta
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.litote.motis.client.model.Mode
import org.litote.motis.mcp.CallStats
import org.litote.motis.mcp.AmbiguousPlaceException
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.MotisUnavailableException
import org.litote.motis.mcp.PlaceNotFoundException
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.dto.LEG_POLYLINES_META
import org.litote.motis.mcp.dto.LegPolylines
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Duration of each tool call and of its calls to the data sources, without its arguments nor its result (no personal
 * data): logged in normal operation, unlike the tool calls of [logger], to measure the latency and the caches.
 */
private val timingLogger: KLogger = KotlinLogging.logger("org.litote.motis.mcp.timing")

/**
 * The calls to each data source of a tool call ([CallStats.endpointLines]), one line by endpoint: logged in normal
 * operation like [timingLogger], for the counts and durations by endpoint of the dashboard.
 */
private val upstreamLogger: KLogger = KotlinLogging.logger("org.litote.motis.mcp.upstream")

internal val dtoJson: Json =
    Json {
        encodeDefaults = true
        explicitNulls = false
    }

/**
 * MOTIS modes that are not transit: street and on-demand modes, debug routes, the misspelled alias of `AERIAL_LIFT`.
 * The other modes are transit: those added by MOTIS are accepted without a change here.
 */
private val NON_TRANSIT_MODES: Set<Mode> =
    setOf(
        Mode.WALK, Mode.BIKE, Mode.RENTAL, Mode.CAR, Mode.CAR_PARKING, Mode.CAR_DROPOFF, Mode.ODM, Mode.RIDE_SHARING,
        Mode.FLEX, Mode.DEBUG_BUS_ROUTE, Mode.DEBUG_RAILWAY_ROUTE, Mode.DEBUG_FERRY_ROUTE, Mode.AREAL_LIFT, Mode.UNKNOWN_,
    )

private val TRANSIT_MODE_VALUES: List<Mode> = Mode.entries - NON_TRANSIT_MODES

/** Transit modes accepted by the tools (MOTIS `Mode` values). */
val TRANSIT_MODES: List<String> = TRANSIT_MODE_VALUES.map { it.serialName() }

/** Modes of the trains: MOTIS `RAIL` also includes the metros (`SUBWAY`). */
internal val TRAIN_MODES: List<Mode> =
    listOf(Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL, Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL, Mode.SUBURBAN)

/**
 * Result of a tool: a short text for the model, structured data for the view (some hosts give it to the model too),
 * and [meta] for the view only: the bulky data the model does not need (e.g. the paths of the legs).
 */
class ToolOutput(val text: String, val structured: JsonObject? = null, val meta: JsonObject? = null) {
    companion object {
        /** Key of the fields of a result for the views only in its `_meta`: the views put them back in the result. */
        const val VIEW_META: String = "view"

        /** Key of the [VIEW_KEYS] of a result in its `_meta` (see [split]): the views put them back in the result. */
        const val VIEW_PATCH_META: String = "viewPatch"

        /**
         * Fields of the results for the views only, at any depth: the trains of the departures and legs (brand, logo,
         * pictogram, from the line, the agency and the number the model has) and the board of a station.
         */
        val VIEW_KEYS: Set<String> = setOf("train", "board")

        /**
         * Output of [value]. [viewFields]: top-level fields of the result for the views only (bulky lists the model does
         * not need, the text tells it the essentials), sent in `_meta.view`; [modelFields] gives the value left to the
         * model in place of some of them (e.g. the stops without their coordinates), the others are removed. The
         * [VIEW_KEYS], at any depth, are sent in `_meta.viewPatch` (see [split]).
         */
        fun <T> of(
            text: String,
            serializer: KSerializer<T>,
            value: T,
            meta: JsonObject? = null,
            viewFields: Set<String> = emptySet(),
            modelFields: Map<String, JsonElement> = emptyMap(),
        ): ToolOutput {
            val full = localTimes(dtoJson.encodeToJsonElement(serializer, value), null).jsonObject
            val view = JsonObject(full.filterKeys { it in viewFields })
            val modelPart = JsonObject(full.mapNotNull { (key, v) -> (if (key in viewFields) modelFields[key] else v)?.let { key to it } }.toMap())
            val (structured, patch) = split(modelPart, VIEW_KEYS)
            val viewMeta =
                listOfNotNull(
                    (VIEW_META to view).takeIf { viewFields.isNotEmpty() },
                    patch?.let { VIEW_PATCH_META to it },
                )
            return ToolOutput(text, structured.jsonObject, if (viewMeta.isEmpty()) meta else JsonObject(meta.orEmpty() + viewMeta))
        }

        /**
         * [element] without the fields named [keys] at any depth, and the patch putting them back (null without them):
         * the same shape, the objects with only the fields leading to them, the arrays with null for the elements without.
         */
        internal fun split(element: JsonElement, keys: Set<String>): Pair<JsonElement, JsonElement?> =
            when (element) {
                is JsonObject -> {
                    val kept = mutableMapOf<String, JsonElement>()
                    val patch = mutableMapOf<String, JsonElement>()
                    for ((key, value) in element) {
                        if (key in keys) {
                            patch[key] = value
                            continue
                        }
                        val (rest, sub) = split(value, keys)
                        kept[key] = rest
                        sub?.let { patch[key] = it }
                    }
                    JsonObject(kept) to JsonObject(patch).takeIf { patch.isNotEmpty() }
                }
                is JsonArray -> {
                    val parts = element.map { split(it, keys) }
                    JsonArray(parts.map { it.first }) to
                        parts.takeIf { p -> p.any { it.second != null } }?.let { p -> JsonArray(p.map { it.second ?: JsonNull }) }
                }
                else -> element to null
            }

        /**
         * [element] with its UTC instants (`2026-12-09T17:35:00Z`) written with the offset of the time zone of their place
         * (`2026-12-09T18:35:00+01:00`): the same instants, but a model reading the result takes the UTC ones for local
         * times. The zone of an object is its `tz`, else that of one of its fields (the `stop` of a board, the `from` of a
         * leg), else the [zone] of the object containing it; the instants without any stay in UTC.
         */
        internal fun localTimes(element: JsonElement, zone: java.time.ZoneId?): JsonElement =
            when (element) {
                is JsonObject -> {
                    val own =
                        (element["tz"] ?: element.values.firstNotNullOfOrNull { (it as? JsonObject)?.get("tz") })
                            ?.let { (it as? JsonPrimitive)?.contentOrNull }
                            ?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                            ?: zone
                    JsonObject(element.mapValues { (_, v) -> localTimes(v, own) })
                }
                is JsonArray -> JsonArray(element.map { localTimes(it, zone) })
                is JsonPrimitive ->
                    if (zone != null && element.isString && UTC_INSTANT.matches(element.content)) {
                        JsonPrimitive(
                            java.time.Instant.parse(element.content).atZone(zone).toOffsetDateTime()
                                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        )
                    } else {
                        element
                    }
            }

        /** An ISO instant in UTC, as MOTIS and the DTOs write them. */
        private val UTC_INSTANT: Regex = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?Z""")

        /** [structured] with the [patch] of [split] put back. */
        fun merge(structured: JsonElement, patch: JsonElement?): JsonElement =
            when {
                patch == null || patch is JsonNull -> structured
                structured is JsonObject && patch is JsonObject ->
                    JsonObject(structured + patch.mapValues { (key, value) -> structured[key]?.let { merge(it, value) } ?: value })
                structured is JsonArray && patch is JsonArray -> JsonArray(structured.mapIndexed { i, it -> merge(it, patch.getOrNull(i)) })
                else -> patch
            }

        /** The structured content of [result] with the fields for the views only put back (see [of]). */
        fun viewData(result: CallToolResult): JsonObject? {
            val structured = result.structuredContent ?: return null
            val meta = result.meta
            val withView = (meta?.get(VIEW_META) as? JsonObject)?.let { JsonObject(structured + it) } ?: structured
            return merge(withView, meta?.get(VIEW_PATCH_META)).jsonObject
        }

        /** `_meta` with the [LegPolylines] of a result. */
        fun legPolylinesMeta(polylines: LegPolylines): JsonObject =
            buildJsonObject { put(LEG_POLYLINES_META, dtoJson.encodeToJsonElement(LegPolylines.serializer(), polylines)) }
    }
}

/** JSON schema of the tool arguments. */
class SchemaBuilder {
    private val properties: MutableMap<String, JsonObject> = mutableMapOf()
    private val required: MutableList<String> = mutableListOf()

    /** Bounds of the integer arguments: the SDK does not validate the arguments against the schema, [Args] does. */
    val bounds: MutableMap<String, LongRange> = mutableMapOf()

    /** Names of the arguments. */
    val names: Set<String> get() = properties.keys

    private fun property(name: String, type: String, description: String, required: Boolean, extra: JsonObjectBuilder.() -> Unit = {}) {
        properties[name] =
            buildJsonObject {
                put("type", type)
                put("description", description)
                extra()
            }
        if (required) this.required += name
    }

    fun string(name: String, description: String, required: Boolean = false, enum: List<String>? = null) =
        property(name, "string", description, required) {
            enum?.let { values -> putJsonArray("enum") { values.forEach { add(it) } } }
        }

    fun number(name: String, description: String, required: Boolean = false) = property(name, "number", description, required)

    fun integer(name: String, description: String, required: Boolean = false, minimum: Int? = null, maximum: Int? = null) {
        property(name, "integer", description, required) {
            minimum?.let { put("minimum", it) }
            maximum?.let { put("maximum", it) }
        }
        if (minimum != null || maximum != null) {
            bounds[name] = (minimum?.toLong() ?: Long.MIN_VALUE)..(maximum?.toLong() ?: Long.MAX_VALUE)
        }
    }

    fun boolean(name: String, description: String, required: Boolean = false) = property(name, "boolean", description, required)

    fun stringArray(name: String, description: String, enum: List<String>? = null) =
        property(name, "array", description, required = false) {
            putJsonObject("items") {
                put("type", "string")
                enum?.let { values -> putJsonArray("enum") { values.forEach { add(it) } } }
            }
        }

    fun build(): ToolSchema = ToolSchema(properties = JsonObject(properties), required = required.ifEmpty { null })
}

/** Typed access to the tool arguments. Invalid values, out of their [bounds] included, are reported to the caller. */
class Args(private val arguments: JsonObject, private val bounds: Map<String, LongRange> = emptyMap()) {
    private fun primitive(name: String): JsonPrimitive? =
        (arguments[name] as? JsonPrimitive)?.takeUnless { it.contentOrNull.isNullOrBlank() }

    fun string(name: String): String? = primitive(name)?.contentOrNull?.trim()

    fun requireString(name: String): String = string(name) ?: invalid("'$name' is required")

    fun double(name: String): Double? =
        primitive(name)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() ?: invalid("'$name' must be a number") }

    fun int(name: String): Int? = long(name)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else outOfBounds(name) }

    fun long(name: String): Long? =
        primitive(name)
            ?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() ?: invalid("'$name' must be an integer") }
            ?.also { value -> bounds[name]?.let { if (value !in it) outOfBounds(name) } }

    private fun outOfBounds(name: String): Nothing {
        val range = bounds[name]
        invalid(
            when {
                range == null -> "'$name' is out of range"
                range.last == Long.MAX_VALUE -> "'$name' must be at least ${range.first}"
                range.first == Long.MIN_VALUE -> "'$name' must be at most ${range.last}"
                else -> "'$name' must be between ${range.first} and ${range.last}"
            },
        )
    }

    fun boolean(name: String): Boolean? =
        primitive(name)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() ?: invalid("'$name' must be a boolean") }

    fun stringList(name: String): List<String>? =
        when (val value = arguments[name]) {
            null -> null
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotEmpty() }
            is JsonPrimitive -> value.contentOrNull?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            else -> invalid("'$name' must be an array of strings")
        }?.ifEmpty { null }

    /**
     * ISO-8601 date-time: an instant (`2026-10-09T08:00:00Z` or with offset), or a local date-time (`2026-10-09T08:00`)
     * in the time zone given by [zone]. The models often omit the offset: [zone] is only called then (it may call MOTIS).
     */
    suspend fun instant(name: String, zone: suspend () -> String?): Instant? = string(name)?.let { instant(name, it, zone) }

    /** The time resolved by [time] from a date without hour, as a local date-time; empty for now. Null for another call. */
    var resolvedTime: String? = null
        private set

    /**
     * The `time` of the search (see [instant]), null for now. The models also give a date without hour, in `time` or in
     * a `day` or `date` that they make up: from [DEFAULT_HOUR] on that day, from [now] when it is today at the place.
     */
    suspend fun time(now: Instant = Clock.System.now(), zone: suspend () -> String?): Instant? {
        val value = string("time") ?: DATE_ARGUMENTS.firstNotNullOfOrNull { string(it) } ?: return null
        val date = runCatching { java.time.LocalDate.parse(value) }.getOrNull()
        if (date == null) {
            // a date-time in 'day' or 'date': the views only know 'time'
            return instant("time", value, zone).also { if (string("time") == null) resolvedTime = value }
        }
        val tz = zone()
        val today = tz?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }?.let { java.time.Instant.ofEpochMilli(now.toEpochMilliseconds()).atZone(it).toLocalDate() }
        if (date == today) {
            resolvedTime = ""
            return null
        }
        val local = "${date}T$DEFAULT_HOUR"
        return instant("time", local) { tz }.also { resolvedTime = local }
    }

    private suspend fun instant(name: String, value: String, zone: suspend () -> String?): Instant {
        runCatching { Instant.parse(value) }.getOrNull()?.let { return it }
        val local =
            runCatching { java.time.LocalDateTime.parse(value.replace(' ', 'T')) }.getOrNull()
                ?: invalid("'$name' must be an ISO-8601 date-time, e.g. 2026-10-09T08:00:00+02:00")
        val tz =
            zone()?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: invalid("'$name' has no UTC offset and the time zone of the place is unknown: add the offset, e.g. 2026-10-09T08:00:00+02:00")
        val instant = local.atZone(tz).toInstant()
        return Instant.fromEpochSeconds(instant.epochSecond, instant.nano)
    }

    /** Value of an enum argument, case-insensitive. */
    inline fun <reified E : Enum<E>> enum(name: String): E? =
        string(name)?.let { value ->
            enumValues<E>().firstOrNull { it.name.equals(value, ignoreCase = true) }
                ?: invalid("'$name' must be one of ${enumValues<E>().joinToString { it.name }}")
        }

    /**
     * Transit modes of an argument. With [railIsTrains], `RAIL` is the trains only (see [TRAIN_MODES]): MOTIS also
     * includes the metros in it, e.g. the metro B of Lyon on the board of the trains of Part-Dieu, or in the journeys by
     * train only. Without, the MOTIS `RAIL`: the rail network of a map, its metros included.
     */
    fun modes(name: String, railIsTrains: Boolean = true): List<Mode>? {
        val modes =
            stringList(name)?.map { value ->
                TRANSIT_MODE_VALUES.firstOrNull { it.serialName().equals(value, ignoreCase = true) }
                    ?: invalid("unknown mode '$value' (expected one of ${TRANSIT_MODES.joinToString()})")
            }
        if (!railIsTrains) return modes
        return modes?.flatMap { if (it == Mode.RAIL) TRAIN_MODES else listOf(it) }?.distinct()
    }

    @PublishedApi
    internal fun invalid(message: String): Nothing = throw MotisToolException("Invalid argument: $message")

    internal companion object {
        /** Hour of a search for a date without hour. */
        const val DEFAULT_HOUR: String = "08:00"

        /** Names the models make up for the date of a search, out of the schemas: read as `time` (see [time]). */
        val DATE_ARGUMENTS: List<String> = listOf("day", "date")
    }
}

/**
 * Labels of a tool: its readable [title], and the status of a call shown by ChatGPT while it runs ([invoking]) and once
 * done ([invoked]), at most 64 characters: the pictogram of the tool, then a few words.
 */
class ToolLabels(val title: String, val invoking: String, val invoked: String) {
    init {
        require(invoking.length <= MAX_STATUS_LENGTH && invoked.length <= MAX_STATUS_LENGTH) { "status longer than $MAX_STATUS_LENGTH characters" }
    }

    fun statusMeta(): JsonObject =
        buildJsonObject {
            put("openai/toolInvocation/invoking", invoking)
            put("openai/toolInvocation/invoked", invoked)
        }

    private companion object {
        const val MAX_STATUS_LENGTH: Int = 64
    }
}

/**
 * The error of a tool call made in the process (the images), set in its coroutine context: the tool result has its
 * message only. [kind] for a [MotisToolException], [internal] for another exception.
 */
class ToolErrorRecorder : AbstractCoroutineContextElement(ToolErrorRecorder) {
    var kind: ToolErrorKind? = null
    var internal: Boolean = false

    companion object Key : CoroutineContext.Key<ToolErrorRecorder>
}

/**
 * Registers a read-only tool calling the MOTIS API, optionally rendered by [view]. [output] is the schema of its
 * `structuredContent`.
 * [MotisToolException]s are returned as tool errors (`isError = true`), the other exceptions as a generic tool error.
 */
fun Server.motisTool(
    name: String,
    labels: ToolLabels,
    description: String,
    output: OutputSchema,
    view: AppView? = null,
    schema: SchemaBuilder.() -> Unit = {},
    handler: suspend (Args) -> ToolOutput,
) {
    val schemaBuilder = SchemaBuilder().apply(schema)
    addTool(
        Tool(
            name = name,
            title = labels.title,
            description = description,
            inputSchema = schemaBuilder.build(),
            outputSchema = output.schema,
            annotations =
                ToolAnnotations(title = labels.title, readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = true),
            meta = JsonObject(view?.toolMeta().orEmpty() + labels.statusMeta()),
        ),
    ) { request ->
        val arguments = request.arguments ?: JsonObject(emptyMap())
        val start = TimeSource.Monotonic.markNow()
        val stats = CallStats()
        var outcome = "failed"
        try {
            checkNoUnknownDate(name, arguments, schemaBuilder.names)
            val args = Args(arguments, schemaBuilder.bounds)
            val output = withContext(stats) { handler(args) }
            val meta = args.resolvedTime?.let { JsonObject(output.meta.orEmpty() + (RESOLVED_TIME_META to JsonPrimitive(it))) } ?: output.meta
            outcome = "ok"
            // one line per call, to see what the models ask (e.g. the arguments they make up)
            logger.info { "Tool $name(${arguments.forLog()}) in ${start.elapsedNow().inWholeMilliseconds} ms: ${output.text.lineSequence().first().take(LOGGED_LENGTH)}" }
            CallToolResult(content = listOf(TextContent(output.text)), structuredContent = output.structured, meta = meta?.let(::ResultMeta))
        } catch (e: MotisToolException) {
            outcome = "error"
            currentCoroutineContext()[ToolErrorRecorder]?.kind = e.kind
            logger.info { "Tool $name(${arguments.forLog()}) failed in ${start.elapsedNow().inWholeMilliseconds} ms: ${e.message}" }
            CallToolResult(content = listOf(TextContent(e.message ?: "error")), isError = true, meta = e.errorMeta()?.let(::ResultMeta))
        } catch (e: CancellationException) {
            outcome = "cancelled"
            throw e
        } catch (e: Exception) {
            // a bug or an unexpected MOTIS answer: logged with its stack trace, its details are not given to the caller
            currentCoroutineContext()[ToolErrorRecorder]?.internal = true
            logger.errorReported(e, context = "Arguments: ${arguments.forLog()}") { "Tool $name failed unexpectedly" }
            CallToolResult(content = listOf(TextContent("Internal error of the tool $name")), isError = true)
        } finally {
            timingLogger.info { "$name $outcome in ${start.elapsedNow().inWholeMilliseconds} ms ${stats.summary()}" }
            if (upstreamLogger.isInfoEnabled()) stats.endpointLines(name).forEach { upstreamLogger.info { it } }
        }
    }
}

/** A date at the start of the value of an argument (`2026-12-29`, `2026-12-29T08:00`). */
private val DATE_VALUE: Regex = Regex("""(\d{4}-\d{2}-\d{2})(?!\d).*""")

/**
 * Fails when the date of a call of [tool] is in an argument out of its schema ([declared]), e.g. `departureTime`
 * instead of `time` (`day` and `date` are read, see [Args.time]): ignored like the other unknown arguments, the result would be the one of now, without the model nor the user knowing it.
 */
internal fun checkNoUnknownDate(tool: String, arguments: JsonObject, declared: Set<String>) {
    val args = Args(arguments)
    if ("time" !in declared || args.string("time") != null || Args.DATE_ARGUMENTS.any { args.string(it) != null }) return
    for ((name, element) in arguments) {
        if (name in declared) continue
        val value = (element as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
        val date = DATE_VALUE.matchEntire(value)?.groupValues?.get(1) ?: continue
        throw MotisToolException(
            "Invalid argument: '$name' is not an argument of $tool: give the date and the hour in 'time', " +
                "ISO-8601, e.g. ${date}T${Args.DEFAULT_HOUR}",
        )
    }
}

/**
 * `_meta` of the error [this], for the pages of the views to show it in their language: the candidates of an ambiguous
 * place (`ambiguous`), a place not found (`notFound`: its input and argument), or the server unavailable (`unavailable`: its name, and the seconds to wait when known).
 */
private fun MotisToolException.errorMeta(): JsonObject? =
    when (this) {
        is AmbiguousPlaceException -> ambiguousMeta(this)
        is PlaceNotFoundException ->
            buildJsonObject {
                putJsonObject(NOT_FOUND_META) {
                    put("input", input)
                    put("argument", argument)
                }
            }
        is MotisUnavailableException ->
            buildJsonObject {
                putJsonObject(UNAVAILABLE_META) {
                    put("server", server)
                    retryAfterSeconds?.let { put("retryAfterSeconds", it) }
                }
            }
        else -> null
    }

private fun ambiguousMeta(e: AmbiguousPlaceException): JsonObject =
        buildJsonObject {
            putJsonObject(AMBIGUOUS_META) {
                put("input", e.input)
                put("argument", e.argument)
                putJsonArray("candidates") {
                    e.candidates.forEach { c ->
                        addJsonObject {
                            put("name", c.name)
                            c.area?.let { put("area", it) }
                            put("text", c.text)
                            put("place", c.place)
                        }
                    }
                }
            }
        }

/** Key of the candidates of an ambiguous place in the `_meta` of an error (see [errorMeta]). */
const val AMBIGUOUS_META: String = "ambiguous"

/** Key of the place not found in the `_meta` of an error (see [errorMeta]). */
const val NOT_FOUND_META: String = "notFound"

/** Key of the server unavailable in the `_meta` of an error (see [errorMeta]). */
const val UNAVAILABLE_META: String = "unavailable"

/** Key of [Args.resolvedTime] in the `_meta` of a result: the views show it, only knowing the arguments of the model. */
const val RESOLVED_TIME_META: String = "resolvedTime"

/** Longest argument value, or first line of a result, in the logs. */
private const val LOGGED_LENGTH: Int = 100

/** Coordinates in a text (`lat,lon`), rounded in the logs. */
private val COORDINATES_IN_TEXT: Regex = Regex("""(-?\d{1,3}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)""")

/**
 * The arguments of a tool call for the logs: the coordinates rounded to 2 decimals (about 1 km, the position of the user
 * is personal data), the values truncated.
 */
internal fun JsonObject.forLog(): String = entries.joinToString { (key, value) -> "$key=${value.forLog()}" }

private fun JsonElement.forLog(): String =
    when (this) {
        is JsonPrimitive -> if (isString) "\"${roundCoordinates(content).take(LOGGED_LENGTH)}\"" else content
        is JsonArray -> joinToString(",", "[", "]") { it.forLog() }
        is JsonObject -> "{…}"
    }

/** [text] with its `lat,lon` coordinates rounded to 2 decimals. */
internal fun roundCoordinates(text: String): String =
    COORDINATES_IN_TEXT.replace(text) { m ->
        val (lat, lon) = m.destructured
        "%.2f,%.2f".format(java.util.Locale.ROOT, lat.toDouble(), lon.toDouble())
    }

private val TIME_FORMAT: DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

/** `HH:mm` of an ISO instant, in the [tz] time zone of the place (UTC when unknown). */
fun hhmm(iso: String?, tz: String?): String =
    iso?.let {
        val zone = runCatching { java.time.ZoneId.of(tz) }.getOrDefault(java.time.ZoneOffset.UTC)
        java.time.Instant.parse(it).atZone(zone).format(TIME_FORMAT)
    } ?: "--:--"
