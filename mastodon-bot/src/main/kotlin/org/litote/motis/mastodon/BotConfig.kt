package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.litote.mastodon.ktor.sdk.configuration.SdkConfiguration
import org.litote.mastodon.ktor.sdk.push.PushKeys
import org.litote.mastodon.ktor.sdk.push.WebPushKeys

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/**
 * A bot account: its Mastodon server and token, and its Web Push subscription (the keys that decrypt its pushes, the
 * VAPID key of the server that signs them, the endpoint they are sent to). Written by [enroll], kept as a secret
 * (an SSM SecureString parameter for the Lambda).
 */
@Serializable
data class BotConfig(
    val id: String,
    val server: String,
    val token: String,
    val privateKey: String,
    val p256dh: String,
    val auth: String,
    val serverKey: String,
    val endpoint: String,
    /** The id of the account of the bot on its server: set by the installation in self-service ([SelfService]). */
    val account: String? = null,
    /** The OAuth application that issued [token], to revoke it: set by the installation in self-service. */
    val clientId: String? = null,
    val clientSecret: String? = null,
) {
    val sdk: SdkConfiguration get() = SdkConfiguration(server = server, token = token, visibility = "unlisted")

    suspend fun keys(): WebPushKeys = WebPushKeys.of(privateKey, PushKeys(p256dh, auth))

    /** The origin of the endpoint, the audience of the VAPID tokens of its server. */
    val audience: String get() = Regex("""^https://[^/]+""").find(endpoint)?.value ?: endpoint

    /** Without the secrets. */
    override fun toString(): String = "BotConfig(id=$id, server=$server, endpoint=$endpoint)"

    companion object {
        private val json: Json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): BotConfig = json.decodeFromString(serializer(), text)

        /**
         * The configuration of the bot [id] in [text], read from [source]: null, reported, when it is not one, or that of
         * another bot. The report names the type of the error only: its text may quote [text], the secrets of the bot.
         */
        fun parseOrNull(text: String, source: String, id: String): BotConfig? {
            val config =
                try {
                    parse(text)
                } catch (e: Exception) {
                    logger.warn { "Bot failure: configuration $source not read, bot left out (${e::class.simpleName})" }
                    return null
                }
            if (config.id != id) {
                logger.warn { "Bot failure: configuration $source is the one of another bot, bot left out" }
                return null
            }
            return config
        }

        fun BotConfig.toJson(): String = json.encodeToString(serializer(), this)
    }
}
