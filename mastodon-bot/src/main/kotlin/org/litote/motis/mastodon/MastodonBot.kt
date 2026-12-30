package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import kotlinx.coroutines.CancellationException
import org.litote.mastodon.ktor.sdk.api.client.MediaClient.CreateMediaV2Form
import org.litote.mastodon.ktor.sdk.api.client.MediaClient.CreateMediaV2FormFile
import org.litote.mastodon.ktor.sdk.api.client.StatusesClient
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
import org.litote.motis.mastodon.alerts.AlertCommands
import org.litote.motis.mastodon.alerts.AlertRequest
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryParser
import org.litote.motis.mcp.reports.errorReported
import java.time.Clock
import java.time.Duration
import java.time.Instant

private val logger: KLogger = KotlinLogging.logger {}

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
 *
 * The result is replied as text by default, its image not drawn; with its image to a mention ending with `,I`, and to the
 * accounts that asked it with `/image` (kept a year from their last `/image`, until their `/texte`) unless their mention
 * ends with `,T`.
 *
 * Only the text after the mention of the bot is read, when there is one: what comes before it is the message of the
 * author (`En train d'arriver @errance départs Gare de Lyon`), see [StatusText].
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
    /** Told each mention answered ([BotLifecycle.active]). */
    private val replied: suspend () -> Unit = {},
    /** The alerts the accounts can ask, null where they are not offered: told so. */
    private val alerts: AlertCommands? = null,
) {
    /**
     * @property requestsPerHour Answers to an account in an hour.
     * @property imagesPerWindow Images posted by the bot in [IMAGE_WINDOW], under the limit of its server.
     * @property shared Answers in an hour of all the bots sharing it (those installed in self-service), the MOTIS
     *   server being a shared service: beyond, their mentions are ignored until the next hour.
     */
    data class Limits(
        val requestsPerHour: Int = REQUESTS_PER_HOUR,
        val imagesPerWindow: Int = IMAGES_PER_WINDOW,
        val shared: Shared? = null,
    ) {
        init {
            require(requestsPerHour > 0 && imagesPerWindow >= 0) { "Invalid limits of the bot: $this" }
        }
    }

    /** At most [perHour] answers an hour for all the bots counted under [name]. */
    data class Shared(val name: String, val perHour: Int) {
        init {
            require(perHour > 0) { "Invalid shared limit of the bots: $this" }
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
        return answerClaimed(notification)
    }

    /**
     * Answers the mentions that no push answered (a push lost, a reply that failed, the endpoint down): the mentions not
     * dismissed yet, as each mention is dismissed once handled, and kept when its reply failed. A mention older than
     * [MAX_AGE] is dismissed without answer: its "now" is gone, and the first sweep does not answer the mentions received
     * before the bot.
     */
    suspend fun sweep(): List<Outcome> {
        val mentions =
            when (val result = pendingMentions()) {
                is ReadResult.Success -> result.value
                is ReadResult.Failure -> return listOf(Outcome.Failed(result.errorMessage))
            }
        val oldest = clock.instant().minus(MAX_AGE)
        // the oldest first
        return mentions.asReversed().map { notification ->
            when {
                createdAt(notification)?.isBefore(oldest) == true -> {
                    dismiss(notification.id)
                    Outcome.Ignored("too old")
                }
                store.claim(claimKey(notification.id), CLAIM_TTL) -> answerClaimed(notification)
                // being answered by a push
                else -> Outcome.Ignored("already handled")
            }
        }
    }

    /** The mentions not dismissed, the newest first: [SWEEP_PAGES] pages at most. */
    private suspend fun pendingMentions(): ReadResult<List<Notification>> {
        val mentions = mutableListOf<Notification>()
        var maxId: String? = null
        repeat(SWEEP_PAGES) {
            val page =
                when (val result = reader.notifications(NotificationFilter(maxId = maxId, types = setOf(NotificationTypeEnum.MENTION)), limit = SWEEP_LIMIT)) {
                    is ReadResult.Success -> result.value
                    is ReadResult.Failure -> return if (mentions.isEmpty()) result else ReadResult.Success(mentions)
                }
            mentions += page
            if (page.size < SWEEP_LIMIT) return ReadResult.Success(mentions)
            maxId = page.last().id
        }
        return ReadResult.Success(mentions)
    }

    private fun createdAt(notification: Notification): Instant? = runCatching { Instant.parse(notification.createdAt) }.getOrNull()

    private fun claimKey(notificationId: String) = "notif#$botId#$notificationId"

    /**
     * Answers [notification], taken in the [store]: dismissed once handled (replied, or ignored for good), given back
     * when its reply failed, for the next sweep, whatever the failure (an exception included).
     */
    private suspend fun answerClaimed(notification: Notification): Outcome {
        val outcome =
            try {
                answer(notification)
            } catch (e: CancellationException) {
                store.release(claimKey(notification.id))
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: answer to the notification ${notification.id} of bot $botId" }
                Outcome.Failed(e.message ?: e.toString())
            }
        if (outcome is Outcome.Failed) {
            // tried again by the next sweep: the notification is not dismissed
            store.release(claimKey(notification.id))
        } else {
            dismiss(notification.id)
        }
        return outcome
    }

    /** Dismisses [notificationId]: a failure only makes the next sweep see it again (already handled, or too old). */
    private suspend fun dismiss(notificationId: String) {
        try {
            sender.dismissNotification(notificationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "Bot $botId: notification $notificationId not dismissed: $e" }
        }
    }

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
        val shared = limits.shared
        val sharedKey = shared?.let { "rate#shared#${it.name}#$hour" }
        if (shared != null && sharedKey != null && store.increment(sharedKey, RATE_TTL) > shared.perHour) {
            store.increment(sharedKey, RATE_TTL, -1)
            logger.info { "Bot $botId: shared limit of ${shared.perHour} answers an hour reached, mention ${status.id} ignored" }
            return Outcome.Ignored("shared limit")
        }
        val rateKey = "rate#$botId#${author.acct}#$hour"
        val count = store.increment(rateKey, RATE_TTL)
        val outcome =
            try {
                reply(status, author.acct, lexicon, count)
            } catch (e: Exception) {
                store.increment(rateKey, RATE_TTL, -1)
                sharedKey?.let { store.increment(it, RATE_TTL, -1) }
                throw e
            }
        // a reply not posted is tried again by the sweep: counted then, not twice
        if (outcome is Outcome.Failed) {
            store.increment(rateKey, RATE_TTL, -1)
            sharedKey?.let { store.increment(it, RATE_TTL, -1) }
        } else if (outcome is Outcome.Replied) {
            replied()
        }
        return outcome
    }

    /** The account of the bot as [status] mentions it, null when not found (the whole status is then read). */
    private suspend fun botAccount(status: Status): StatusText.BotAccount? {
        val id = selfId() ?: return null
        return status.mentions.firstOrNull { it.id == id }?.let { StatusText.BotAccount(it.url, it.username) }
    }

    /** The reply to [status], the [count]-th request of its author [acct] in the hour. */
    private suspend fun reply(status: Status, acct: String, lexicon: Lexicon, count: Long): Outcome =
        when {
            count > limits.requestsPerHour + 1 -> Outcome.Ignored("too many requests")
            count == limits.requestsPerHour + 1L -> send(status, BotReply(lexicon.messages.tooMany), lexicon)
            else -> {
                val [text, imageFlag] = parser.imageFlag(StatusText.of(status.content, botAccount(status)))
                val query = parser.parse(text, status.language)
                // text by default: the images for the accounts that asked them (/image)
                val preference = "pref#image#$botId#$acct"
                if (query is BotQuery.Images) {
                    if (query.on) store.put(preference, PREFERENCE_TTL) else store.release(preference)
                }
                // for a result with an image only (not a train: its stops are text): its ,T or ,I, else the preference
                val images = (query is BotQuery.Departures || query is BotQuery.Journey || query is BotQuery.Recurring) && (imageFlag ?: store.exists(preference))
                val reply =
                    try {
                        val request = AlertRequest(botId, acct, status.id, status.visibility == StatusVisibilityEnum.DIRECT, status.language, lexicon, text, images)
                        alerts?.reply(query, request) ?: responder.reply(query, lexicon, status.language, images, request = text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.errorReported(e) { "Bot failure: reply to the mention ${status.id} of bot $botId" }
                        BotResponder.errorReply(text, lexicon.messages)
                    }
                sendWithinImageLimit(status, reply, lexicon)
            }
        }

    private suspend fun sendWithinImageLimit(status: Status, reply: BotReply, lexicon: Lexicon): Outcome =
        withinImageLimit(reply) { send(status, it, lexicon) }

    /**
     * Sends [reply] by [send], without its image when the bot posted [Limits.imagesPerWindow] in the current window
     * already; an image that could not be posted is not counted.
     */
    private suspend fun withinImageLimit(reply: BotReply, send: suspend (BotReply) -> Outcome): Outcome {
        if (reply.image == null) return send(reply)
        val window = "media#$botId#${clock.instant().epochSecond / IMAGE_WINDOW.seconds}"
        val images = store.increment(window, IMAGE_WINDOW.multipliedBy(2))
        if (images > limits.imagesPerWindow) {
            logger.info { "Bot $botId: image limit reached, text only" }
            return send(reply.withoutImage())
        }
        val outcome =
            try {
                send(reply)
            } catch (e: Exception) {
                store.increment(window, IMAGE_WINDOW.multipliedBy(2), -1)
                throw e
            }
        if (outcome is Outcome.Failed) store.increment(window, IMAGE_WINDOW.multipliedBy(2), -1)
        return outcome
    }

    /**
     * Sends [message] to [acct], an alert it asked in the status [requestId]: in a direct message whatever the visibility
     * of the request, as it tells where someone is. In reply to the request: Mastodon hides the direct messages of an
     * account not followed, unless they reply to one; alone when the request was deleted.
     */
    suspend fun notify(acct: String, requestId: String, message: BotReply, lexicon: Lexicon): Outcome {
        return withinImageLimit(message) { reply ->
            val result = post(acct, requestId, StatusVisibilityEnum.DIRECT, reply, lexicon)
            // the status replied to not found (404), not told apart from the other errors the server describes
            val refused = (result as? SendResult.PostFailure)?.response is StatusesClient.CreateStatusResponseFailure401
            outcome(if (refused) post(acct, null, StatusVisibilityEnum.DIRECT, reply, lexicon) else result)
        }
    }

    /** Replies [reply] to [status], with the mention of its author. */
    private suspend fun send(status: Status, reply: BotReply, lexicon: Lexicon): Outcome {
        val visibility =
            when (status.visibility) {
                StatusVisibilityEnum.DIRECT -> StatusVisibilityEnum.DIRECT
                StatusVisibilityEnum.PRIVATE -> StatusVisibilityEnum.PRIVATE
                else -> StatusVisibilityEnum.UNLISTED
            }
        return outcome(post(status.account.acct, status.id, visibility, reply, lexicon))
    }

    /** Posts [reply] with the mention of [acct], and of no one else, in reply to the status [inReplyToId] if any. */
    private suspend fun post(acct: String, inReplyToId: String?, visibility: StatusVisibilityEnum, reply: BotReply, lexicon: Lexicon): SendResult {
        val text = "@$acct ${StatusText.withoutMentions(reply.text)}"
        val image = reply.image
        return if (image == null) {
            sender.sendText(TextStatus(status = text, inReplyToId = inReplyToId, visibility = visibility, language = lexicon.postLanguage))
        } else {
            sender.sendMedia(
                MediaStatus(status = text, mediaIds = emptyList(), inReplyToId = inReplyToId, visibility = visibility, language = lexicon.postLanguage),
                listOf(
                    CreateMediaV2Form(
                        file = CreateMediaV2FormFile(bytes = image, contentType = ContentType.Image.PNG, filename = "errance.png"),
                        description = reply.altText?.take(MAX_ALT_TEXT),
                    ),
                ),
            )
        }
    }

    private fun outcome(result: SendResult): Outcome =
        when (result) {
            is SendResult.Success -> Outcome.Replied((result.status as? Status)?.id)
            is SendResult.Simulated -> Outcome.Replied(null)
            is SendResult.PostFailure -> Outcome.Failed(result.errorMessage)
            is SendResult.UploadFailure -> Outcome.Failed(result.errorMessage)
            is SendResult.MediaProcessingFailure -> Outcome.Failed(result.errorMessage)
        }

    companion object {
        /** Answers to an account in an hour, by default. */
        const val REQUESTS_PER_HOUR: Int = 30

        /** Images in [IMAGE_WINDOW], by default: under the 30 media uploads in 30 minutes of a Mastodon server. */
        const val IMAGES_PER_WINDOW: Int = 25

        val IMAGE_WINDOW: Duration = Duration.ofMinutes(30)

        /** Mentions of a page read by a sweep: the most the API returns. */
        private const val SWEEP_LIMIT: Int = 40

        /** Pages of mentions read by a sweep, at most. */
        private const val SWEEP_PAGES: Int = 5

        /** Age of a mention beyond which the sweep no longer answers it. */
        val MAX_AGE: Duration = Duration.ofHours(2)

        /** The text alternative of a media, at most: the limit of the Mastodon servers before 4.4. */
        private const val MAX_ALT_TEXT: Int = 1500

        private val CLAIM_TTL: Duration = Duration.ofDays(7)
        private val RATE_TTL: Duration = Duration.ofHours(2)

        /** How long the choice of an account of replies with images (`/image`) is kept after it was made. */
        private val PREFERENCE_TTL: Duration = Duration.ofDays(365)
    }
}
