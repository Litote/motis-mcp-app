package org.litote.motis.mcp.lambda

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.push.PushKeys
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.EnrolledBot
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.MockMastodon
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mastodon.PushSender
import org.litote.motis.mastodon.alerts.Alert
import org.litote.motis.mastodon.alerts.AlertCommands
import org.litote.motis.mastodon.alerts.AlertRunner
import org.litote.motis.mastodon.alerts.FollowedStop
import org.litote.motis.mastodon.alerts.FollowedTrain
import org.litote.motis.mastodon.alerts.InMemoryAlertStore
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.render.SharedImages.Attachment
import org.litote.motis.mcp.tools.TrainTracker
import java.time.Instant
import java.time.ZoneId
import java.util.Base64

/**
 * Replays the requests of a Mastodon server through the handler of the bots (a push, a sweep, then the alerts), against a mock of
 * the server, so that the native-image agent records the metadata of mastodon-ktor-sdk (the serializers of its models,
 * looked up by reflection) and of the Web Push decryption (`./gradlew :lambda:tracingBot -Pagent`). The results are
 * stubbed: the tools are traced by `tracing`.
 */
fun main() {
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    runBlocking {
        val now = Instant.now().minusSeconds(60).toString()
        val mastodon =
            MockMastodon(
                mutableMapOf(
                    "1" to MockMastodon.mention("1", "aide", createdAt = now),
                    "2" to MockMastodon.mention("2", "Avignon TGV<br />demain 8h", author = MockMastodon.account("bob", "bob@other.social"), createdAt = now),
                    "4" to MockMastodon.mention("4", "/alertes", visibility = "direct", author = MockMastodon.account("dan", "dan@other.social"), createdAt = now),
                    "3" to MockMastodon.mention("3", "Lille.Paris", author = MockMastodon.account("eve", "eve@other.social"), createdAt = now),
                ),
            ) { request ->
                // the request of the alert deleted: the error of the server is read, the message sent alone
                val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
                if (request.url.encodedPath != "/api/v1/statuses" || "\"s9\"" !in body) return@MockMastodon null
                respond("""{"error":"Record not found"}""", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        val server = PushSender()
        val keys = WebPushKeys.generate()
        val endpoint = "https://bot.example.org/bot/push/tracing"
        val config = BotConfig("tracing", "example.social", "token", keys.privateKey, keys.publicKeys.p256dh, keys.publicKeys.auth, server.serverKey, endpoint)
        // an image for the departures (the media upload), the text alternative for the journeys
        val responder =
            BotResponder(
                { view, _, _ -> if (view == "departures") Attachment.Image(byteArrayOf(1, 2, 3), "Departures\n08:00 TGV", ZoneId.of("Europe/Paris")) else Attachment.Text("Lille → Paris\n08:00 → 09:02") },
                publicUrl = "https://errance.example.org",
                zone = ZoneId.of("Europe/Paris"),
            )
        val zone = ZoneId.of("Europe/Paris")
        val alerts = InMemoryAlertStore()
        val state = InMemoryBotStore()
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, state, alerts = AlertCommands(alerts, responder, zone))
        // an alert due, of a train gone: told so, in a direct message
        val tracker = TrainTracker { throw MotisToolException("trip not found", ToolErrorKind.NOT_FOUND) }
        val paris = FollowedStop("Paris", "paris", Instant.now().epochSecond, "Europe/Paris")
        val followed = FollowedTrain("8414", "trip", origin = paris, destination = paris.copy(name = "Bordeaux"), misses = 2)
        val past = Instant.now().minusSeconds(60)
        alerts.create(Alert(config.id, "fay@other.social", 1, "s9", "fr", past, past, Instant.now().plusSeconds(3600), followed))
        val bots = MastodonBots(mapOf(config.id to EnrolledBot(BotConfig.parse(config.toJson()), bot, PushReceiver(config, bot))))
        val lambda = BotLambda(bots, alerts = AlertRunner(alerts, state, responder, tracker, zone))
        val payload = """{"access_token":"x","notification_id":1,"notification_type":"mention","title":"t","body":"b"}"""
        val push =
            FunctionUrlEvent(
                FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http("POST", "/bot/push/${config.id}")),
                headers = mapOf("authorization" to server.authorization("https://bot.example.org"), "content-encoding" to "aes128gcm"),
                body = Base64.getEncoder().encodeToString(server.encrypt(PushKeys(config.p256dh, config.auth), payload)),
                base64Encoded = true,
            )
        println("push -> ${lambda.handle(lambdaJson.encodeToString(push))}")
        println("sweep -> ${lambda.handle("""{"sweep":true}""")}")
        println("alerts -> ${lambda.handle("""{"alerts":true}""")}")
        println("posted ${mastodon.posted.size} replies, ${mastodon.requests.count { it.url.encodedPath == "/api/v2/media" }} images")
    }
}
