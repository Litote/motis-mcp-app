package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import org.litote.mastodon.ktor.sdk.api.model.StatusVisibilityEnum
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.alerts.AlertCommands
import org.litote.motis.mcp.reports.errorReported
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/** A bot: its configuration, its pushes, its mentions. */
class EnrolledBot(val config: BotConfig, val bot: MastodonBot, val receiver: PushReceiver)

/**
 * The bot of [config], answering with [responder], its state in [store], offering [alerts] if any: its calls to its server made by [http] when
 * given (a bot installed in self-service, calling only public addresses), otherwise by clients of its own.
 */
fun enrolledBot(
    config: BotConfig,
    responder: BotResponder,
    store: BotStore,
    limits: MastodonBot.Limits,
    http: HttpClient? = null,
    lifecycle: BotLifecycle = BotLifecycle.ALWAYS_ACTIVE,
    alerts: AlertCommands? = null,
): EnrolledBot {
    val read = if (http == null) ReadSdk(config.sdk) else ReadSdk(sdkClient(config.server, config.token, sdkJson, http))
    val send =
        if (http == null) {
            SendSdk(config.sdk)
        } else {
            SendSdk(sdkClient(config.server, config.token, sdkJson, http), defaultVisibility = StatusVisibilityEnum.UNLISTED, defaultLanguage = config.sdk.language)
        }
    val mastodon = MastodonBot(config.id, read, send, responder, store, limits = limits, replied = { lifecycle.active(config.id) }, alerts = alerts)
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
 * The bots are those of [configs], read while they run, each made by [enrol]: each sweep reads them all, and a push to a
 * bot not known yet reads them again, at most once every [READ_INTERVAL] whatever the ids pushed to, so that requests
 * to made-up ids cost nothing. A bot added, changed or removed in [configs] is so without a restart.
 */
class MastodonBots(
    private val configs: BotConfigs,
    private val clock: Clock = Clock.systemUTC(),
    /** The state of each bot: a bot paused ignores its mentions, a bot removed is forgotten. */
    private val lifecycle: BotLifecycle = BotLifecycle.ALWAYS_ACTIVE,
    private val enrol: (BotConfig) -> EnrolledBot,
) {
    /** The bots [bots], fixed. */
    constructor(bots: Map<String, EnrolledBot>) : this(BotConfigs.of(bots.values.map { it.config }), Clock.systemUTC(), BotLifecycle.ALWAYS_ACTIVE, { bots.getValue(it.id) })

    private val loaded: MutableMap<String, EnrolledBot> = ConcurrentHashMap()

    private val loading: Mutex = Mutex()

    /** When [configs] were last read, under [loading]. */
    private var lastRead: Instant? = null

    /** Whether [configs] could not be read the last time: a bot not known may only be one not read. */
    @Volatile
    var unread: Boolean = false
        private set

    /** The bots read so far. */
    val bots: Map<String, EnrolledBot> get() = loaded.toMap()

    /**
     * The HTTP status of the answer to a push to the bot [id]:
     * - 404 for an id that cannot be one;
     * - 503 for a bot not known (yet), or when the configurations cannot be read: its server sends the push again
     *   later, whereas a 4xx would make it drop the subscription, that of a bot just enrolled, whose configuration is
     *   stored after its subscription;
     * - 201 when its handling fails, as the sweep answers the mention: the server would only send it again.
     */
    suspend fun push(id: String, authorization: String?, contentEncoding: String?, body: ByteArray): HttpStatusCode {
        if (!BotConfigs.ID.matches(id)) return HttpStatusCode.NotFound
        val bot =
            try {
                bot(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: configurations of the bots not read, push to bot $id: $e" }
                null
            } ?: return HttpStatusCode.ServiceUnavailable
        // paused or removed: its mentions ignored, the push taken (a 4xx would make its server drop the subscription)
        if (state(bot) != BotState.ACTIVE) return HttpStatusCode.Created
        val status = receive(bot, authorization, contentEncoding, body)
        if (status != HttpStatusCode.BadRequest) return status
        // not decrypted: the bot may have been installed again, its keys new, the configuration read by another instance
        val again =
            try {
                reloaded(bot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: configurations of the bots not read, push to bot $id: $e" }
                null
            }
        return when {
            // not read again yet: sent again later, rather than its subscription dropped by its server (a 4xx)
            again == null -> HttpStatusCode.ServiceUnavailable
            again === bot -> status
            else -> receive(again, authorization, contentEncoding, body)
        }
    }

    private suspend fun receive(bot: EnrolledBot, authorization: String?, contentEncoding: String?, body: ByteArray): HttpStatusCode =
        try {
            bot.receiver.receive(authorization, contentEncoding, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: push of bot ${bot.config.id}: $e" }
            HttpStatusCode.Created
        }

    /**
     * The bot [bot] as its configuration is now: the configurations read again if it is still that loaded and they were
     * not read for [READ_INTERVAL]; null when not read again yet, or when it is no longer.
     */
    private suspend fun reloaded(bot: EnrolledBot): EnrolledBot? =
        loading.withLock {
            val id = bot.config.id
            if (loaded[id] === bot) {
                val last = lastRead
                if (last != null && clock.instant().isBefore(last.plus(READ_INTERVAL))) return@withLock null
                read()
            }
            loaded[id]
        }

    /** The bot [id], null when unknown, or when the configurations cannot be read (its failure reported, see [unread]). */
    suspend fun find(id: String): EnrolledBot? =
        try {
            bot(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: configurations of the bots not read, alerts of bot $id: $e" }
            null
        }

    /** The bot [id], the configurations read again when unknown and not read for [READ_INTERVAL]: null when unknown. */
    private suspend fun bot(id: String): EnrolledBot? =
        loaded[id] ?: loading.withLock {
            loaded[id] ?: run {
                val last = lastRead
                if (last != null && clock.instant().isBefore(last.plus(READ_INTERVAL))) {
                    null
                } else {
                    read()
                    loaded[id]
                }
            }
        }

    /**
     * Reads the configurations of every bot, under [loading]: the bots added are loaded, those changed (enrolled again)
     * replaced, those removed forgotten. Fails when they cannot be read, the bots already loaded kept.
     */
    private suspend fun read() {
        lastRead = clock.instant()
        unread = true
        val byId = configs.all().filter { BotConfigs.ID.matches(it.id) }.associateBy { it.id }
        (loaded.keys - byId.keys).forEach { id ->
            loaded.remove(id)
            logger.info { "Bot $id removed: no configuration" }
        }
        byId.forEach { (id, config) ->
            if (loaded[id]?.config != config) {
                loaded[id] = enrol(config)
                logger.info { "Bot $id loaded" }
            }
        }
        unread = false
    }

    /** Reads the configurations of the bots now, whatever [READ_INTERVAL]: after a bot installed, or installed again. */
    suspend fun reload() {
        loading.withLock { read() }
    }

    /**
     * Reads the configurations of the bots again ([read]), then answers the mentions of every bot that no push
     * answered, a bot failing not stopping the others. When the configurations cannot be read, the bots already loaded
     * are swept.
     */
    suspend fun sweep() {
        try {
            loading.withLock { read() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: configurations of the bots not read, the bots already loaded swept: $e" }
        }
        val sweeping = Semaphore(PARALLEL_SWEEPS)
        coroutineScope {
            for ((id, bot) in bots) {
                launch { sweeping.withPermit { sweep(id, bot) } }
            }
        }
    }

    /** The state of [bot], forgotten when removed; active when it cannot be told (its failure reported). */
    private suspend fun state(bot: EnrolledBot): BotState {
        val id = bot.config.id
        val state =
            try {
                lifecycle.check(bot.config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.errorReported(e) { "Bot failure: state of bot $id not checked: $e" }
                BotState.ACTIVE
            }
        if (state == BotState.REMOVED) loaded.remove(id, bot)
        return state
    }

    /** Answers the mentions of [bot] that no push answered, unless paused or removed. */
    private suspend fun sweep(id: String, bot: EnrolledBot) {
        try {
            val state = state(bot)
            if (state != BotState.ACTIVE) {
                logger.info { "Sweep of bot $id: $state" }
                return
            }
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

    companion object {
        /** Path of the pushes of a bot: `/bot/push/<id>`, its endpoint. */
        const val PUSH_PATH: String = "/bot/push/"

        /** Interval of the sweeps of the mentions. */
        val SWEEP_INTERVAL: Duration = Duration.ofMinutes(15)

        /** The bots swept at the same time. */
        const val PARALLEL_SWEEPS: Int = 8

        /** The least time between two reads of the configurations for a push to a bot not known. */
        val READ_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}

/**
 * The settings of the bots shared by every deployment, in the environment: their limits in `MOTIS_BOT_REQUESTS_PER_HOUR`
 * (by account) and `MOTIS_BOT_IMAGES_PER_30_MINUTES` (by bot), the time zone of the times without place in
 * `MOTIS_BOT_TIME_ZONE`; and, where the alerts are kept in memory (Docker), whether they are offered (`MOTIS_BOT_ALERTS`:
 * `true`). A setting blank is as absent (the compose file passes them all).
 */
class BotOptions(val zone: ZoneId, val limits: MastodonBot.Limits, val alerts: Boolean = false) {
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
                alerts = setting("MOTIS_BOT_ALERTS") == "true",
            )
        }
    }
}
