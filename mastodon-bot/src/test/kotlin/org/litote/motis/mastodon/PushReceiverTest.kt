package org.litote.motis.mastodon

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.mastodon.ktor.sdk.push.PushKeys
import org.litote.mastodon.ktor.sdk.push.PushSdk
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PushReceiverTest {
    private val server: PushSender = PushSender()
    private val endpoint: String = "https://bot.example.org/bot/push/test"

    private fun mastodon() =
        MockMastodon(mutableMapOf("109876" to MockMastodon.mention("109876", "Lille → Paris"))) { request ->
            if (request.url.encodedPath == "/api/v1/push/subscription" && request.method == HttpMethod.Post) {
                val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                val subscription = body.getValue("subscription").jsonObject
                assertTrue(subscription.getValue("standard").jsonPrimitive.boolean)
                assertTrue(body.getValue("data").jsonObject.getValue("alerts").jsonObject.getValue("mention").jsonPrimitive.boolean)
                respond(
                    """{"id": "1", "endpoint": "${subscription.getValue("endpoint").jsonPrimitive.content}", "standard": true,
                       "alerts": {"mention": true, "status": false, "reblog": false, "follow": false, "follow_request": false,
                       "favourite": false, "poll": false, "update": false, "admin.sign_up": false, "admin.report": false},
                       "server_key": "${server.serverKey}"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                null
            }
        }

    private fun receiver(mastodon: MockMastodon, config: BotConfig): PushReceiver {
        val responder =
            BotResponder({ _, _, _ -> Attachment.Image(byteArrayOf(1), "alt") }, null, ZoneId.of("Europe/Paris"), { Instant.parse("2026-12-10T10:00:00Z") })
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, InMemoryBotStore())
        return PushReceiver(config, bot)
    }

    @Test
    fun `an enrolled bot answers the mention of a push signed by its server, once`() =
        runBlocking {
            val mastodon = mastodon()
            val config = enroll("test", "example.social", "token", endpoint, PushSdk(mastodon.config))
            assertEquals("https://bot.example.org", config.audience)
            assertEquals(server.serverKey, config.serverKey)
            // the configuration is read back from its JSON, as the Lambda reads its secret
            val receiver = receiver(mastodon, BotConfig.parse(config.toJson()))
            val payload = """{"access_token":"x","preferred_locale":"fr","notification_id":109876,"notification_type":"mention","title":"t","body":"b"}"""
            val body = server.encrypt(PushKeys(config.p256dh, config.auth), payload)

            assertEquals(HttpStatusCode.Created, receiver.receive(server.authorization("https://bot.example.org"), "aes128gcm", body))
            assertEquals(1, mastodon.posted.size)
            // sent again by the server: not answered twice
            assertEquals(HttpStatusCode.Created, receiver.receive(server.authorization("https://bot.example.org"), "aes128gcm", body))
            assertEquals(1, mastodon.posted.size)
        }

    @Test
    fun `a push not signed by the server of the bot, or not decrypted, is refused`() =
        runBlocking {
            val mastodon = mastodon()
            val config = enroll("test", "example.social", "token", endpoint, PushSdk(mastodon.config))
            val receiver = receiver(mastodon, config)
            val body = server.encrypt(PushKeys(config.p256dh, config.auth), """{"notification_id":"109876"}""")

            assertEquals(HttpStatusCode.Unauthorized, receiver.receive(null, "aes128gcm", body))
            assertEquals(HttpStatusCode.Unauthorized, receiver.receive(PushSender().authorization("https://bot.example.org"), "aes128gcm", body))
            assertEquals(HttpStatusCode.Unauthorized, receiver.receive(server.authorization("https://other.example.org"), "aes128gcm", body))
            assertEquals(HttpStatusCode.UnsupportedMediaType, receiver.receive(server.authorization("https://bot.example.org"), "aesgcm", body))
            assertEquals(HttpStatusCode.BadRequest, receiver.receive(server.authorization("https://bot.example.org"), "aes128gcm", body.copyOf(body.size - 1)))
            assertEquals(0, mastodon.posted.size)
        }

    @Test
    fun `the configuration of a bot does not print its secrets, and an invalid id is refused`() =
        runBlocking {
            val config = enroll("test", "example.social", "secret-token", endpoint, PushSdk(mastodon().config))
            assertFalse("secret-token" in config.toString())
            assertFalse(config.privateKey in config.toString())
            assertFailsWith<IllegalArgumentException> { enroll("Not valid", "example.social", "token", endpoint, PushSdk(mastodon().config)) }
            Unit
        }
}
