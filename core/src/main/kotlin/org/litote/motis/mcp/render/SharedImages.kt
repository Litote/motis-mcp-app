package org.litote.motis.mcp.render

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitationCompleteNotification
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.ListRootsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListRootsResult
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.PingRequest
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ServerNotification
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.PlaceCandidate
import org.litote.motis.mcp.TtlCache
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cache.SharedTier
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.LEG_POLYLINES_META
import org.litote.motis.mcp.dto.LegPolylines
import org.litote.motis.mcp.dto.OtherTrainDto
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.dto.UnmatchedDto
import org.litote.motis.mcp.reports.errorReported
import org.litote.motis.mcp.tools.AMBIGUOUS_META
import org.litote.motis.mcp.tools.NOT_FOUND_META
import org.litote.motis.mcp.tools.ToolErrorRecorder
import org.litote.motis.mcp.tools.ToolOutput
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

private val logger: KLogger = KotlinLogging.logger {}

/** Path of the images: `/img/<view>.png` (the image) and `/img/<view>.txt` (its text alternative). */
const val IMAGES_PATH: String = "/img"

/** An argument of a shared view that cannot be used: answered by a 400, with its message. */
class InvalidShareRequest(message: String) : IllegalArgumentException(message)

/**
 * Images of the results of the tools, made without an assistant, to share them (e.g. on Mastodon: attached to a post,
 * or the preview of a link to a view): the tool is called in the process, with the arguments of the URL, and its
 * result drawn by Kotlin in SVG, rasterized by [resvg].
 *
 * The time of the data is fixed by the `at` argument (an instant), so that the image of a URL never changes and can be
 * cached by CloudFront: every Mastodon server fetches the preview of a link by itself, within seconds.
 */
