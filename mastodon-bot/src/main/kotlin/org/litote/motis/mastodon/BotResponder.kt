package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.formUrlEncode
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mcp.dto.UnmatchedDto
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.tools.hhmm
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val logger: KLogger = KotlinLogging.logger {}

/** The image and its text alternative of a result (see [SharedImages.attachment]). */
fun interface Renderer {
    /** The attachment of [view] for [parameters]; its text alternative only without [image]. */
    suspend fun attachment(view: String, parameters: Parameters, image: Boolean): SharedImages.Attachment
}

/**
 * A reply of the bot: its [text] (without the mention of the author), and the image of the result with its text
 * alternative, if any; [textOnly], the reply without its image (the result as text), sent when the bot can post no more
 * images for a while.
 */
data class BotReply(val text: String, val image: ByteArray? = null, val altText: String? = null, val textOnly: String = text) {
    /** The reply without its image. */
    fun withoutImage(): BotReply = BotReply(textOnly)

    override fun equals(other: Any?): Boolean =
        other is BotReply && text == other.text && altText == other.altText && textOnly == other.textOnly && java.util.Arrays.equals(image, other.image)

    override fun hashCode(): Int = 31 * (31 * (31 * text.hashCode() + (altText?.hashCode() ?: 0)) + textOnly.hashCode()) + java.util.Arrays.hashCode(image)
}

/**
 * Answers a [BotQuery] with the image of its result, drawn by [renderer] as the images of the server (`/img`), its first
 * results as text (the next departures or arrivals, the first itineraries), and a link to its page (`/v`) on [publicUrl], as
 * embedded (`embed=1`: the view only, for a link opened from a post).
 *
 * @param zone Time zone of a time asked before its place is known: "today", and an hour without day already past. The
 * tools read the time in the time zone of the place: when it gives another date-time there, the result is asked again
 * with it.
 */
