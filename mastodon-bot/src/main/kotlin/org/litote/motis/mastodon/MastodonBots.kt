package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mcp.reports.errorReported
import java.time.Duration
import java.time.ZoneId

private val logger = KotlinLogging.logger {}

/** A bot: its configuration, its pushes, its mentions. */
class EnrolledBot(val config: BotConfig, val bot: MastodonBot, val receiver: PushReceiver)

/** The bots of [configs], answering with [responder], their state in [store]. */
fun enrolledBots(
    configs: List<BotConfig>,
    responder: BotResponder,
    store: BotStore,
    limits: MastodonBot.Limits,
): Map<String, EnrolledBot> =
    configs.associate { bot ->
        val mastodon = MastodonBot(bot.id, ReadSdk(bot.sdk), SendSdk(bot.sdk), responder, store, limits = limits)
        bot.id to EnrolledBot(bot, mastodon, PushReceiver(bot, mastodon))
    }

/**
 * The Mastodon bots of a deployment (see docs/MASTODON-BOT.md), whatever runs them (the Lambda, the server in Docker):
 * the Web Push requests of their servers on `/bot/push/<id>` ([push]), and the sweep of their mentions that no push
 * brought ([sweep]).
 */
class MastodonBots(val bots: Map<String, EnrolledBot>) {
    /**
     * The HTTP status of the answer to a push to the bot [id]: 404 for an unknown bot, and 201 when its handling fails, as
     * the sweep answers the mention: the server would only send it again.
     */
    suspend fun push(id: String, authorization: String?, contentEncoding: String?, body: ByteArray): HttpStatusCode {
        val bot = bots[id] ?: return HttpStatusCode.NotFound
        return try {
            bot.receiver.receive(authorization, contentEncoding, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: push of bot ${bot.config.id}: $e" }
            HttpStatusCode.Created
        }
    }

    /** Answers the mentions of every bot that no push answered, a bot failing not stopping the others. */
    suspend fun sweep() {
        for ((id, bot) in bots) {
            try {
                bot.bot.sweep().forEach { outcome ->
                    if (outcome is MastodonBot.Outcome.Failed) {
                        logger.warn { "Bot failure: sweep of bot $id: ${outcome.message}" }
                    } else {
                        logger.info { "Sweep of bot $id: $outcome" }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: sweep of bot $id: $e" }
            }
        }
    }

    companion object {
        /** Path of the pushes of a bot: `/bot/push/<id>`, its endpoint. */
        const val PUSH_PATH: String = "/bot/push/"

        /** Interval of the sweeps of the mentions. */
        val SWEEP_INTERVAL: Duration = Duration.ofMinutes(15)
    }
}

/**
 * The settings of the bots shared by every deployment, in the environment: their limits in `MOTIS_BOT_REQUESTS_PER_HOUR`
 * (by account) and `MOTIS_BOT_IMAGES_PER_30_MINUTES` (by bot), the time zone of the times without place in
 * `MOTIS_BOT_TIME_ZONE`. A setting blank is as absent (the compose file passes them all).
 */
class BotOptions(val zone: ZoneId, val limits: MastodonBot.Limits) {
    companion object {
        fun of(env: Map<String, String>): BotOptions {
            fun setting(name: String): String? = env[name]?.trim()?.takeIf { it.isNotEmpty() }
            return BotOptions(
                zone = ZoneId.of(setting("MOTIS_BOT_TIME_ZONE") ?: "Europe/Paris"),
                limits =
                    MastodonBot.Limits(
                        requestsPerHour = setting("MOTIS_BOT_REQUESTS_PER_HOUR")?.toInt() ?: MastodonBot.REQUESTS_PER_HOUR,
                        imagesPerWindow = setting("MOTIS_BOT_IMAGES_PER_30_MINUTES")?.toInt() ?: MastodonBot.IMAGES_PER_WINDOW,
                    ),
            )
        }
    }
}
