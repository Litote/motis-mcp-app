package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import org.litote.mastodon.ktor.sdk.api.client.MediaClient.CreateMediaV2Form
import org.litote.mastodon.ktor.sdk.api.client.MediaClient.CreateMediaV2FormFile
import org.litote.mastodon.ktor.sdk.api.model.MediaStatus
import org.litote.mastodon.ktor.sdk.api.model.Notification
import org.litote.mastodon.ktor.sdk.api.model.NotificationTypeEnum
import org.litote.mastodon.ktor.sdk.api.model.Status
import org.litote.mastodon.ktor.sdk.api.model.StatusVisibilityEnum
import org.litote.mastodon.ktor.sdk.api.model.TextStatus
import org.litote.mastodon.ktor.sdk.read.NotificationFilter
import org.litote.mastodon.ktor.sdk.read.ReadResult
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendResult
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryParser
import java.time.Clock
import java.time.Duration

private val logger = KotlinLogging.logger {}

/**
 * The bot of an account: answers each mention asking for departures or a journey with the image of its result, in
 * reply to the mention, with its visibility (a direct message stays direct).
 *
 * A mention is answered once, whether it comes from a push ([handleNotification]) or from the sweep ([sweep]): it is
 * taken in the [store] first. The other notifications, the mentions of bots (no loop between bots) and of the account
 * itself are ignored.
 *
 * Two limits:
 * - an account asking more than [limits].requestsPerHour is told so once, then ignored until the next hour: no one
 *   calls the tools (and the MOTIS server, a shared service) in a loop through the bot;
 * - beyond [limits].imagesPerWindow images in a window of 30 minutes, the replies are the result as text: the
 *   Mastodon servers limit the media uploads of an account (30 in 30 minutes by default), all its replies together.
 */