class BotResponder(
    private val renderer: Renderer,
    private val publicUrl: String?,
    private val zone: ZoneId,
    private val clock: () -> Instant = Instant::now,
) {
    /**
     * The reply to [query], in the language of [lexicon]; the image in [imageLanguage] (one of the 20 languages of the
     * images, more than those of the bot), else in the language of the lexicon; without [images], the result as text, its
     * image not drawn.
     */
    suspend fun reply(query: BotQuery, lexicon: Lexicon, imageLanguage: String? = null, images: Boolean = true): BotReply {
        val messages = lexicon.messages
        // the script of Chinese chosen by the lexicon (zh-TW: zh-Hant), lost in the language of the status alone
        val lang = imageLanguage?.substringBefore('-')?.lowercase()?.takeUnless { it == "zh" && lexicon.postLanguage == "zh" } ?: lexicon.language
        return when (query) {
            BotQuery.Help -> BotReply(help(lexicon))
            is BotQuery.Images -> BotReply(if (query.on) messages.imagesOn else messages.imagesOff)
            is BotQuery.Departures -> departures(query, lang, images, messages)
            is BotQuery.Journey -> journey(query, lang, images, messages).first
            is BotQuery.Train -> train(query, lang, images, messages)
        }
    }

    /**
     * The stops of the train of [query], found by its number at its station: titled by its number and terminus (the first
     * line of its text), the other trains of this number there in a line after them, the link of its trip.
     */
    private suspend fun train(query: BotQuery.Train, lang: String, images: Boolean, messages: Lexicon.Messages): BotReply {
        val stop = query.stop ?: return BotReply(messages.format(messages.trainUsage, "train" to query.number))
        val parameters =
            Parameters.build {
                append("train", query.number)
                append("stop", stop)
            }
        val notFound = messages.format(messages.trainNotFound, "train" to query.number.take(MAX_PLACE), "stop" to stop.take(MAX_PLACE))
        val others = { text: SharedImages.Attachment.Text ->
            text.otherTrains.takeIf { it.isNotEmpty() }?.let { others ->
                val zone = text.zone?.id
                messages.format(messages.otherTrains, "train" to query.number, "trains" to others.joinToString(", ") { "${hhmm(it.time, zone)} ${it.headsign}" })
            }
        }
        return replyOrFailure("trip", parameters, query.time, lang, images, messages, Texts(title = null, notFound = notFound, footer = others)).first
    }

    /** The departures (arrivals) of [query], of its line and through its place if any. */
    private suspend fun departures(query: BotQuery.Departures, lang: String, images: Boolean, messages: Lexicon.Messages): BotReply {
        val parameters =
            Parameters.build {
                append("stop", query.stop)
                if (query.arrivals) append("arriveBy", "true")
                // the lines of the whole station (its stops within 200 m): the metro is not always at the stop found
                query.line?.let {
                    append("station", "true")
                    append("lines", it)
                }
                query.via?.let { append("via", it) }
            }
        // "4 → Gare du Nord", "← Paris" for the arrivals coming from there
        val filter = listOfNotNull(query.line, query.via?.let { if (query.arrivals) "← $it" else "→ $it" }).joinToString(" ").ifEmpty { null }
        val title = messages.format(if (query.arrivals) messages.arrivals else messages.departures, "stop" to query.stop) + (filter?.let { " · $it" } ?: "")
        val (reply, failure) = replyOrFailure("departures", parameters, query.time, lang, images, messages, Texts(title, noMatch = { noMatch(it.unmatched, query, filter, messages) }))
        // not a stop, or an ambiguous one: perhaps two places of a journey ("paris nantes"), the reply when found
        val placeFailure = failure == HttpStatusCode.NotFound || failure == HttpStatusCode.BadRequest
        if (!placeFailure || query.journeys.isEmpty()) return reply
        return journey(BotQuery.Journey(query.journeys, query.time, query.arrivals), lang, images, messages).takeIf { it.second == null }?.first ?: reply
    }

    /** Nothing of the line or through the place of [query] ([filter]): the destinations (origins) and lines read instead. */
    private fun noMatch(names: UnmatchedDto, query: BotQuery.Departures, filter: String?, messages: Lexicon.Messages): String =
        listOfNotNull(
            messages.format(messages.noMatch, "filter" to (filter ?: ""), "stop" to query.stop),
            names.directions.takeIf { it.isNotEmpty() }?.let { messages.format(if (query.arrivals) messages.origins else messages.directions, "names" to it.joinToString(", ")) },
            names.lines.takeIf { it.isNotEmpty() }?.let { messages.format(messages.lines, "names" to it.joinToString(", ")) },
        ).joinToString("\n")

    /**
     * The journeys of the first route of [query] whose places are found, else the reply of the last one; and the status
     * of its failure, if any.
     */
    private suspend fun journey(query: BotQuery.Journey, lang: String, images: Boolean, messages: Lexicon.Messages): Pair<BotReply, HttpStatusCode?> {
        var last: Pair<BotReply, HttpStatusCode?>? = null
        for (route in query.routes) {
            val parameters =
                Parameters.build {
                    append("from", route.from)
                    append("to", route.to)
                    if (query.arriveBy) append("arriveBy", "true")
                }
            val title = messages.format(messages.journey, "from" to route.from, "to" to route.to)
            val result = replyOrFailure("journey", parameters, query.time, lang, images, messages, Texts(title))
            // a place not found: perhaps the cut of the text is wrong, the next one is tried
            if (result.second != HttpStatusCode.NotFound) return result
            last = result
        }
        return last ?: (BotReply(messages.help) to null)
    }

    /**
     * The texts of a reply besides its result: its [title] (null: the first line of the result), the message of what was
     * asked not found at the place found ([notFound]), a [footer] after a text result, and the reply when nothing matched
     * the filters of the request ([noMatch]).
     */
    private class Texts(
        val title: String?,
        val notFound: String? = null,
        val footer: (SharedImages.Attachment.Text) -> String? = { null },
        val noMatch: (SharedImages.Attachment.NoMatch) -> String = { it.text },
    )

    /** The reply, and the status of its failure, if any. */
    private suspend fun replyOrFailure(
        view: String,
        query: Parameters,
        time: QueryTime?,
        lang: String,
        images: Boolean,
        messages: Lexicon.Messages,
        texts: Texts,
    ): Pair<BotReply, HttpStatusCode?> {
        val title = texts.title
        val now = clock()
        val asked = localTime(time, now, zone)
        var parameters = withTime(query, asked)
        var attachment = renderer.attachment(view, imageParameters(parameters, lang), images)
        // the time asked, in the time zone of the place rather than the one of the bot: asked again when it differs
        val placeZone = attachment.zone
        if (time != null && placeZone != null && placeZone != zone) {
            val inPlace = localTime(time, now, placeZone)
            if (inPlace != asked) {
                parameters = withTime(query, inPlace)
                attachment = renderer.attachment(view, imageParameters(parameters, lang), images)
            }
        }
        fun link(parameters: Parameters) =
            publicUrl?.let { "${it.trimEnd('/')}/v/$view?" + Parameters.build { appendAll(parameters); append("lang", lang); append("embed", "1") }.formUrlEncode() }
        val link = link(parameters)
        return when (attachment) {
            // nothing of the line or through the place asked: what there is instead, and the link of the whole board
            is SharedImages.Attachment.NoMatch -> {
                val unfiltered = link(Parameters.build { parameters.forEach { name, values -> if (name !in FILTERS) appendAll(name, values) } })
                val budget = MAX_TEXT - (unfiltered?.let { LINK_LENGTH + 1 } ?: 0)
                BotReply(listOfNotNull(cut(texts.noMatch(attachment), budget), unfiltered).joinToString("\n")) to null
            }
            is SharedImages.Attachment.Image -> {
                val heading = title ?: attachment.text.lineSequence().first()
                BotReply(text(heading, link, firstResults(attachment.text, attachment.results)), attachment.png, attachment.text, text(heading, link, attachment.text)) to null
            }
            // the link of the result itself, when the request asked it otherwise (a train by its number: its trip)
            is SharedImages.Attachment.Text -> {
                val heading = title ?: attachment.text.lineSequence().first()
                val textLink = attachment.link?.let(::link) ?: link
                val footerText = texts.footer(attachment)
                // too long for a post: its shorter text if any (a trip from the station where it was asked)
                val result = attachment.short?.takeUnless { fits(heading, textLink, attachment.text, footerText) } ?: attachment.text
                BotReply(text(heading, textLink, result, footerText)) to null
            }
            is SharedImages.Attachment.Failure ->
                failure(attachment, messages, texts.notFound) to attachment.status
        }
    }

    /**
     * The reply to a failure, in the language of the reader: the error of the tool, written for a model in English,
     * only logged.
     */
    private fun failure(failure: SharedImages.Attachment.Failure, messages: Lexicon.Messages, notFoundMessage: String? = null): BotReply {
        val ambiguous = failure.ambiguous
        val notFound = failure.notFound
        return when {
            // the candidates by their name and area
            ambiguous != null -> BotReply(ambiguous(ambiguous, messages))
            notFound != null -> BotReply(messages.format(messages.notFound, "place" to notFound.take(MAX_PLACE)))
            // the place found, not what was asked there (a train by its number)
            notFoundMessage != null && failure.status == HttpStatusCode.NotFound -> BotReply(notFoundMessage)
            failure.status == HttpStatusCode.NotFound || failure.status == HttpStatusCode.BadRequest -> {
                logger.warn { "Request not answered (${failure.status.value}): ${failure.text}" }
                BotReply(messages.failed)
            }
            else -> BotReply(messages.error)
        }
    }

    /**
     * The heading and the first results of the text alternative [text] (its first rows: one per departure, per
     * itinerary), of its [results] rows of results at most.
     */
    private fun firstResults(text: String, results: Int): String = text.lines().take(1 + minOf(FIRST_RESULTS, results)).joinToString("\n")

    /** The candidates of an ambiguous place, cut to fit in a post. */
    private fun ambiguous(ambiguity: SharedImages.Ambiguity, messages: Lexicon.Messages): String {
        val head = messages.format(messages.ambiguous, "place" to ambiguity.input, "candidates" to "")
        return messages.format(messages.ambiguous, "place" to ambiguity.input, "candidates" to cut(ambiguity.candidates.joinToString("\n") { "- ${it.text}" }, MAX_TEXT - head.length))
    }

    /**
     * The title, the result as text (its first rows only with an image, cut to fit in a post), the [footer] after it if
     * any, and the link.
     */
    private fun text(title: String, link: String?, result: String? = null, footer: String? = null): String {
        val footerText = footer?.let(::footerText)
        val body = result?.let(::body)?.let { cut(it, budget(title, link, footerText)) }?.takeIf { it.isNotBlank() }
        return listOfNotNull(title, body, footerText, link).joinToString("\n")
    }

    /** True when the [result] fits in a post with its title, link and footer, without being cut (see [text]). */
    private fun fits(title: String, link: String?, result: String, footer: String?): Boolean =
        body(result).length <= budget(title, link, footer?.let(::footerText))

    /** The result as text without its heading: its first line, replaced by the title. */
    private fun body(result: String): String = result.lines().drop(1).joinToString("\n")

    private fun footerText(footer: String): String = cut(footer, MAX_TEXT / 2)

    /** The characters left for the result in a post, after the title, the link and the footer. */
    private fun budget(title: String, link: String?, footerText: String?): Int =
        MAX_TEXT - title.length - (link?.let { LINK_LENGTH + 2 } ?: 0) - (footerText?.let { it.length + 1 } ?: 0) - 2

    private fun cut(text: String, length: Int): String =
        if (text.length <= length) text else text.take(maxOf(0, length - 1)).substringBeforeLast('\n').ifEmpty { text.take(maxOf(0, length - 1)) } + "…"

    private fun withTime(parameters: Parameters, time: String?): Parameters =
        Parameters.build {
            appendAll(parameters)
            time?.let { append("time", it) }
        }

    private fun imageParameters(parameters: Parameters, lang: String): Parameters =
        Parameters.build {
            appendAll(parameters)
            append("layout", "full")
            append("lang", lang)
        }

    /**
     * The help of [lexicon], followed by the link of the page telling all the requests (`/v/bot`) in its language: the
     * help says the main ones only, in the characters of a post.
     */
    private fun help(lexicon: Lexicon): String =
        listOfNotNull(lexicon.messages.help, publicUrl?.let { "${it.trimEnd('/')}/v/bot?lang=${lexicon.language}" }).joinToString("\n")

    /** The local date-time of [time] in [zone] at [now], as the `time` of the URLs. */
    private fun localTime(time: QueryTime?, now: Instant, zone: ZoneId): String? =
        time?.resolve(LocalDateTime.ofInstant(now, zone))?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)?.take("yyyy-MM-ddTHH:mm".length)

    companion object {
        /** Characters of a post, less the mention of the author. */
        const val MAX_TEXT: Int = 420

        /** The results written in a post with an image: the next departures or arrivals, the first itineraries. */
        const val FIRST_RESULTS: Int = 3

        /** What Mastodon counts for a link, whatever its length. */
        const val LINK_LENGTH: Int = 23

        /** Characters of a place written in a reply. */
        private const val MAX_PLACE: Int = 100

        /** Parameters of the filters of departures, left out of the link of the whole board. */
        private val FILTERS: Set<String> = setOf("lines", "via", "station")
    }
}