class SharedImages(
    private val tools: Server,
    private val resvg: Resvg?,
    private val site: String?,
    /** The source of the data, in the footer of the images (and the description of the pages /v). */
    val source: String?,
    /** Where the images are rasterized (CPU-bound): not on the threads of the HTTP engine. */
    private val renderDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Where the results of the tools are shared by the processes (the Lambda instances), see [results]. */
    sharedCache: SharedCache = NoSharedCache,
    private val clock: () -> Instant = Instant::now,
) {
    /**
     * The results of the tools by their arguments, kept as long as the answers of their URLs ([cacheSeconds]): the image
     * (`png`) and the text alternative (`txt`) of a URL, two requests, describe the same result, and not two answers of
     * MOTIS (its real time, or two Lambda instances).
     */
    private val results: TtlCache<String, CallToolResult> =
        TtlCache(
            maxSize = RESULTS_CACHE_SIZE,
            ttl = FIXED_CACHE_SECONDS.seconds,
            name = "imageResult",
            keep = { it.isError != true },
            shared = SharedTier(sharedCache, ttl = { FIXED_CACHE_SECONDS.seconds }, CallToolResult.serializer(), key = { "image-result:v2:${sha256(it)}" }),
        )

    /** True when the PNG images can be drawn (the native library of resvg is loaded); the text alternatives always can. */
    val drawsImages: Boolean get() = resvg != null

    /** The source of the data in the footer of an image, in its language: `data Transitous`. */
    private fun dataSource(messages: Messages): String? = source?.let { messages.t("dataSource", "source" to it) }

    /** What an image is drawn from: the result of the tool, the URL and how the image is asked. */
    private class Drawing(val result: CallToolResult, val parameters: Parameters, val layout: Layout, val theme: Theme, val messages: Messages, val at: Instant)

    /**
     * A shared view: its tool, the arguments of the URL it accepts (to call the tool), and its image drawn from the result
     * of the tool.
     */
    private class View(
        val tool: String,
        val arguments: (Parameters, Layout, Messages, Instant?) -> JsonObject,
        val image: (Drawing) -> SharedImage,
        /** True when a local `time` of the URL (without offset) fixes the time of the image, as `at` does. */
        val localTime: Boolean = false,
        /** The result to draw given within the first one, without another call (the first tab of a station). */
        val within: (CallToolResult) -> CallToolResult? = { null },
        /**
         * The arguments of a second call of the tool, when its first result (of the given arguments) cannot fill the
         * image; null to draw the first result.
         */
        val retry: (CallToolResult, Parameters, Layout, JsonObject) -> JsonObject? = { _, _, _, _ -> null },
        /** The time zone of the place of a result (the stop, the origin), in which the tool reads a local `time`. */
        val zone: (CallToolResult) -> String? = { null },
        /** What the result holds instead, when nothing matched the filters of the request (see [Attachment.NoMatch]). */
        val unmatched: (CallToolResult) -> UnmatchedDto? = { null },
        /** True when the result holds nothing (see [Attachment.Empty]). */
        val empty: (CallToolResult) -> Boolean = { false },
        /** True for a view of a text only (see [TextOnly]): no PNG image. */
        val textOnly: Boolean = false,
        /** The parameters of the page of the view showing the result itself, when the URL asked it otherwise (see [Attachment.Text.link]). */
        val link: (CallToolResult) -> Parameters? = { null },
        /** The other trains of the number of a trip asked by its number (see [Attachment.Text.otherTrains]). */
        val otherTrains: (CallToolResult) -> List<OtherTrainDto> = { emptyList() },
        /** The trip of a result, to follow it (see [Attachment.Text.trip]). */
        val trip: (CallToolResult) -> TripResult? = { null },
    )

    /**
     * A result shown as text only (e.g. the stops of a trip): it has no image; [short], its shorter text for a place too
     * small for it (see [Attachment.Text.short]).
     */
    private class TextOnly(private val text: String, val short: String? = null) : SharedImage {
        override fun svg(): Svg = throw UnsupportedOperationException("a text only")

        override fun altText(): String = text

        override fun undrawableText(): String? = null
    }

    /** The itineraries drawn: the count of the URL, the rows of a card at most. */
    private fun journeyRows(parameters: Parameters, layout: Layout): Int {
        val count = parameters["count"]?.let { it.toIntOrNull()?.takeIf { count -> count in 1..MAX_JOURNEY_ROWS } ?: throw InvalidShareRequest("invalid count") }
        return minOf(count ?: DEFAULT_JOURNEY_ROWS, if (layout == Layout.CARD) CARD_JOURNEY_ROWS else MAX_JOURNEY_ROWS)
    }

    /**
     * The itinerary chosen in the view (`itinerary`, see [ChosenItinerary]); null without it, or when it names none (a link
     * edited by hand): the image of the journey, as the view shows it.
     */
    private fun chosenItinerary(parameters: Parameters): ChosenItinerary? = parameters.text("itinerary")?.let(ChosenItinerary::parse)

    /** A text argument of the URL, trimmed and cut, or null when empty. */
    private fun Parameters.text(name: String): String? = this[name]?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT)

    /** The departures drawn: the count of the URL, the rows of a card at most. */
    private fun departuresRows(parameters: Parameters, layout: Layout): Int {
        val maxCount = if (layout == Layout.CARD) CARD_ROWS else MAX_FULL_ROWS
        val count = parameters["count"]?.let { it.toIntOrNull()?.takeIf { count -> count in 1..MAX_FULL_ROWS } ?: throw InvalidShareRequest("invalid count") }
        return minOf(count ?: DEFAULT_FULL_ROWS, maxCount)
    }

    private fun departures(result: CallToolResult): DeparturesResult =
        json.decodeFromJsonElement(DeparturesResult.serializer(), ToolOutput.viewData(result) ?: JsonObject(emptyMap()))

    private fun trip(result: CallToolResult): TripResult =
        json.decodeFromJsonElement(TripResult.serializer(), ToolOutput.viewData(result) ?: JsonObject(emptyMap()))

    private fun journey(result: CallToolResult): JourneyResult =
        json.decodeFromJsonElement(JourneyResult.serializer(), ToolOutput.viewData(result) ?: JsonObject(emptyMap()))

    private fun zoneOf(tz: String?): ZoneId? = tz?.let { runCatching { ZoneId.of(it) }.getOrNull() }

    private val views: Map<String, View> =
        mapOf(
            "departures" to
                View(
                    "departures",
                    localTime = true,
                    zone = { departures(it).stop.tz },
                    unmatched = { departures(it).unmatched },
                    empty = { departures(it).stopTimes.isEmpty() },
                    image = { d ->
                        val departures = departures(d.result)
                        // a local time of the URL: in the time zone of the stop, as the tool reads it
                        val asked =
                            if (d.parameters["at"] != null) {
                                null
                            } else {
                                localTime(d.parameters)?.atZone(zoneOf(departures.stop.tz) ?: ZoneOffset.UTC)?.toInstant()
                            }
                        DeparturesImage(
                            departures,
                            d.layout,
                            d.messages,
                            asked ?: d.at,
                            site,
                            dataSource(d.messages),
                            maxRows = departuresRows(d.parameters, d.layout),
                            via = d.parameters.text("via"),
                            theme = d.theme,
                        )
                    },
                    // the board of the first tab, asked again (retry) only when the tool could not load it
                    within = { result ->
                        departures(result).firstTab?.let { tab ->
                            CallToolResult(result.content, structuredContent = json.encodeToJsonElement(DeparturesResult.serializer(), tab.board).jsonObject)
                        }
                    },
                    // unless the URL chooses its modes or lines: the first tab of a railway station, as the view opens on
                    // it (its trains, not its RER drawn among them); else, when the board of the country of the station
                    // draws only its trains, too few among the buses of the first result (e.g. a RER stop served by many
                    // buses), its trains only are asked
                    retry = { result, parameters, layout, arguments ->
                        val departures = departures(result)
                        val board = departures.board?.takeIf(CountryBoardImage::draws)
                        val tab = StationTabs.first(departures.stationLines.orEmpty())
                        when {
                            "modes" in arguments || "lines" in arguments -> null
                            tab != null ->
                                JsonObject(
                                    arguments + buildMap {
                                        put("station", JsonPrimitive(true))
                                        put("modes", JsonArray(tab.modes.map(::JsonPrimitive)))
                                        tab.lines?.let { put("lines", JsonArray(it.map(::JsonPrimitive))) }
                                    },
                                )
                            board == null -> null
                            departures.stopTimes.count { DeparturesImage.onBoard(board, it) } >= departuresRows(parameters, layout) -> null
                            else -> {
                                val modes = if (board == "sncf") TRAIN_MODES + "TRAM" else TRAIN_MODES
                                JsonObject(arguments + ("modes" to JsonArray(modes.map(::JsonPrimitive))))
                            }
                        }
                    },
                    arguments = { parameters, layout, messages, at ->
                        val stop = parameters["stop"]?.trim()?.takeIf { it.isNotEmpty() }
                        val stopId = parameters["stopId"]?.trim()?.takeIf { it.isNotEmpty() }
                        if (stop == null && stopId == null) throw InvalidShareRequest("'stop' or 'stopId' is required")
                        JsonObject(
                            buildMap {
                                stop?.let { put("stop", JsonPrimitive(it.take(MAX_TEXT))) }
                                stopId?.let { put("stopId", JsonPrimitive(it.take(MAX_TEXT))) }
                                (at?.toString() ?: localTime(parameters)?.toString())?.let { put("time", JsonPrimitive(it)) }
                                // more departures than drawn: the board of a railway station (SNCF, DB...) draws only its
                                // trains, its buses and metros (most of the departures of a big station) left out
                                put("count", JsonPrimitive(departuresRows(parameters, layout) * DEPARTURES_FETCHED_PER_ROW))
                                parameters["arriveBy"]?.let { put("arriveBy", JsonPrimitive(it == "true")) }
                                parameters["station"]?.let { put("station", JsonPrimitive(it == "true")) }
                                parameters["via"]?.trim()?.takeIf { it.isNotEmpty() }?.let { put("via", JsonPrimitive(it.take(MAX_TEXT))) }
                                parameters["lines"]?.trim()?.takeIf { it.isNotEmpty() }?.let { put("lines", JsonPrimitive(it.take(MAX_TEXT))) }
                                parameters["modes"]?.trim()?.takeIf { it.isNotEmpty() }?.let { put("modes", JsonPrimitive(it.take(MAX_TEXT))) }
                                put("language", JsonPrimitive(messages.language))
                            },
                        )
                    },
                ),
            // the stops of a train, by its id or by its number at a station (see trip_details): its text only
            "trip" to
                View(
                    "trip_details",
                    localTime = true,
                    textOnly = true,
                    zone = { TripText.zone(trip(it)) },
                    image = { d -> TripText(trip(d.result), d.messages).let { TextOnly(it.text(), it.fromAskedStop()) } },
                    link = { result -> Parameters.build { append("tripId", trip(result).tripId) } },
                    otherTrains = { trip(it).otherTrains.orEmpty() },
                    trip = ::trip,
                    arguments = { parameters, _, messages, at ->
                        val tripId = parameters.text("tripId")
                        val train = parameters.text("train")
                        val stop = parameters.text("stop")
                        val stopId = parameters.text("stopId")
                        if (tripId == null && (train == null || (stop == null && stopId == null))) throw InvalidShareRequest("'tripId', or 'train' and 'stop', is required")
                        JsonObject(
                            buildMap {
                                tripId?.let { put("tripId", JsonPrimitive(it)) }
                                train?.let { put("train", JsonPrimitive(it)) }
                                stop?.let { put("stop", JsonPrimitive(it)) }
                                stopId?.let { put("stopId", JsonPrimitive(it)) }
                                (at?.toString() ?: localTime(parameters)?.toString())?.let { put("time", JsonPrimitive(it)) }
                                put("language", JsonPrimitive(messages.language))
                            },
                        )
                    },
                ),
            "journey" to
                View(
                    "plan_journey",
                    localTime = true,
                    empty = { journey(it).let { result -> result.itineraries.isEmpty() && result.direct.isEmpty() } },
                    zone = { JourneyImage.originTimeZone(journey(it)) },
                    image = { d ->
                        val journey = journey(d.result)
                        // the paths of the legs, for the views only: in the _meta of the result
                        val paths = (d.result.meta?.get(LEG_POLYLINES_META) as? JsonObject)?.let { json.decodeFromJsonElement(LegPolylines.serializer(), it) }
                        // a local time of the URL: in the time zone of the origin, as the tool reads it
                        val asked =
                            if (d.parameters["at"] != null) {
                                null
                            } else {
                                localTime(d.parameters)?.atZone(zoneOf(JourneyImage.originTimeZone(journey)) ?: ZoneOffset.UTC)?.toInstant()
                            }
                        JourneyImage(
                            journey,
                            paths,
                            d.layout,
                            d.messages,
                            asked ?: d.at,
                            site,
                            dataSource(d.messages),
                            maxRows = journeyRows(d.parameters, d.layout),
                            selected = chosenItinerary(d.parameters),
                            theme = d.theme,
                        )
                    },
                    arguments = { parameters, layout, messages, at ->
                        val to = parameters.text("to") ?: throw InvalidShareRequest("'to' is required")
                        val from = parameters.text("from")
                        // the position of the user: the origin without 'from', as for the tool
                        val position = parameters.text("position")
                        if (from == null && position == null) throw InvalidShareRequest("'from' or 'position' is required")
                        JsonObject(
                            buildMap {
                                from?.let { put("from", JsonPrimitive(it)) }
                                position?.let { put("position", JsonPrimitive(it)) }
                                put("to", JsonPrimitive(to))
                                (at?.toString() ?: localTime(parameters)?.toString())?.let { put("time", JsonPrimitive(it)) }
                                // the itinerary chosen in the view: perhaps after the rows drawn, among the most of them
                                put("count", JsonPrimitive(if (chosenItinerary(parameters) != null) MAX_JOURNEY_ROWS else journeyRows(parameters, layout)))
                                parameters["arriveBy"]?.let { put("arriveBy", JsonPrimitive(it == "true")) }
                                parameters.text("modes")?.let { put("modes", JsonPrimitive(it)) }
                                // the options of the itineraries, as given: checked by the tool (an invalid one is a 400)
                                JOURNEY_OPTIONS.forEach { name -> parameters.text(name)?.let { put(name, JsonPrimitive(it)) } }
                                put("language", JsonPrimitive(messages.language))
                            },
                        )
                    },
                ),
        )

    /**
     * Response to a request of an image: [body] of [contentType], cached [cacheSeconds], not cached when null (no-store:
     * else CloudFront would keep it for the default TTL of its cache policy), redirected to [location] if any.
     */
    class Answer(val status: HttpStatusCode, val contentType: ContentType, val body: ByteArray, val cacheSeconds: Int?, val location: String? = null) {
        val text: String get() = body.decodeToString()

        companion object {
            fun text(status: HttpStatusCode, text: String, cacheSeconds: Int? = null) =
                Answer(status, ContentType.Text.Plain.withParameter("charset", "utf-8"), text.toByteArray(), cacheSeconds)
        }
    }

    /**
     * An image of a result and its text alternative, to attach to a post (e.g. a reply of the Mastodon bot): one call
     * of the tool for both.
     */
    sealed interface Attachment {
        /** The text alternative of the result, or the error of the tool or of the request. */
        val text: String

        /** The time zone of the place of the result (the stop, the origin), in which the tool read a local `time`. */
        val zone: ZoneId? get() = null

        /**
         * The PNG image [png] of the result, described by [text], whose first [results] lines after its heading are the
         * results (see [SharedImage.altTextResults]).
         */
        class Image(val png: ByteArray, override val text: String, override val zone: ZoneId? = null, val results: Int = Int.MAX_VALUE) : Attachment

        /**
         * A result that cannot be drawn (no resvg, or names in letters the fonts do not have, or a view of a text only):
         * its text alternative; [link], the parameters of the page of the view showing this result, when the URL asked
         * it otherwise (a train by its number: its trip); [otherTrains], the other trains of the number of a trip asked
         * by its number; [short], a shorter text when [text] does not fit (a trip from the station where it was asked);
         * [trip], the result of a trip, to follow it.
         */
        class Text(
            override val text: String,
            override val zone: ZoneId? = null,
            val link: Parameters? = null,
            val otherTrains: List<OtherTrainDto> = emptyList(),
            val short: String? = null,
            val trip: TripResult? = null,
        ) : Attachment

        /**
         * Nothing matched the filters of the request (the lines, the place of 'via'): the destinations (origins of
         * arrivals) and lines of the [unmatched] results read, for the user to correct the request; [text], the text
         * alternative of the empty result.
         */
        class NoMatch(val unmatched: UnmatchedDto, override val text: String, override val zone: ZoneId? = null) : Attachment

        /** A result holding nothing (no departure, no itinerary): [text], its text alternative, telling there is none. */
        class Empty(override val text: String, override val zone: ZoneId? = null) : Attachment

        /**
         * No result: the error of the request or of the tool, with the [status] of its HTTP answer; to tell it in the
         * language of the reader, [ambiguous], the place matching several ones and its candidates, or [notFound], the
         * place found nowhere, as written.
         */
        class Failure(val status: HttpStatusCode, override val text: String, val ambiguous: Ambiguity? = null, val notFound: String? = null) : Attachment
    }

    /** A place written as [input] matching several [candidates] (see `AmbiguousPlaceException`). */
    data class Ambiguity(val input: String, val candidates: List<PlaceCandidate>)

    /** A result to draw, or the answer of its error. */
    private sealed interface Drawn {
        /** [result]: the result of the tool, read again for the time zone of its place by [attachment] only. */
        class Ready(val image: SharedImage, val cacheSeconds: Int, val result: CallToolResult) : Drawn

        class Failed(val answer: Answer, val ambiguous: Ambiguity? = null, val notFound: String? = null) : Drawn
    }

    /** Calls the tool of [shared] with the arguments of [parameters], and builds the image of its result. */
    private suspend fun draw(shared: View, parameters: Parameters): Drawn {
        val [image, result] =
            try {
                val layout = Layout.of(parameters["layout"]) ?: throw InvalidShareRequest("invalid layout")
                val theme = Theme.of(parameters["theme"]) ?: throw InvalidShareRequest("invalid theme: 'light' or 'dark'")
                val at = parameters["at"]?.let(::instant)
                val messages = Messages.of(parameters["lang"])
                val error = ToolErrorRecorder()
                val arguments = shared.arguments(parameters, layout, messages, at)
                val result =
                    results.getOrPut("${shared.tool}:$arguments", ttlOf = { cacheSeconds(shared, parameters, at, it).seconds }) {
                        val first = withContext(error) { callTool(shared.tool, arguments) }
                        // a failed second call: the first result is drawn
                        first.takeIf { it.isError == true }
                            ?: shared.within(first)
                            ?: shared.retry(first, parameters, layout, arguments)?.let { retried -> callTool(shared.tool, retried).takeIf { it.isError != true } }
                            ?: first
                    }
                if (result.isError == true) {
                    return Drawn.Failed(toolError((result.content.firstOrNull() as? TextContent)?.text ?: "error", error), ambiguity(result), notFoundPlace(result))
                }
                shared.image(Drawing(result, parameters, layout, theme, messages, at ?: clock())) to result
            } catch (e: InvalidShareRequest) {
                return Drawn.Failed(Answer.text(HttpStatusCode.BadRequest, e.message ?: "invalid request", ERROR_CACHE_SECONDS))
            }
        return Drawn.Ready(image, cacheSeconds(shared, parameters, parameters["at"]?.let(::instant), result), result)
    }

    /**
     * How long the answer of a URL, and the result of its tool, are kept: an hour when the URL fixes the time of the data
     * ([at], or the local `time` in the time zone of the place of the [result]) out of the hours of the real time (a time to
     * come: until it enters them), a minute otherwise: the delays, cancellations and tracks of a time close to now change
     * within minutes. A train asked by its number runs at any hour of the day after the time of the URL: a minute until the
     * end of that day.
     */
    private fun cacheSeconds(shared: View, parameters: Parameters, at: Instant?, result: CallToolResult): Int {
        val fixed =
            at ?: localTime(parameters)?.takeIf { shared.localTime }?.atZone(zoneOf(shared.zone(result)) ?: ZoneOffset.UTC)?.toInstant()
        val now = clock()
        val before = if (parameters.text("train") != null) TRAIN_SEARCH else REAL_TIME_BEFORE
        if (fixed == null || fixed in now.minus(before)..now.plus(REAL_TIME_AFTER)) return NOW_CACHE_SECONDS
        if (fixed < now) return FIXED_CACHE_SECONDS
        // a time to come: kept until it enters the hours of the real time
        val untilRealTime = java.time.Duration.between(now, fixed.minus(REAL_TIME_AFTER)).seconds
        return untilRealTime.coerceIn(NOW_CACHE_SECONDS.toLong(), FIXED_CACHE_SECONDS.toLong()).toInt()
    }

    /**
     * The image (`png`) or text alternative (`txt`) of [view] for the URL [parameters], in the language of their `lang`
     * (English by default): only the URL chooses the image, the key of its cache (not Accept-Language).
     */
    suspend fun answer(view: String, extension: String, parameters: Parameters): Answer {
        val shared = views[view]
        if (shared == null || extension !in setOf("png", "txt") || (extension == "png" && shared.textOnly)) return Answer.text(HttpStatusCode.NotFound, "Not found")
        if (extension == "png" && resvg == null) return Answer.text(HttpStatusCode.ServiceUnavailable, "Images are not available on this server")
        val drawn = draw(shared, parameters)
        if (drawn is Drawn.Failed) {
            // the preview of a link to a place found several times or nowhere, as of names that cannot be drawn: the image of the site
            val unknownPlace = drawn.ambiguous != null || drawn.notFound != null
            if (extension == "png" && unknownPlace && parameters["layout"] == Layout.CARD.value) {
                return Answer(HttpStatusCode.Found, ContentType.Text.Plain, drawn.answer.body, ERROR_CACHE_SECONDS, location = SITE_PREVIEW)
            }
            return drawn.answer
        }
        val [image, cache] = (drawn as Drawn.Ready).let { it.image to it.cacheSeconds }
        if (extension == "txt") return Answer.text(HttpStatusCode.OK, image.altText(), cache)
        // the image is drawn here (DeparturesImage) to check its texts: on the render dispatcher, as its rasterizing
        withContext(renderDispatcher) { image.undrawableText() }?.let {
            // a link preview (og:image of the pages /v, which cannot know the names of the result): the image of the site
            // asked explicitly: the default layout keeps its error, which says to use the text alternative
            if (parameters["layout"] == Layout.CARD.value) {
                return Answer(HttpStatusCode.Found, ContentType.Text.Plain, "The images cannot draw \"$it\"".toByteArray(), cache, location = SITE_PREVIEW)
            }
            return Answer.text(
                HttpStatusCode.UnprocessableEntity,
                "The images cannot draw \"$it\" (only Latin, Greek and Cyrillic letters): use the text alternative (.txt)",
                cache,
            )
        }
        return rasterize(view, image)?.let { Answer(HttpStatusCode.OK, ContentType.Image.PNG, it, cache) }
            ?: Answer.text(HttpStatusCode.InternalServerError, "Rendering failed")
    }

    /**
     * The image of [view] for [parameters] (as for [answer]) and its text alternative, from a single call of the tool;
     * its text alternative only when it cannot be drawn, or without [withImage] (a reply asked without image: not drawn).
     */
    suspend fun attachment(view: String, parameters: Parameters, withImage: Boolean = true): Attachment {
        val shared = views[view] ?: return Attachment.Failure(HttpStatusCode.NotFound, "Not found")
        val drawn =
            when (val drawn = draw(shared, parameters)) {
                is Drawn.Failed -> return Attachment.Failure(drawn.answer.status, drawn.answer.text, drawn.ambiguous, drawn.notFound)
                is Drawn.Ready -> drawn
            }
        val image = drawn.image
        val text = image.altText()
        val zone = zoneOf(shared.zone(drawn.result))
        shared.unmatched(drawn.result)?.let { return Attachment.NoMatch(it, text, zone) }
        if (shared.empty(drawn.result)) return Attachment.Empty(text, zone)
        if (shared.textOnly) return Attachment.Text(text, zone, shared.link(drawn.result), shared.otherTrains(drawn.result), (image as? TextOnly)?.short, shared.trip(drawn.result))
        if (!withImage || resvg == null || withContext(renderDispatcher) { image.undrawableText() } != null) return Attachment.Text(text, zone)
        return rasterize(view, image)?.let { Attachment.Image(it, text, zone, image.altTextResults()) } ?: Attachment.Text(text, zone)
    }

    /** The place not found of the error [result], as written, from its `_meta` (see [NOT_FOUND_META]). */
    private fun notFoundPlace(result: CallToolResult): String? =
        ((result.meta?.get(NOT_FOUND_META) as? JsonObject)?.get("input") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The ambiguous place of the error [result], from its `_meta` (see [AMBIGUOUS_META]); null for another error. */
    private fun ambiguity(result: CallToolResult): Ambiguity? {
        val ambiguous = result.meta?.get(AMBIGUOUS_META) as? JsonObject ?: return null
        fun JsonObject.field(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val candidates =
            (ambiguous["candidates"] as? JsonArray).orEmpty().mapNotNull { candidate ->
                val fields = candidate as? JsonObject ?: return@mapNotNull null
                val name = fields.field("name") ?: return@mapNotNull null
                PlaceCandidate(name, fields.field("area"), fields.field("text") ?: name, fields.field("place") ?: name)
            }
        return Ambiguity(ambiguous.field("input") ?: return null, candidates).takeIf { candidates.isNotEmpty() }
    }

    /** The PNG of [image], rasterized on the render dispatcher; null when the rendering fails or without resvg. */
    private suspend fun rasterize(view: String, image: SharedImage): ByteArray? {
        val renderer = resvg ?: return null
        return try {
            withContext(renderDispatcher) { renderer.png(image.svg()) }
        } catch (e: RenderException) {
            logger.errorReported(e) { "Rendering of the $view image failed" }
            null
        }
    }

    /**
     * The answer of an error of the tool, from its kind (recorded by the tool, see [ToolErrorRecorder]): the request
     * (400) and the place (404) are cached a minute; MOTIS and the server (5xx) not at all, the next request may work.
     */
    private fun toolError(message: String, error: ToolErrorRecorder): Answer =
        when (error.kind.takeUnless { error.internal }) {
            ToolErrorKind.INVALID -> Answer.text(HttpStatusCode.BadRequest, message, ERROR_CACHE_SECONDS)
            ToolErrorKind.NOT_FOUND -> Answer.text(HttpStatusCode.NotFound, message, ERROR_CACHE_SECONDS)
            ToolErrorKind.UNAVAILABLE -> Answer.text(HttpStatusCode.ServiceUnavailable, message)
            ToolErrorKind.UPSTREAM -> Answer.text(HttpStatusCode.BadGateway, message)
            null -> Answer.text(HttpStatusCode.InternalServerError, message)
        }

    private suspend fun callTool(name: String, arguments: JsonObject): CallToolResult {
        val tool = tools.tools[name] ?: error("no tool $name")
        return tool.handler(DetachedConnection, CallToolRequest(CallToolRequestParams(name = name, arguments = arguments)))
    }

    /**
     * The local date-time of the `time` of the URL (without offset, e.g. 2026-12-24T18:00), read by the tool in the time
     * zone of the origin; null without `time`. A `time` with an offset is given as `at`.
     */
    private fun localTime(parameters: Parameters): LocalDateTime? =
        parameters.text("time")?.let {
            try {
                LocalDateTime.parse(it.replace(' ', 'T'))
            } catch (_: DateTimeParseException) {
                throw InvalidShareRequest("'time' must be a local ISO-8601 date-time, e.g. 2026-12-24T18:00 (else give 'at')")
            }
        }

    private fun instant(value: String): Instant =
        try {
            parseInstant(value)
        } catch (_: DateTimeParseException) {
            throw InvalidShareRequest("'at' must be an ISO-8601 instant, e.g. 2026-12-05T14:05:00Z")
        }

    companion object {
        /** Rows of a link preview: readable once shrunk to 640×360. */
        const val CARD_ROWS: Int = 5
        const val DEFAULT_FULL_ROWS: Int = 10
        const val MAX_FULL_ROWS: Int = 30

        /** Itineraries of a link preview, of a full image by default, and at most. */
        const val CARD_JOURNEY_ROWS: Int = 4
        const val DEFAULT_JOURNEY_ROWS: Int = 5
        const val MAX_JOURNEY_ROWS: Int = 10

        /** Departures asked to the tool for each row of an image: 90 at most ([MAX_FULL_ROWS]), the tool accepts 100. */
        private const val DEPARTURES_FETCHED_PER_ROW: Int = 3

        /**
         * Modes of the rows of the boards of the countries ([DeparturesImage.onBoard]): the trains, and the trams of
         * Île-de-France on the SNCF board.
         */
        private val TRAIN_MODES: List<String> = listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")

        /** Options of plan_journey kept in the image of a journey, as they change its itineraries. */
        val JOURNEY_OPTIONS: List<String> = listOf("until", "maxTransfers", "maxWalkMinutes", "walkingSpeed", "wheelchair", "transferMargin", "bike")

        /** Longest text argument (a stop name). */
        private const val MAX_TEXT: Int = 200

        /** Image of a time fixed out of the hours of the real time ([REAL_TIME_BEFORE], [REAL_TIME_AFTER]): cached an hour. */
        const val FIXED_CACHE_SECONDS: Int = 3600

        /**
         * Image of now, or of a time close to it: cached a minute, the time the Mastodon servers fetch the preview of a new
         * post, its real time changing within minutes.
         */
        const val NOW_CACHE_SECONDS: Int = 60

        /** Hours of the real time around now: a time fixed in them is cached as now ([NOW_CACHE_SECONDS]). */
        private val REAL_TIME_BEFORE: java.time.Duration = java.time.Duration.ofHours(1)
        private val REAL_TIME_AFTER: java.time.Duration = java.time.Duration.ofHours(3)

        /** How long after the time asked a train is searched by its number (see `findTrain`). */
        private val TRAIN_SEARCH: java.time.Duration = java.time.Duration.ofHours(24)

        /** Results of the tools kept by [results]. */
        private const val RESULTS_CACHE_SIZE: Int = 100

        private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        private const val ERROR_CACHE_SECONDS: Int = 60

        /** The image of the site, served with the web app: the preview of a result the images cannot draw. */
        const val SITE_PREVIEW: String = "/social-preview.png"

        private val json: Json = Json { ignoreUnknownKeys = true }

        /** Footer of the images of [config]: the name of the instance, and the source of the data. */
        fun of(tools: Server, resvg: Resvg?, config: MotisMcpConfig, sharedCache: SharedCache = NoSharedCache): SharedImages =
            SharedImages(
                tools,
                resvg,
                site = config.identity.title,
                source = sourceOf(config.baseUrl),
                sharedCache = sharedCache,
            )

        /** The source of the data of the images: Transitous, else the host of the MOTIS server at [baseUrl]. */
        internal fun sourceOf(baseUrl: String): String? =
            if (MotisMcpConfig.isTransitous(baseUrl)) "Transitous" else Regex("""^https?://([^/:]+)""").find(baseUrl)?.groupValues?.get(1)
    }
}

/**
 * The instant of an ISO-8601 date-time with its offset (`Z`, `+01:00`), with or without seconds; the + of an offset
 * written as is in a URL, decoded as a space, is read too.
 */
internal fun parseInstant(value: String): Instant = OffsetDateTime.parse(value.trim().replace(' ', '+')).toInstant()

/** The images of [images] at `/img/<view>.<png|txt>`, by GET and HEAD (allowed by CloudFront, and by link checkers). */
fun Application.sharedImages(images: SharedImages) {
    routing {
        route("$IMAGES_PATH/{file}") {
            get { respondImage(call, images, head = false) }
            head { respondImage(call, images, head = true) }
        }
    }
}

private suspend fun respondImage(call: ApplicationCall, images: SharedImages, head: Boolean) {
    val file = call.parameters["file"].orEmpty()
    val answer = images.answer(file.substringBeforeLast('.'), file.substringAfterLast('.', ""), call.request.queryParameters)
    call.response.header(HttpHeaders.CacheControl, answer.cacheSeconds?.let { "public, max-age=$it" } ?: "no-store")
    answer.location?.let { call.response.header(HttpHeaders.Location, it) }
    if (head) {
        // the headers of the GET, without its body
        call.respond(
            object : OutgoingContent.NoContent() {
                override val status: HttpStatusCode = answer.status
                override val contentType: ContentType = answer.contentType
                override val contentLength: Long = answer.body.size.toLong()
            },
        )
    } else {
        call.respondBytes(answer.body, answer.contentType, answer.status)
    }
}

/**
 * The connection of a tool called outside of an MCP session (the images): the tools of the server send nothing to the
 * client, a request to it is a bug.
 */
private object DetachedConnection : ClientConnection {
    override val sessionId: String = "detached"

    override suspend fun notification(notification: ServerNotification, relatedRequestId: RequestId?) {
        // nothing to send: no client
    }

    override suspend fun ping(request: PingRequest, options: RequestOptions?): EmptyResult = unsupported()

    override suspend fun createMessage(request: CreateMessageRequest, options: RequestOptions?): CreateMessageResult = unsupported()

    override suspend fun listRoots(request: ListRootsRequest, options: RequestOptions?): ListRootsResult = unsupported()

    override suspend fun createElicitation(
        message: String,
        requestedSchema: ElicitRequestParams.RequestedSchema,
        options: RequestOptions?,
    ): ElicitResult = unsupported()

    override suspend fun createElicitation(message: String, elicitationId: String, url: String, options: RequestOptions?): ElicitResult =
        unsupported()

    override suspend fun createElicitation(request: ElicitRequest, options: RequestOptions?): ElicitResult = unsupported()

    override suspend fun sendLoggingMessage(notification: LoggingMessageNotification) {
        // nothing to send: no client
    }

    override suspend fun sendResourceUpdated(notification: ResourceUpdatedNotification) {
        // nothing to send: no client
    }

    override suspend fun sendResourceListChanged() {
        // nothing to send: no client
    }

    override suspend fun sendToolListChanged() {
        // nothing to send: no client
    }

    override suspend fun sendPromptListChanged() {
        // nothing to send: no client
    }

    override suspend fun sendElicitationComplete(notification: ElicitationCompleteNotification) {
        // nothing to send: no client
    }

    private fun unsupported(): Nothing = throw UnsupportedOperationException("no client: tool called outside of an MCP session")
}
