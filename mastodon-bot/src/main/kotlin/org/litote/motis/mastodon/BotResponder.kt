package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.formUrlEncode
import kotlinx.coroutines.withContext
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.dto.UnmatchedDto
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.tools.UnloggedArguments
import org.litote.motis.mcp.tools.hhmm
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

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

    /**
     * The time zone of the place of the result, when there is one: null for a request not answered (a place not found, the
     * server not answering); not compared.
     */
    var answeredIn: ZoneId? = null
        private set

    /** This reply, telling a result of a place in [zone]. */
    fun answeredIn(zone: ZoneId): BotReply = apply { answeredIn = zone }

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
     * image not drawn; [request], the text of the request as written, told in the reply to a failure of the bot (else what
     * the bot read).
     */
    suspend fun reply(query: BotQuery, lexicon: Lexicon, imageLanguage: String? = null, images: Boolean = true, request: String? = null): BotReply {
        val messages = lexicon.messages
        val context = context(query, lexicon, imageLanguage, images, request)
        return when (query) {
            BotQuery.Help -> BotReply(help(lexicon))
            is BotQuery.Images -> BotReply(if (query.on) messages.imagesOn else messages.imagesOff)
            is BotQuery.UnknownTime -> BotReply(messages.format(messages.unknownTime, "time" to query.text))
            is BotQuery.Departures -> departures(query, context)
            is BotQuery.Journey -> journey(query, context).first
            is BotQuery.Train -> train(query, context)
            // answered by AlertCommands where the alerts are offered
            is BotQuery.Follow, is BotQuery.Recurring, is BotQuery.Stop, BotQuery.Alerts -> BotReply(lexicon.alerts.unavailable)
        }
    }

    private fun context(query: BotQuery, lexicon: Lexicon, imageLanguage: String?, images: Boolean, request: String?): Context {
        // the script of Chinese chosen by the lexicon (zh-TW: zh-Hant), lost in the language of the status alone
        val lang = imageLanguage?.substringBefore('-')?.lowercase()?.takeUnless { it == "zh" && lexicon.postLanguage == "zh" } ?: lexicon.language
        return Context(lang, images, lexicon.messages, errorReply(request ?: asked(query), lexicon.messages), helpLink(lexicon))
    }

    /** A train asked by its number: its [trip], else the [reply] telling why it was not found. */
    class TrainAnswer(val trip: TripResult?, val reply: BotReply?)

    /** The train of [query], asked as `/train` does (its station given), [request] being the text of the request as written. */
    suspend fun findTrain(query: BotQuery.Train, lexicon: Lexicon, request: String): TrainAnswer {
        val context = context(query, lexicon, null, images = false, request)
        val asked = ask("trip", trainParameters(query), query.time, context, wholeDay(query))
        val trip = (asked.attachment as? SharedImages.Attachment.Text)?.trip
        return if (trip != null) TrainAnswer(trip, null) else TrainAnswer(null, written("trip", asked, context, trainTexts(query, context)).first)
    }

    /** The link of the page of the trip [tripId], null without a public URL. */
    fun tripLink(tripId: String, lexicon: Lexicon): String? = link("trip", Parameters.build { append("tripId", tripId) }, lexicon.language)

    /**
     * What a reply is written with: the [lang] of its image and its link, [images] or not, its [messages], its reply to a
     * failure of the bot ([error]) and the link of the help page ending the reply to a request not answered ([helpLink]).
     */
    private class Context(val lang: String, val images: Boolean, val messages: Lexicon.Messages, val error: BotReply, val helpLink: String?)

    /** What the bot read of [query], for the reply to its failure without the text of the request. */
    private fun asked(query: BotQuery): String =
        when (query) {
            is BotQuery.Departures -> query.stop
            is BotQuery.Journey -> query.routes.firstOrNull()?.let { "${it.from} → ${it.to}" }.orEmpty()
            is BotQuery.Train -> listOfNotNull("/train", query.number, query.stop).joinToString(" ")
            is BotQuery.Images, is BotQuery.UnknownTime, is BotQuery.Follow, is BotQuery.Recurring, is BotQuery.Stop, BotQuery.Alerts, BotQuery.Help -> ""
        }

    /**
     * The time of [time] in a reply ("demain (17/12) à partir de 8h00"): its day and hour as resolved for the request (in
     * the time zone of the bot), leaving from it, or arriving by it with [arriveBy]; "from now" without time.
     */
    private fun whenText(time: QueryTime?, arriveBy: Boolean, messages: Lexicon.Messages): String {
        if (time == null) return messages.fromNow
        val now = LocalDateTime.ofInstant(clock(), zone)
        val asked = time.resolve(now)
        val date = asked.format(DateTimeFormatter.ofPattern(messages.dateFormat))
        val day =
            when (ChronoUnit.DAYS.between(now.toLocalDate(), asked.toLocalDate())) {
                0L -> messages.today
                1L -> messages.format(messages.tomorrow, "date" to date)
                else -> messages.format(messages.onDate, "date" to date)
            }
        val hour = messages.format(if (arriveBy) messages.byTime else messages.fromTime, "time" to asked.format(DateTimeFormatter.ofPattern(messages.timeFormat)))
        return messages.format(messages.whenAt, "day" to day, "time" to hour)
    }

    /** The reply to a request not answered: [failed], then how to write it otherwise, and the link of the help page. */
    private fun failedReply(failed: String, context: Context): String = listOfNotNull(failed, context.messages.rephrase, context.helpLink).joinToString("\n")

    /**
     * The stops of the train of [query], found by its number at its station: titled by its number and terminus (the first
     * line of its text), the other trains of this number there in a line after them, the link of its trip.
     */
    private suspend fun train(query: BotQuery.Train, context: Context): BotReply {
        val messages = context.messages
        if (query.stop == null) return BotReply(messages.format(messages.trainUsage, "train" to query.number))
        return replyOrFailure("trip", trainParameters(query), query.time, context, trainTexts(query, context), wholeDay(query)).first
    }

    /**
     * Whether the train of [query] is any one of the day asked, rather than the closest to the hour of now: its number, as
     * it runs once a day; not a mission code nor a line (`RE1`, `S11`), those of many trains.
     */
    private fun wholeDay(query: BotQuery.Train): Boolean {
        val digits = query.number.count(Char::isDigit)
        val runsOnce = digits > 0 && (digits == query.number.length || digits >= TRAIN_DIGITS)
        return query.time != null && query.time.time == null && runsOnce
    }

    private fun trainParameters(query: BotQuery.Train): Parameters =
        Parameters.build {
            append("train", query.number)
            query.stop?.let { append("stop", it) }
        }

    private fun trainTexts(query: BotQuery.Train, context: Context): Texts {
        val messages = context.messages
        val stop = query.stop.orEmpty()
        val notFound = messages.format(messages.trainNotFound, "train" to query.number.take(MAX_PLACE), "stop" to stop.take(MAX_PLACE))
        val others = { text: SharedImages.Attachment.Text ->
            text.otherTrains.takeIf { it.isNotEmpty() }?.let { others ->
                val zone = text.zone?.id
                messages.format(messages.otherTrains, "train" to query.number, "trains" to others.joinToString(", ") { "${hhmm(it.time, zone)} ${it.headsign}" })
            }
        }
        return Texts(title = null, failed = messages.failed, notFound = notFound, footer = others)
    }

    /** The departures (arrivals) of [query], of its line and through its place if any. */
    private suspend fun departures(query: BotQuery.Departures, context: Context): BotReply {
        val messages = context.messages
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
        val asked = whenText(query.time, arriveBy = false, messages)
        val texts =
            Texts(
                title,
                failed = failedReply(messages.format(if (query.arrivals) messages.failedArrivals else messages.failedDepartures, "stop" to query.stop.take(MAX_PLACE), "when" to asked), context),
                empty = messages.format(if (query.arrivals) messages.noArrivals else messages.noDepartures, "stop" to query.stop.take(MAX_PLACE), "when" to asked),
                noMatch = { noMatch(it.unmatched, query, filter, messages) },
            )
        val [reply, failure] = replyOrFailure("departures", parameters, query.time, context, texts)
        // not a stop, or an ambiguous one: perhaps two places of a journey ("paris nantes"), the reply when found
        val placeFailure = failure == HttpStatusCode.NotFound || failure == HttpStatusCode.BadRequest
        if (!placeFailure || query.journeys.isEmpty()) return reply
        return journey(BotQuery.Journey(query.journeys, query.time, query.arrivals), context).takeIf { it.second == null }?.first ?: reply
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
    private suspend fun journey(query: BotQuery.Journey, context: Context): Pair<BotReply, HttpStatusCode?> {
        val messages = context.messages
        val asked = whenText(query.time, query.arriveBy, messages)
        var last: Pair<BotReply, HttpStatusCode?>? = null
        for (route in query.routes) {
            val parameters =
                Parameters.build {
                    append("from", route.from)
                    append("to", route.to)
                    if (query.arriveBy) append("arriveBy", "true")
                }
            val title = messages.format(messages.journey, "from" to route.from, "to" to route.to)
            val places = arrayOf("from" to route.from.take(MAX_PLACE), "to" to route.to.take(MAX_PLACE), "when" to asked)
            val texts = Texts(title, failed = failedReply(messages.format(messages.failedJourney, *places), context), empty = messages.format(messages.noJourney, *places))
            val result = replyOrFailure("journey", parameters, query.time, context, texts)
            // a place not found: perhaps the cut of the text is wrong, the next one is tried
            if (result.second != HttpStatusCode.NotFound) return result
            last = result
        }
        return last ?: (BotReply(messages.help) to null)
    }

    /**
     * The texts of a reply besides its result: its [title] (null: the first line of the result), the reply to a request the
     * tools could not answer ([failed]), the one to a result holding nothing ([empty], else its text alternative), the
     * message of what was asked not found at the place found ([notFound]), a [footer] after a text result, and the reply
     * when nothing matched the filters of the request ([noMatch]).
     */
    private class Texts(
        val title: String?,
        val failed: String,
        val empty: String? = null,
        val notFound: String? = null,
        val footer: (SharedImages.Attachment.Text) -> String? = { null },
        val noMatch: (SharedImages.Attachment.NoMatch) -> String = { it.text },
    )

    /** The reply, and the status of its failure, if any. */
    private suspend fun replyOrFailure(
        view: String,
        query: Parameters,
        time: QueryTime?,
        context: Context,
        texts: Texts,
        wholeDay: Boolean = false,
    ): Pair<BotReply, HttpStatusCode?> {
        val asked = ask(view, query, time, context, wholeDay)
        val result = written(view, asked, context, texts)
        if (asked.attachment !is SharedImages.Attachment.Failure) result.first.answeredIn(asked.attachment.zone ?: zone)
        return result
    }

    /** What the tools answered: the [attachment], asked with these [parameters]. */
    private class Asked(val attachment: SharedImages.Attachment, val parameters: Parameters)

    /** The result of [view] for [query], at [time] read in the time zone of its place, or in its [wholeDay]. */
    private suspend fun ask(view: String, query: Parameters, time: QueryTime?, context: Context, wholeDay: Boolean = false): Asked {
        val lang = context.lang
        val images = context.images
        val now = clock()
        suspend fun attachment(parameters: Parameters) =
            withContext(UnloggedArguments()) { renderer.attachment(view, imageParameters(parameters, lang), images) }
        val asked = localTime(time, now, zone, wholeDay)
        var parameters = withTime(query, asked)
        var attachment = attachment(parameters)
        // the time asked, in the time zone of the place rather than the one of the bot: asked again when it differs
        val placeZone = attachment.zone
        if (time != null && placeZone != null && placeZone != zone) {
            val inPlace = localTime(time, now, placeZone, wholeDay)
            if (inPlace != asked) {
                parameters = withTime(query, inPlace)
                attachment = attachment(parameters)
            }
        }
        return Asked(attachment, parameters)
    }

    /** The link of the page of [view] for [parameters], as embedded, null without a public URL. */
    private fun link(view: String, parameters: Parameters, lang: String): String? =
        publicUrl?.let { "${it.trimEnd('/')}/v/$view?" + Parameters.build { appendAll(parameters); append("lang", lang); append("embed", "1") }.formUrlEncode() }

    /** The reply telling [asked], and the status of its failure, if any. */
    private fun written(view: String, asked: Asked, context: Context, texts: Texts): Pair<BotReply, HttpStatusCode?> {
        val title = texts.title
        val attachment = asked.attachment
        val parameters = asked.parameters
        fun link(parameters: Parameters) = link(view, parameters, context.lang)
        val link = link(parameters)
        return when (attachment) {
            // nothing of the line or through the place asked: what there is instead, and the link of the whole board
            is SharedImages.Attachment.NoMatch -> {
                val unfiltered = link(Parameters.build { parameters.forEach { name, values -> if (name !in FILTERS) appendAll(name, values) } })
                val budget = MAX_TEXT - (unfiltered?.let { LINK_LENGTH + 1 } ?: 0)
                BotReply(listOfNotNull(cut(texts.noMatch(attachment), budget), unfiltered).joinToString("\n")) to null
            }
            // nothing at the time asked: told as such, with the link of the page, to look at another time
            is SharedImages.Attachment.Empty -> BotReply(listOfNotNull(texts.empty ?: attachment.text, link).joinToString("\n")) to null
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
                failure(attachment, context, texts) to attachment.status
        }
    }

    /**
     * The reply to a failure, in the language of the reader: the error of the tool, written for a model in English,
     * only logged. A request refused (by the tool, or by the server of the timetables) tells what the bot read of it, to
     * write it otherwise; the server not answering, to try again later; a failure of the server, the bot's own.
     */
    private fun failure(failure: SharedImages.Attachment.Failure, context: Context, texts: Texts): BotReply {
        val messages = context.messages
        val ambiguous = failure.ambiguous
        val notFound = failure.notFound
        val notFoundMessage = texts.notFound
        return when {
            // the candidates by their name and area
            ambiguous != null -> BotReply(ambiguous(ambiguous, messages))
            notFound != null -> BotReply(messages.format(messages.notFound, "place" to notFound.take(MAX_PLACE)))
            // the place found, not what was asked there (a train by its number)
            notFoundMessage != null && failure.status == HttpStatusCode.NotFound -> BotReply(notFoundMessage)
            failure.status in REFUSED -> {
                logger.warn { "Request not answered (${failure.status.value}): ${failure.text}" }
                BotReply(texts.failed)
            }
            failure.status == HttpStatusCode.ServiceUnavailable -> BotReply(messages.unavailable)
            else -> {
                logger.error { "Request failed (${failure.status.value}): ${failure.text}" }
                context.error
            }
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
    private fun help(lexicon: Lexicon): String = listOfNotNull(lexicon.messages.help, helpLink(lexicon)).joinToString("\n")

    /** The link of the page telling all the requests (`/v/bot`), in the language of [lexicon]. */
    private fun helpLink(lexicon: Lexicon): String? = publicUrl?.let { "${it.trimEnd('/')}/v/bot?lang=${lexicon.language}" }

    /** The local date-time of [time] in [zone] at [now], as the `time` of the URLs: that finding the trains of its [wholeDay]. */
    private fun localTime(time: QueryTime?, now: Instant, zone: ZoneId, wholeDay: Boolean): String? =
        time
            ?.resolve(LocalDateTime.ofInstant(now, zone))
            ?.let { if (wholeDay) LocalDateTime.of(it.toLocalDate(), WHOLE_DAY) else it }
            ?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            ?.take("yyyy-MM-ddTHH:mm".length)

    companion object {
        /**
         * The reply to a failure of the bot answering [request] (as written), in the language of [messages]: the request on
         * one line, cut.
         */
        fun errorReply(request: String, messages: Lexicon.Messages): BotReply =
            BotReply(messages.format(messages.error, "request" to request.lines().map(String::trim).filter(String::isNotEmpty).joinToString(" ").take(MAX_PLACE)))

        /**
         * The statuses of a request refused: invalid (400, e.g. a day out of the timetables), something asked not found
         * (404), or refused by the server of the timetables (502, its error).
         */
        private val REFUSED: Set<HttpStatusCode> = setOf(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.BadGateway)

        /** The hour whose search of a train, from 2 hours before it to 24 after it, starts with the day. */
        private val WHOLE_DAY: LocalTime = LocalTime.of(2, 0)

        /** The digits from which letters and digits are a train (`ICE597`), a line (`RE10`) having fewer. */
        private const val TRAIN_DIGITS: Int = 3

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