class MastodonBot(
    private val botId: String,
    private val reader: ReadSdk,
    private val sender: SendSdk,
    private val responder: BotResponder,
    private val store: BotStore,
    private val parser: QueryParser = QueryParser(),
    private val limits: Limits = Limits(),
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * @property requestsPerHour Answers to an account in an hour.
     * @property imagesPerWindow Images posted by the bot in [IMAGE_WINDOW], under the limit of its server.
     */
    data class Limits(val requestsPerHour: Int = REQUESTS_PER_HOUR, val imagesPerWindow: Int = IMAGES_PER_WINDOW) {
        init {
            require(requestsPerHour > 0 && imagesPerWindow >= 0) { "Invalid limits of the bot: $this" }
        }
    }

    /** What became of a notification. */
    sealed interface Outcome {
        data class Replied(val statusId: String?) : Outcome

        data class Ignored(val reason: String) : Outcome

        data class Failed(val message: String) : Outcome
    }

    /** The ID of the account of the bot, read once. */
    private var selfId: String? = null

    private suspend fun selfId(): String? =
        selfId ?: (reader.verifyCredentials() as? ReadResult.Success)?.value?.id?.also { selfId = it }

    /** Answers the notification [id], e.g. the one of a push. */
    suspend fun handleNotification(id: String): Outcome {
        if (!store.claim(claimKey(id), CLAIM_TTL)) return Outcome.Ignored("already handled")
        val notification =
            when (val result = reader.notification(id)) {
                is ReadResult.Success -> result.value
                is ReadResult.Failure -> {
                    store.release(claimKey(id))
                    return Outcome.Failed(result.errorMessage)
                }
            }
        return answer(notification)
    }

    /**
     * Answers the mentions received since the last sweep, that no push brought (a push lost, or the endpoint down);
     * the first sweep only notes the last mention, without answering the older ones.
     */
    suspend fun sweep(): List<Outcome> {
        val cursorKey = "cursor#$botId"
        val since = store.get(cursorKey)
        val mentions =
            when (val result = reader.notifications(NotificationFilter(sinceId = since, types = setOf(NotificationTypeEnum.MENTION)), limit = SWEEP_LIMIT)) {
                is ReadResult.Success -> result.value
                is ReadResult.Failure -> return listOf(Outcome.Failed(result.errorMessage))
            }
        // the newest first
        mentions.firstOrNull()?.let { store.put(cursorKey, it.id) }
        if (since == null) return emptyList()
        return mentions.asReversed().map { notification ->
            if (store.claim(claimKey(notification.id), CLAIM_TTL)) answer(notification) else Outcome.Ignored("already handled")
        }
    }

    private fun claimKey(notificationId: String) = "notif#$botId#$notificationId"

    private suspend fun answer(notification: Notification): Outcome {
        val status = notification.status
        val author = notification.account
        val ignored =
            when {
                notification.type != NotificationTypeEnum.MENTION -> "not a mention"
                status == null -> "no status"
                author.bot -> "a bot"
                author.id == selfId() -> "the bot itself"
                else -> null
            }
        if (ignored != null || status == null) return Outcome.Ignored(ignored ?: "no status")
        val lexicon = Lexicon.of(status.language) ?: Lexicon.default
        val hour = clock.instant().epochSecond / Duration.ofHours(1).seconds
        val count = store.increment("rate#$botId#${author.acct}#$hour", RATE_TTL)
        val outcome =
            when {
                count > limits.requestsPerHour + 1 -> return Outcome.Ignored("too many requests")
                count == limits.requestsPerHour + 1L -> send(status, BotReply(lexicon.messages.tooMany), lexicon)
                else -> {
                    val query = parser.parse(StatusText.of(status.content), status.language)
                    val reply =
                        try {
                            responder.reply(query, lexicon, status.language)
                        } catch (e: Exception) {
                            logger.error(e) { "Bot failure: reply to the mention ${status.id} of bot $botId" }
                            BotReply(lexicon.messages.error)
                        }
                    send(status, withinImageLimit(reply), lexicon)
                }
            }
        if (outcome is Outcome.Replied) {
            sender.dismissNotification(notification.id)
        } else {
            // tried again by the next sweep
            store.release(claimKey(notification.id))
        }
        return outcome
    }

    /** [reply], without its image when the bot posted [Limits.imagesPerWindow] in the current window already. */
    private suspend fun withinImageLimit(reply: BotReply): BotReply {
        if (reply.image == null) return reply
        val window = clock.instant().epochSecond / IMAGE_WINDOW.seconds
        val images = store.increment("media#$botId#$window", IMAGE_WINDOW.multipliedBy(2))
        return if (images > limits.imagesPerWindow) reply.withoutImage().also { logger.info { "Bot $botId: image limit reached, text only" } } else reply
    }

    /** Replies [reply] to [status], with the mention of its author. */
    private suspend fun send(status: Status, reply: BotReply, lexicon: Lexicon): Outcome {
        val text = "@${status.account.acct} ${reply.text}"
        val visibility =
            when (status.visibility) {
                StatusVisibilityEnum.DIRECT -> StatusVisibilityEnum.DIRECT
                StatusVisibilityEnum.PRIVATE -> StatusVisibilityEnum.PRIVATE
                else -> StatusVisibilityEnum.UNLISTED
            }
        val image = reply.image
        val result =
            if (image == null) {
                sender.sendText(TextStatus(status = text, inReplyToId = status.id, visibility = visibility, language = lexicon.language))
            } else {
                sender.sendMedia(
                    MediaStatus(status = text, mediaIds = emptyList(), inReplyToId = status.id, visibility = visibility, language = lexicon.language),
                    listOf(
                        CreateMediaV2Form(
                            file = CreateMediaV2FormFile(bytes = image, contentType = ContentType.Image.PNG, filename = "errance.png"),
                            description = reply.altText?.take(MAX_ALT_TEXT),
                        ),
                    ),
                )
            }
        return when (result) {
            is SendResult.Success -> Outcome.Replied((result.status as? Status)?.id)
            is SendResult.Simulated -> Outcome.Replied(null)
            is SendResult.PostFailure -> Outcome.Failed(result.errorMessage)
            is SendResult.UploadFailure -> Outcome.Failed(result.errorMessage)
            is SendResult.MediaProcessingFailure -> Outcome.Failed(result.errorMessage)
        }
    }

    companion object {
        /** Answers to an account in an hour, by default. */
        const val REQUESTS_PER_HOUR = 5

        /** Images in [IMAGE_WINDOW], by default: under the 30 media uploads in 30 minutes of a Mastodon server. */
        const val IMAGES_PER_WINDOW = 25

        val IMAGE_WINDOW: Duration = Duration.ofMinutes(30)

        /** Mentions read by a sweep: the most the API returns. */
        private const val SWEEP_LIMIT = 40

        /** The text alternative of a media, at most: the limit of the Mastodon servers before 4.4. */
        private const val MAX_ALT_TEXT = 1500

        private val CLAIM_TTL: Duration = Duration.ofDays(7)
        private val RATE_TTL: Duration = Duration.ofHours(2)
    }
}
