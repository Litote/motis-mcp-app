package org.litote.motis.mcp.lambda

import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.api.client.ClientConfiguration
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class BotLambdaTest {
    // keys generated for the test, the public key of another pair as the key of the server: nothing is decrypted here
    private val config =
        runBlocking {
            val keys = WebPushKeys.generate()
            BotConfig(
                id = "test",
                server = "example.social",
                token = "token",
                privateKey = keys.privateKey,
                p256dh = keys.publicKeys.p256dh,
                auth = keys.publicKeys.auth,
                serverKey = WebPushKeys.generate().publicKeys.p256dh,
                endpoint = "https://bot.example.org/bot/push/test",
            )
        }

    private fun lambda(): BotLambda {
        val sdk = ClientConfiguration(baseUrl = "https://example.social/")
        val bot = MastodonBot("test", ReadSdk(sdk), SendSdk(sdk), BotResponder({ _, _ -> Attachment.Text("") }, null, ZoneId.of("UTC")), InMemoryBotStore())
        return BotLambda(mapOf("test" to EnrolledBot(config, bot, PushReceiver(config, bot))))
    }

    private fun event(method: String, path: String, headers: Map<String, String> = emptyMap()) =
        FunctionUrlEvent(FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(method, path)), headers = headers, body = "AAAA", base64Encoded = true)

    @Test
    fun `the pushes of an unknown bot, or not posted, are not found`() =
        runBlocking {
            val lambda = lambda()
            assertEquals(404, lambda.push(event("POST", "/bot/push/other")).statusCode)
            assertEquals(404, lambda.push(event("GET", "/bot/push/test")).statusCode)
            assertEquals(404, lambda.push(event("POST", "/mcp")).statusCode)
        }

    @Test
    fun `a push of a bot not signed by its server is refused`() =
        runBlocking {
            assertEquals(401, lambda().push(event("POST", "/bot/push/test", mapOf("authorization" to "vapid t=a.b.c, k=x"))).statusCode)
        }

    @Test
    fun `an event that is neither a push nor a sweep fails`() {
        val failure = runCatching { lambda().handle("""{"feed":"x"}""") }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class, failure?.let { it::class })
    }
}
