package org.litote.motis.mcp.lambda

import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.api.client.ClientConfiguration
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
    // a key pair of the RFC 8291 example, a server key of the RFC 8292 example: nothing is decrypted here
    private val config =
        BotConfig(
            id = "test",
            server = "example.social",
            token = "token",
            privateKey = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94",
            p256dh = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
            auth = "BTBZMqHH6r4Tts7J_aSIgg",
            serverKey = "BA1Hxzyi1RUM1b5wjxsn7nGxAszw2u61m164i3MrAIxHF6YK5h4SDYic-dRuU_RCPCfA5aq9ojSwk5Y2EmClBPs",
            endpoint = "https://bot.example.org/bot/push/test",
        )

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
