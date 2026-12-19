package org.litote.motis.mcp.lambda

import io.ktor.http.HttpStatusCode
import io.ktor.http.parseQueryString
import org.litote.motis.mastodon.BotStore
import org.litote.motis.mastodon.SelfService
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import java.net.InetAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.Base64

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/** Custom origin header of the CloudFront distribution (infra/web.tf), also sent to the bot function. */
internal const val BOT_ORIGIN_SECRET_HEADER: String = "x-origin-verify"

/** Address of the viewer added by CloudFront (`<ip>:<port>`), forwarded by the origin request policy. */
internal const val BOT_VIEWER_ADDRESS_HEADER: String = "cloudfront-viewer-address"

/**
 * The installation of bots in self-service ([SelfService]) on the paths `/bot/install` (the form of the page
 * `/v/bot-install`, posting `server`) and `/bot/install/callback` (the return of the Mastodon servers), each answered
 * by a redirect (303). Through CloudFront only: a request without its [originSecret] is refused (403). A client starts
 * [perHour] installations an hour at most, counted in [limits].
 */
class BotInstall(
    private val service: SelfService,
    originSecret: String,
    private val limits: BotStore,
    private val perHour: Int = INSTALLATIONS_PER_HOUR,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val secret: ByteArray = originSecret.encodeToByteArray()

    private fun redirect(location: String): FunctionUrlResponse =
        FunctionUrlResponse(
            HttpStatusCode.SeeOther.value,
            mapOf("location" to location, "cache-control" to "no-store", "referrer-policy" to "no-referrer"),
        )

    private fun body(event: FunctionUrlEvent): String =
        event.body?.let { if (event.base64Encoded) Base64.getDecoder().decode(it).decodeToString() else it }.orEmpty()

    /** The response to [event] when it is a step of the installation, null otherwise. */
    suspend fun handle(event: FunctionUrlEvent): FunctionUrlResponse? {
        val method = event.requestContext.http.method
        val step =
            when {
                event.rawPath == SelfService.INSTALL_PATH && method == "POST" -> ::start
                event.rawPath == SelfService.CALLBACK_PATH && method == "GET" -> ::finish
                else -> return null
            }
        if (event.header(BOT_ORIGIN_SECRET_HEADER)?.let { MessageDigest.isEqual(it.encodeToByteArray(), secret) } != true) {
            return FunctionUrlResponse(HttpStatusCode.Forbidden.value, mapOf("content-type" to "text/plain"), "Forbidden")
        }
        return try {
            step(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // a request malformed (its encoding): its outcome told, not a failure of the function
            logger.warn { "Bot failure: installation, request not read (${e::class.simpleName})" }
            redirect(service.refused(SelfService.Refusal.FAILED).location)
        }
    }

    private suspend fun start(event: FunctionUrlEvent): FunctionUrlResponse {
        val client = client(event.header(BOT_VIEWER_ADDRESS_HEADER)?.substringBeforeLast(':') ?: event.requestContext.http.sourceIp)
        val hour = clock.instant().epochSecond / 3600
        val count =
            try {
                limits.increment("install#client#$client#$hour", Duration.ofHours(2))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn { "Bot failure: installation, rate limit not counted (${e::class.simpleName})" }
                return redirect(service.refused(SelfService.Refusal.FAILED).location)
            }
        if (count > perHour) return redirect(service.refused(SelfService.Refusal.RATE).location)
        return redirect(service.start(parseQueryString(body(event))["server"].orEmpty()).location)
    }

    private suspend fun finish(event: FunctionUrlEvent): FunctionUrlResponse {
        val query = parseQueryString(event.rawQueryString)
        val host = event.requestContext.domainName ?: return redirect(service.refused(SelfService.Refusal.FAILED).location)
        return redirect(service.finish(query["code"], query["state"], query["error"], "https://$host${BOT_PUSH_PATH}").location)
    }

    companion object {
        /** Installations started an hour by a client. */
        const val INSTALLATIONS_PER_HOUR: Int = 10

        /**
         * The client of the [address] of a request, for its rate limit: an IPv4 address, or the /64 network of an IPv6
         * one (the addresses a client may take in turn).
         */
        internal fun client(address: String?): String {
            val ip = address?.removeSurrounding("[", "]") ?: return "unknown"
            if (':' !in ip) return ip
            val bytes = runCatching { InetAddress.getByName(ip).address }.getOrNull()?.takeIf { it.size == 16 } ?: return ip
            return bytes.take(8).joinToString("") { "%02x".format(it) } + "/64"
        }
    }
}
