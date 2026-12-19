package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mcp.reports.errorReported
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/** A bot: its configuration, its pushes, its mentions. */
class EnrolledBot(val config: BotConfig, val bot: MastodonBot, val receiver: PushReceiver)

/** The bot of [config], answering with [responder], its state in [store]. */
fun enrolledBot(config: BotConfig, responder: BotResponder, store: BotStore, limits: MastodonBot.Limits): EnrolledBot {
    val mastodon = MastodonBot(config.id, ReadSdk(config.sdk), SendSdk(config.sdk), responder, store, limits = limits)
    return EnrolledBot(config, mastodon, PushReceiver(config, mastodon))
}

/** The bots of [configs], answering with [responder], their state in [store]. */
fun enrolledBots(
    configs: List<BotConfig>,
    responder: BotResponder,
    store: BotStore,
    limits: MastodonBot.Limits,
): Map<String, EnrolledBot> = configs.associate { it.id to enrolledBot(it, responder, store, limits) }

/**
 * The Mastodon bots of a deployment (see docs/MASTODON-BOT.md), whatever runs them (the Lambda, the server in Docker):
 * the Web Push requests of their servers on `/bot/push/<id>` ([push]), and the sweep of their mentions that no push
 * brought ([sweep]).
 *
 * The bots are those of [configs], read while they run, each made by [enrol]: a push to a bot not known yet reads its
 * configuration, and each sweep reads them all, so a bot added, changed or removed in [configs] is so without a restart.
 * A bot whose configuration is missing or cannot be read stops only itself.
 */
class MastodonBots(
    private val configs: BotConfigs,
    private val clock: Clock = Clock.systemUTC(),
    private val enrol: (BotConfig) -> EnrolledBot,
) {
    /** The bots [bots], fixed. */
    constructor(bots: Map<String, EnrolledBot>) : this(BotConfigs.of(bots.values.map { it.config }), Clock.systemUTC(), { bots.getValue(it.id) })

    private val loaded: MutableMap<String, EnrolledBot> = ConcurrentHashMap()

    /** The ids without configuration, until when they are not read again: pushes to made-up ids do not read the store each time. */
    private val missing: MutableMap<String, Instant> = ConcurrentHashMap()

    private val loading: Mutex = Mutex()

    /** The bots read so far. */
    val bots: Map<String, EnrolledBot> get() = loaded.toMap()

    /**
     * The HTTP status of the answer to a push to the bot [id]: 404 for an unknown bot, 503 when its configuration cannot
     * be read (the server sends it again, whereas a 404 would make it drop the subscription), and 201 when its handling
     * fails, as the sweep answers the mention: the server would only send it again.
     */
    suspend fun push(id: String, authorization: String?, contentEncoding: String?, body: ByteArray): HttpStatusCode {
        val bot =
            try {
                bot(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: configuration of bot $id not read: $e" }
                return HttpStatusCode.ServiceUnavailable
            } ?: return HttpStatusCode.NotFound
        return try {
            bot.receiver.receive(authorization, contentEncoding, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: push of bot ${bot.config.id}: $e" }
            HttpStatusCode.Created
        }
    }

    /** The bot [id], read from [configs] the first time: null without configuration. */
    private suspend fun bot(id: String): EnrolledBot? {
        loaded[id]?.let { return it }
        if (!BotConfigs.ID.matches(id)) return null
        return loading.withLock {
            loaded[id]?.let { return@withLock it }
            if (missing[id]?.isAfter(clock.instant()) == true) return@withLock null
            val config = configs.config(id)
            when {
                config == null -> {
                    missing[id] = clock.instant().plus(MISSING_TTL)
                    null
                }
                config.id != id -> {
                    logger.warn { "Bot failure: the configuration of bot $id is the one of bot ${config.id}, bot left out" }
                    missing[id] = clock.instant().plus(MISSING_TTL)
                    null
                }
                else -> enrol(config).also {
                    loaded[id] = it
                    logger.info { "Bot $id loaded" }
                }
            }
        }
    }

    /**
     * Reads the configurations of every bot: the bots added are loaded, those changed (enrolled again) replaced, those
     * removed forgotten, the ids without configuration expired forgotten. When they cannot be read, the bots already
     * loaded are kept.
     */
    private suspend fun refresh() {
        val all =
            try {
                configs.all()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: configurations of the bots not read, the bots already loaded swept: $e" }
                return
            }
        loading.withLock {
            val now = clock.instant()
            missing.values.removeIf { !it.isAfter(now) }
            val byId = all.associateBy { it.id }
            (loaded.keys - byId.keys).forEach { id ->
                loaded.remove(id)
                logger.info { "Bot $id removed: no configuration" }
            }
            byId.forEach { (id, config) ->
                if (loaded[id]?.config != config) {
                    loaded[id] = enrol(config)
                    missing.remove(id)
                    logger.info { "Bot $id loaded" }
                }
            }
        }
    }

    /**
     * Reads the configurations of the bots again ([refresh]), then answers the mentions of every bot that no push
     * answered, a bot failing not stopping the others.
     */
    suspend fun sweep() {
        refresh()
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

        /** How long an id without configuration is answered 404 without reading it again (the sweeps read them all). */
        val MISSING_TTL: Duration = Duration.ofMinutes(15)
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
