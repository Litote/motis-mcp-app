package org.litote.motis.mcp.lambda

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.push.PushKeys
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.BotStore
import org.litote.motis.mastodon.EnrolledBot
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.MockMastodon
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mastodon.PushSender
import org.litote.motis.mastodon.enrolledBots
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BotLambdaTest {
    private val server: PushSender = PushSender()
    private val endpoint: String = "https://bot.example.org/bot/push/test"

    // keys generated for the test, the VAPID key of the mock server as the key of the server
    private fun config(id: String = "test"): BotConfig =
        runBlocking {
            val keys = WebPushKeys.generate()
            BotConfig(
                id = id,
                server = "example.social",
                token = "token",
                privateKey = keys.privateKey,
                p256dh = keys.publicKeys.p256dh,
                auth = keys.publicKeys.auth,
                serverKey = server.serverKey,
                endpoint = endpoint,
            )
        }

    private val responder: BotResponder = BotResponder({ _, _, _ -> Attachment.Text("Departures") }, null, ZoneId.of("UTC"))

    private fun enrolled(config: BotConfig, mastodon: MockMastodon, store: BotStore = InMemoryBotStore()): EnrolledBot {
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, store)
        return EnrolledBot(config, bot, PushReceiver(config, bot))
    }

    private fun lambda(mastodon: MockMastodon = MockMastodon(), store: BotStore = InMemoryBotStore()): Pair<BotLambda, BotConfig> {
        val config = config()
        return BotLambda(mapOf("test" to enrolled(config, mastodon, store))) to config
    }

    /** A store that fails, as DynamoDB down. */
    private class FailingStore : BotStore by InMemoryBotStore() {
        override suspend fun claim(key: String, ttl: Duration): Boolean = error("store down")
    }

    private fun event(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray = byteArrayOf(0, 0, 0)) =
        FunctionUrlEvent(
            FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(method, path)),
            headers = headers,
            body = Base64.getEncoder().encodeToString(body),
            base64Encoded = true,
        )

    private fun push(config: BotConfig, notificationId: String): FunctionUrlEvent {
        val payload = """{"access_token":"x","notification_id":$notificationId,"notification_type":"mention","title":"t","body":"b"}"""
        return event(
            "POST",
            "/bot/push/${config.id}",
            mapOf("authorization" to server.authorization("https://bot.example.org"), "content-encoding" to "aes128gcm"),
            server.encrypt(PushKeys(config.p256dh, config.auth), payload),
        )
    }

    @Test
    fun `the pushes of an unknown bot are sent again later, those to no bot or not posted are not found`() =
        runBlocking {
            val [lambda] = lambda()
            assertEquals(503, lambda.push(event("POST", "/bot/push/other")).statusCode)
            assertEquals(404, lambda.push(event("POST", "/bot/push/Other")).statusCode)
            assertEquals(404, lambda.push(event("GET", "/bot/push/test")).statusCode)
            assertEquals(404, lambda.push(event("POST", "/mcp")).statusCode)
        }

    @Test
    fun `a push of a bot not signed by its server is refused`() =
        runBlocking {
            assertEquals(401, lambda().first.push(event("POST", "/bot/push/test", mapOf("authorization" to "vapid t=a.b.c, k=x"))).statusCode)
        }

    @Test
    fun `a push of its server, in the JSON of a function URL event, is answered`() {
        val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
        val [lambda, config] = lambda(mastodon)

        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(lambdaJson.encodeToString(push(config, "3"))))

        assertEquals(201, response.statusCode)
        assertEquals(1, mastodon.posted.size)
    }

    @Test
    fun `a push that fails is answered as handled, for the sweep to answer it`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            val [lambda, config] = lambda(mastodon, FailingStore())

            assertEquals(201, lambda.push(push(config, "3")).statusCode)
            assertEquals(0, mastodon.posted.size)
        }

    @Test
    fun `the sweep answers the mentions of each bot, a bot failing not stopping the others`() {
        // received a minute ago, not answered by a push
        val recent = Instant.now().minusSeconds(60).toString()
        val answered = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon", createdAt = recent)))
        val failing =
            MockMastodon { request ->
                if (request.url.encodedPath == "/api/v1/notifications") respond("""{"error":"down"}""", HttpStatusCode.ServiceUnavailable) else null
            }
        val lambda =
            BotLambda(
                mapOf(
                    "answered" to enrolled(config("answered"), answered),
                    "failing" to enrolled(config("failing"), failing),
                    "down" to enrolled(config("down"), MockMastodon(mutableMapOf("4" to MockMastodon.mention("4", "Lyon", createdAt = recent))), FailingStore()),
                ),
            )

        assertEquals("{}", lambda.handle("""{"sweep":true}"""))
        assertEquals(1, answered.posted.size)
    }

    @Test
    fun `an event that is neither a push nor a sweep fails`() {
        assertFailsWith<IllegalArgumentException> { lambda().first.handle("""{"feed":"x"}""") }
    }

    @Test
    fun `the event of the alerts is taken, even when they are not offered any more`() {
        assertEquals("{}", lambda().first.handle("""{"alerts":true}"""))
        assertEquals("alerts", BotSettings.of(mapOf("MOTIS_BOT_TABLE" to "bots", "MOTIS_BOT_ALERTS_TABLE" to "alerts")).alertsTable)
    }

    @Test
    fun `the settings of the bots are read from the environment, with defaults`() {
        val defaults = BotSettings.of(mapOf("MOTIS_BOT_TABLE" to "bots"))
        assertEquals(null, defaults.alertsTable)
        assertEquals(emptyList(), defaults.ids)
        assertEquals("/motis/bot/", defaults.parameterPrefix)
        assertEquals(ZoneId.of("Europe/Paris"), defaults.zone)
        assertEquals(MastodonBot.Limits(), defaults.limits)

        val settings =
            BotSettings.of(
                mapOf(
                    "MOTIS_BOTS" to " errance, other ,",
                    "MOTIS_BOT_PARAMETER_PREFIX" to "/x/bot/",
                    "MOTIS_BOT_TABLE" to "bots",
                    "MOTIS_BOT_TIME_ZONE" to "Europe/Berlin",
                    "MOTIS_BOT_REQUESTS_PER_HOUR" to "2",
                    "MOTIS_BOT_IMAGES_PER_30_MINUTES" to "10",
                ),
            )
        assertEquals(listOf("errance", "other"), settings.ids)
        assertEquals("/x/bot/", settings.parameterPrefix)
        assertEquals("bots", settings.table)
        assertEquals(ZoneId.of("Europe/Berlin"), settings.zone)
        assertEquals(MastodonBot.Limits(requestsPerHour = 2, imagesPerWindow = 10), settings.limits)

        assertFailsWith<IllegalStateException> { BotSettings.of(emptyMap()) }
    }

    @Test
    fun `the bots of their configurations are enrolled by their ids`() {
        val bots = enrolledBots(listOf(config("a"), config("b")), responder, InMemoryBotStore(), MastodonBot.Limits())
        assertEquals(setOf("a", "b"), bots.keys)
        assertEquals("b", bots.getValue("b").config.id)
    }
}
