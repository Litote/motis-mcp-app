package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfigs
import org.litote.motis.mastodon.BotOptions
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.Renderer
import org.litote.motis.mastodon.alerts.AlertCommands
import org.litote.motis.mastodon.alerts.AlertRunner
import org.litote.motis.mastodon.alerts.AlertStore
import org.litote.motis.mastodon.alerts.InMemoryAlertStore
import org.litote.motis.mastodon.enrolledBot
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.tools.TrainTracker
import java.io.File
import java.time.Duration

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/** Directory of the configurations of the bots, `bot-<id>.json` (written by `motis-mcp-app enroll`), by default. */
internal const val DEFAULT_BOT_CONFIG_DIR: String = "/var/lib/motis-bots"

/** The directory of the configurations of the bots in [env]: `MOTIS_BOT_CONFIG_DIR`, else [DEFAULT_BOT_CONFIG_DIR]. */
internal fun botConfigDir(env: Map<String, String>): File = File(env["MOTIS_BOT_CONFIG_DIR"]?.takeIf { it.isNotBlank() } ?: DEFAULT_BOT_CONFIG_DIR)

/**
 * The configuration of the file [file], `bot-<id>.json`: null, reported, when it cannot be read, is that of another bot,
 * or when its endpoint is not HTTPS (Mastodon pushes to HTTPS only).
 */
private fun botConfig(file: File): BotConfig? {
    val id = file.name.removePrefix("bot-").removeSuffix(".json")
    val text =
        runCatching { file.readText() }
            .onFailure { logger.error { "Bot configuration $file not read, bot left out (${it::class.simpleName})" } }
            .getOrNull() ?: return null
    val config = BotConfig.parseOrNull(text, file.path, id) ?: return null
    if (!config.endpoint.startsWith("https://")) {
        logger.warn { "Bot ${config.id} left out: its endpoint ${config.endpoint} is not HTTPS, Mastodon would not push to it" }
        return null
    }
    return config
}

/**
 * The configurations of the bots in [directory], one file `bot-<id>.json` a bot: none without the directory. A file that
 * cannot be read, of another bot, or whose endpoint is not HTTPS, is reported and left out.
 */
internal fun botConfigs(directory: File): List<BotConfig> =
    directory.listFiles { file -> file.isFile && file.name.startsWith("bot-") && file.name.endsWith(".json") }
        .orEmpty()
        .sortedBy { it.name }
        .mapNotNull(::botConfig)

/**
 * The Mastodon bots configured in [env] (see docs/MASTODON-BOT.md): those of the files of [botConfigDir], read while
 * they run, answering with the results of [renderer] (the images of [SharedImages]), their state in [store], their alerts
 * in [alerts] if any.
 */
internal fun mastodonBots(env: Map<String, String>, renderer: Renderer, publicUrl: String?, store: InMemoryBotStore, alerts: AlertStore? = null): MastodonBots {
    val directory = botConfigDir(env)
    val options = BotOptions.of(env)
    val responder = BotResponder(renderer, publicUrl, options.zone)
    val commands = alerts?.let { AlertCommands(it, responder, options.zone) }
    logger.info { "Mastodon bots read from the files bot-<id>.json of $directory" }
    return MastodonBots(BotConfigs { botConfigs(directory) }) { enrolledBot(it, responder, store, options.limits, alerts = commands) }
}

/**
 * Serves the Mastodon bots configured in [env] (see [mastodonBots]), their state in memory, swept every [interval]; with
 * `MOTIS_BOT_ALERTS`, the alerts their accounts ask, the trains read by [tracker], in memory too: lost at a restart.
 */
internal fun Application.mastodonBots(
    env: Map<String, String>,
    renderer: Renderer,
    publicUrl: String?,
    tracker: TrainTracker? = null,
    interval: Duration? = MastodonBots.SWEEP_INTERVAL,
) {
    val store = InMemoryBotStore()
    val options = BotOptions.of(env)
    val alerts = if (options.alerts && tracker != null) InMemoryAlertStore() else null
    val bots = mastodonBots(env, renderer, publicUrl, store, alerts)
    mastodonBots(bots, store, interval)
    if (alerts != null && tracker != null) {
        checkAlerts(bots, AlertRunner(alerts, store, BotResponder(renderer, publicUrl, options.zone), tracker, options.zone))
    }
}

/** Checks the alerts of [bots] with [runner] every [interval], a failure not stopping the next checks. */
internal fun Application.checkAlerts(bots: MastodonBots, runner: AlertRunner, interval: Duration = AlertRunner.INTERVAL) {
    launch {
        while (true) {
            delay(interval.toMillis())
            try {
                runner.tick(bots)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Bot failure: alerts not checked" }
            }
        }
    }
}

/**
 * Serves the pushes of [bots] on `/bot/push/<id>`, and sweeps their mentions that no push brought at the start (those
 * received while the server was down), then every [interval], forgetting the expired keys of [store]: no sweep without
 * [interval].
 */
internal fun Application.mastodonBots(bots: MastodonBots, store: InMemoryBotStore, interval: Duration? = MastodonBots.SWEEP_INTERVAL) {
    routing {
        post("${MastodonBots.PUSH_PATH}{id}") {
            val id = call.parameters["id"].orEmpty()
            val status = bots.push(id, call.request.header(HttpHeaders.Authorization), call.request.header(HttpHeaders.ContentEncoding), call.receive<ByteArray>())
            call.respond(status)
        }
    }
    if (interval == null) return
    launch {
        while (true) {
            bots.sweep()
            store.purge()
            delay(interval.toMillis())
        }
    }
}
