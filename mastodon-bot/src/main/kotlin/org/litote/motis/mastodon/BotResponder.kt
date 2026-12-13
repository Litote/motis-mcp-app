package org.litote.motis.mastodon

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.formUrlEncode
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mcp.render.SharedImages
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The image and its text alternative of a result (see [SharedImages.attachment]). */
fun interface Renderer {
    suspend fun attachment(view: String, parameters: Parameters): SharedImages.Attachment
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
 * Answers a [BotQuery] with the image of its result, drawn by [renderer] as the images of the server (`/img`), and a
 * link to its page (`/v`) on [publicUrl].
 *
 * @param zone Time zone of "today" and of an hour without day, for the date of the query (the tools read the hour in
 * the time zone of the place).
 */
class BotResponder(
    private val renderer: Renderer,
    private val publicUrl: String?,
    private val zone: ZoneId,
    private val clock: () -> Instant = Instant::now,
) {
    /**
     * The reply to [query], in the language of [lexicon]; the image in [imageLanguage] (one of the 20 languages of the
     * images, more than those of the bot), else in the language of the lexicon.
     */
    suspend fun reply(query: BotQuery, lexicon: Lexicon, imageLanguage: String? = null): BotReply {
        val messages = lexicon.messages
        val lang = imageLanguage?.substringBefore('-')?.lowercase() ?: lexicon.language
        return when (query) {
            BotQuery.Help -> BotReply(messages.help)
            is BotQuery.Departures -> {
                val parameters =
                    Parameters.build {
                        append("stop", query.stop)
                        localTime(query.time)?.let { append("time", it) }
                        if (query.arrivals) append("arriveBy", "true")
                    }
                val title = messages.format(if (query.arrivals) messages.arrivals else messages.departures, "stop" to query.stop)
                reply("departures", parameters, lang, title, messages)
            }
            is BotQuery.Journey -> {
                var last: BotReply? = null
                for (route in query.routes) {
                    val parameters =
                        Parameters.build {
                            append("from", route.from)
                            append("to", route.to)
                            localTime(query.time)?.let { append("time", it) }
                            if (query.arriveBy) append("arriveBy", "true")
                        }
                    val title = messages.format(messages.journey, "from" to route.from, "to" to route.to)
                    val (reply, notFound) = replyOrNotFound("journey", parameters, lang, title, messages)
                    // a place not found: perhaps the cut of the text is wrong, the next one is tried
                    if (!notFound) return reply
                    last = reply
                }
                last ?: BotReply(messages.help)
            }
        }
    }

    private suspend fun reply(view: String, parameters: Parameters, lang: String, title: String, messages: Lexicon.Messages): BotReply =
        replyOrNotFound(view, parameters, lang, title, messages).first

    /** The reply, and whether a place was not found. */
    private suspend fun replyOrNotFound(
        view: String,
        parameters: Parameters,
        lang: String,
        title: String,
        messages: Lexicon.Messages,
    ): Pair<BotReply, Boolean> {
        val imageParameters =
            Parameters.build {
                appendAll(parameters)
                append("layout", "full")
                append("lang", lang)
            }
        val link = publicUrl?.let { "${it.trimEnd('/')}/v/$view?" + Parameters.build { appendAll(parameters); append("lang", lang) }.formUrlEncode() }
        return when (val attachment = renderer.attachment(view, imageParameters)) {
            is SharedImages.Attachment.Image -> BotReply(text(title, link), attachment.png, attachment.text, text(title, link, attachment.text)) to false
            is SharedImages.Attachment.Text -> BotReply(text(title, link, attachment.text)) to false
            is SharedImages.Attachment.Failure ->
                when (attachment.status) {
                    HttpStatusCode.NotFound, HttpStatusCode.BadRequest ->
                        BotReply(messages.format(messages.notFound, "message" to attachment.text.take(MAX_ERROR))) to (attachment.status == HttpStatusCode.NotFound)
                    else -> BotReply(messages.error) to false
                }
        }
    }

    /** The title, the result as text when there is no image (cut to fit in a post), and the link. */
    private fun text(title: String, link: String?, result: String? = null): String {
        val budget = MAX_TEXT - title.length - (link?.let { LINK_LENGTH + 2 } ?: 0) - 2
        val body = result?.lines()?.drop(1)?.joinToString("\n")?.let { cut(it, budget) }?.takeIf { it.isNotBlank() }
        return listOfNotNull(title, body, link).joinToString("\n")
    }

    private fun cut(text: String, length: Int): String =
        if (text.length <= length) text else text.take(maxOf(0, length - 1)).substringBeforeLast('\n').ifEmpty { text.take(maxOf(0, length - 1)) } + "…"

    /** The local date-time of [time] (in the time zone of the bot), as the `time` of the URLs. */
    private fun localTime(time: QueryTime?): String? =
        time?.resolve(LocalDateTime.ofInstant(clock(), zone))?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)?.take("yyyy-MM-ddTHH:mm".length)

    companion object {
        /** Characters of a post, less the mention of the author. */
        const val MAX_TEXT = 420

        /** What Mastodon counts for a link, whatever its length. */
        private const val LINK_LENGTH = 23

        private const val MAX_ERROR = 200
    }
}
