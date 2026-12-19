package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.litote.motis.mastodon.grammar.Lexicon
import java.time.Duration

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/** Where the configuration of a bot installed in self-service is removed (its SSM parameter, its file). */
fun interface BotConfigRemover {
    suspend fun remove(id: String)
}

/** Whether a bot answers its mentions. */
enum class BotState {
    /** It answers. */
    ACTIVE,

    /** Its account is no longer marked as a bot: its mentions are ignored until it is again (no loop between bots). */
    PAUSED,

    /** Uninstalled (its token revoked) or purged: its configuration removed, forgotten. */
    REMOVED,
}

/** The state of each bot, checked by the sweep and the pushes ([MastodonBots]). */
interface BotLifecycle {
    /** The state of the bot of [config]. */
    suspend fun check(config: BotConfig): BotState

    /** Told each mention answered by the bot [id], and its installation. */
    suspend fun active(id: String)

    companion object {
        /** Every bot active: the bots of the operator only. */
        val ALWAYS_ACTIVE: BotLifecycle =
            object : BotLifecycle {
                override suspend fun check(config: BotConfig): BotState = BotState.ACTIVE

                override suspend fun active(id: String) {
                    // nothing to keep: a bot of the operator is never paused nor purged
                }
            }
    }
}

/**
 * The life of the bots installed in self-service ([SelfService.PREFIX]), the others always active: once every
 * [CHECK_INTERVAL] for each of them (whatever the instance checking it, through [store]),
 * - removed when its token is refused (401: the application revoked on its server, the way to uninstall it);
 * - purged when it answered no mention for [IDLE]: its subscription removed, its token revoked;
 * - paused while its account is not marked as a bot.
 *
 * The person who installed it is told on the account of the bot ([note]): when it is paused, and a month ([NOTICE])
 * before its purge.
 *
 * Its configuration is removed by [remover]: a bot removed is forgotten by every instance at their next read.
 */
class SelfServiceLifecycle(
    private val http: HttpClient,
    private val store: BotStore,
    private val remover: BotConfigRemover,
) : BotLifecycle {
    @Serializable
    private class Account(val bot: Boolean = false, val source: Source? = null)

    /** The settings of the account: the language of its posts, that of the notes of the bot to it. */
    @Serializable
    private class Source(val language: String? = null)

    private val json: Json = Json { ignoreUnknownKeys = true }

    override suspend fun active(id: String) {
        if (!id.startsWith(SelfService.PREFIX)) return
        store.put("$ACTIVE_KEY$id", IDLE)
        store.put("$RECENT_KEY$id", IDLE.minus(NOTICE))
        store.release("$WARNED_KEY$id")
    }

    override suspend fun check(config: BotConfig): BotState {
        val id = config.id
        if (!id.startsWith(SelfService.PREFIX)) return BotState.ACTIVE
        val paused = "$PAUSED_KEY$id"
        // checked by another push, sweep or instance within the interval: its outcome
        if (!store.claim("$CHECKED_KEY$id", CHECK_INTERVAL)) return if (store.exists(paused)) BotState.PAUSED else BotState.ACTIVE
        if (!store.exists("$ACTIVE_KEY$id")) {
            logger.info { "Bot $id purged: no mention answered for ${IDLE.toDays()} days" }
            attempt { http.delete("https://${config.server}/api/v1/push/subscription") { bearerAuth(config.token) } }
            revoke(config)
            remove(config)
            return BotState.REMOVED
        }
        val response = attempt { http.get("https://${config.server}/api/v1/accounts/verify_credentials") { bearerAuth(config.token) } }
        if (response?.status == HttpStatusCode.Unauthorized) {
            logger.info { "Bot $id uninstalled: its token refused by ${config.server}" }
            remove(config)
            return BotState.REMOVED
        }
        val account = response?.takeIf { it.status.isSuccess() }?.let { attempt { json.decodeFromString(Account.serializer(), it.bodyAsText()) } }
        val wasPaused = store.exists(paused)
        // not told: as it was
        if (account == null) return if (wasPaused) BotState.PAUSED else BotState.ACTIVE
        val language = account.source?.language
        // idle for five months: the person told, once, a month before the purge
        if (!store.exists("$RECENT_KEY$id") && store.claim("$WARNED_KEY$id", NOTICE.multipliedBy(2))) {
            logger.info { "Bot $id told it is idle" }
            note(config, Lexicon.message(language) { it.idle })
        }
        if (!account.bot) {
            store.put(paused, CHECK_INTERVAL.multipliedBy(2))
            if (!wasPaused) {
                logger.info { "Bot $id paused: its account is no longer marked as a bot" }
                note(config, Lexicon.message(language) { it.paused })
            }
            return BotState.PAUSED
        }
        store.release(paused)
        return BotState.ACTIVE
    }

    /**
     * Posts [text] on the account of the bot of [config], seen by it alone (a direct message mentioning no one): the
     * person who installed it is told there, the only way the function has to reach them.
     */
    private suspend fun note(config: BotConfig, text: String) {
        val posted =
            attempt {
                http.submitForm(
                    "https://${config.server}/api/v1/statuses",
                    parameters {
                        append("status", text)
                        append("visibility", "direct")
                    },
                ) { bearerAuth(config.token) }.status.isSuccess()
            }
        if (posted != true) logger.warn { "Bot failure: note to the account of bot ${config.id} not posted" }
    }

    private suspend fun remove(config: BotConfig) {
        remover.remove(config.id)
        listOf(ACTIVE_KEY, RECENT_KEY, WARNED_KEY, PAUSED_KEY).forEach { store.release("$it${config.id}") }
    }

    /** Revokes the token of [config] with the application that issued it, if known. */
    private suspend fun revoke(config: BotConfig) {
        val clientId = config.clientId ?: return
        val clientSecret = config.clientSecret ?: return
        attempt {
            http.submitForm(
                "https://${config.server}/oauth/revoke",
                parameters {
                    append("client_id", clientId)
                    append("client_secret", clientSecret)
                    append("token", config.token)
                },
            )
        }
    }

    /** [block], null when it fails (its failure logged by type only: the text of an error may quote a token). */
    private suspend fun <T : Any> attempt(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "Bot failure: check of a bot in self-service (${e::class.simpleName})" }
            null
        }

    companion object {
        /** How often the state of a bot is checked. */
        val CHECK_INTERVAL: Duration = Duration.ofHours(1)

        /** How long a bot answering no mention is kept: six months. */
        val IDLE: Duration = Duration.ofDays(183)

        private const val CHECKED_KEY: String = "bot#checked#"
        private const val PAUSED_KEY: String = "bot#paused#"
        private const val ACTIVE_KEY: String = "bot#active#"
        private const val RECENT_KEY: String = "bot#recent#"
        private const val WARNED_KEY: String = "bot#warned#"

        /** How long before its purge a bot idle is told. */
        val NOTICE: Duration = Duration.ofDays(30)
    }
}
