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

                override suspend fun active(id: String) {}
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
 * Its configuration is removed by [remover]: a bot removed is forgotten by every instance at their next read.
 */
class SelfServiceLifecycle(
    private val http: HttpClient,
    private val store: BotStore,
    private val remover: BotConfigRemover,
) : BotLifecycle {
    @Serializable
    private class Account(val bot: Boolean = false)

    private val json: Json = Json { ignoreUnknownKeys = true }

    override suspend fun active(id: String) {
        if (id.startsWith(SelfService.PREFIX)) store.put("$ACTIVE_KEY$id", IDLE)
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
        return when {
            response == null -> if (store.exists(paused)) BotState.PAUSED else BotState.ACTIVE
            response.status == HttpStatusCode.Unauthorized -> {
                logger.info { "Bot $id uninstalled: its token refused by ${config.server}" }
                remove(config)
                BotState.REMOVED
            }
            !response.status.isSuccess() -> if (store.exists(paused)) BotState.PAUSED else BotState.ACTIVE
            attempt { json.decodeFromString(Account.serializer(), response.bodyAsText()).bot } == false -> {
                if (!store.exists(paused)) logger.info { "Bot $id paused: its account is no longer marked as a bot" }
                store.put(paused, CHECK_INTERVAL.multipliedBy(2))
                BotState.PAUSED
            }
            else -> {
                store.release(paused)
                BotState.ACTIVE
            }
        }
    }

    private suspend fun remove(config: BotConfig) {
        remover.remove(config.id)
        store.release("$ACTIVE_KEY${config.id}")
        store.release("$PAUSED_KEY${config.id}")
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
    }
}
