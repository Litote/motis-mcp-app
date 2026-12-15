package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import org.litote.mastodon.ktor.sdk.push.VapidVerifier
import org.litote.mastodon.ktor.sdk.push.WebPushDecryptor
import org.litote.mastodon.ktor.sdk.push.WebPushException

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Receives the Web Push requests sent by the Mastodon server of a bot to its endpoint: checks that its server signed
 * them (VAPID), decrypts them, and answers the notification they name.
 */
class PushReceiver(
    private val config: BotConfig,
    private val bot: MastodonBot,
) {
    private val verifier: VapidVerifier = VapidVerifier(config.serverKey)
    private var decryptor: WebPushDecryptor? = null

    private suspend fun decryptor(): WebPushDecryptor = decryptor ?: WebPushDecryptor(config.keys()).also { decryptor = it }

    /**
     * The HTTP status of the answer to a push request: 201 once handled (Mastodon then does not send it again), 4xx
     * when it is not a push of the server of the bot.
     */
    suspend fun receive(authorization: String?, contentEncoding: String?, body: ByteArray): HttpStatusCode {
        if (!verifier.verify(authorization, config.audience)) return HttpStatusCode.Unauthorized
        if (!contentEncoding.equals("aes128gcm", ignoreCase = true)) return HttpStatusCode.UnsupportedMediaType
        val push =
            try {
                decryptor().decryptNotification(body)
            } catch (e: WebPushException) {
                logger.warn { "Push of bot ${config.id} not decrypted: ${e.message}" }
                return HttpStatusCode.BadRequest
            }
        val outcome = bot.handleNotification(push.notificationId)
        if (outcome is MastodonBot.Outcome.Failed) {
            logger.warn { "Bot failure: push of bot ${config.id}, notification ${push.notificationId}: ${outcome.message}" }
        } else {
            logger.info { "Push of bot ${config.id}, notification ${push.notificationId} (${push.notificationType}): $outcome" }
        }
        // a failure is tried again by the sweep, not by the server: it would send it again within seconds
        return HttpStatusCode.Created
    }
}
