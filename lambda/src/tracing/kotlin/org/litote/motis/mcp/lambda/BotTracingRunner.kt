package org.litote.motis.mcp.lambda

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
import org.litote.motis.mastodon.MockMastodon
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mastodon.PushSender
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Instant
import java.time.ZoneId
import java.util.Base64

/**
 * Replays the requests of a Mastodon server through the handler of the bots (a push, then a sweep), against a mock of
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
                    "3" to MockMastodon.mention("3", "Lille.Paris", author = MockMastodon.account("eve", "eve@other.social"), createdAt = now),
                ),
            )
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
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, InMemoryBotStore())
        val lambda = BotLambda(mapOf(config.id to EnrolledBot(BotConfig.parse(config.toJson()), bot, PushReceiver(config, bot))))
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
        println("posted ${mastodon.posted.size} replies, ${mastodon.requests.count { it.url.encodedPath == "/api/v2/media" }} images")
    }
}
