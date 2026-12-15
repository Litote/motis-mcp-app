package org.litote.motis.mcp

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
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
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BotsTest {
    private val server: PushSender = PushSender()
    private val dir: File = createTempDirectory("bots").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun config(id: String = "test", endpoint: String = "https://bot.example.org/bot/push/$id"): BotConfig =
        runBlocking {
            val keys = WebPushKeys.generate()
            BotConfig(id, "example.social", "token", keys.privateKey, keys.publicKeys.p256dh, keys.publicKeys.auth, server.serverKey, endpoint)
        }

    @Test
    fun `the configuration directory is read from the environment, with a default`() {
        assertEquals(File(DEFAULT_BOT_CONFIG_DIR), botConfigDir(emptyMap()))
        assertEquals(File("/x"), botConfigDir(mapOf("MOTIS_BOT_CONFIG_DIR" to "/x")))
    }

    @Test
    fun `the bots are the valid files bot-id json of the directory, none without it`() {
        assertEquals(emptyList(), botConfigs(File(dir, "missing")))

        val valid = config("a")
        File(dir, "bot-a.json").writeText(valid.toJson())
        File(dir, "bot-b.json").writeText("{not json")
        File(dir, "bot-c.json").writeText(config("c", endpoint = "http://localhost:3001/bot/push/c").toJson())
        File(dir, "other.json").writeText(config("d").toJson())

        assertEquals(listOf(valid), botConfigs(dir))
    }

    @Test
    fun `the pushes of the server of a bot are answered, through the compression of the server`() {
        val config = config()
        val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
        val responder = BotResponder({ _, _, _ -> Attachment.Text("Departures") }, null, ZoneId.of("UTC"))
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, InMemoryBotStore())
        val bots = MastodonBots(mapOf(config.id to EnrolledBot(config, bot, PushReceiver(config, bot))))
        val payload = """{"access_token":"x","notification_id":3,"notification_type":"mention","title":"t","body":"b"}"""

        val http = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(Compression) { gzip() }
            // no sweep: the pushes only
            mastodonBots(bots, InMemoryBotStore(), interval = null)
        }.start()
        try {
            val port = runBlocking { http.engine.resolvedConnectors().first().port }
            val client = HttpClient.newHttpClient()

            fun push(path: String, authorization: String): Int =
                client.send(
                    HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                        .header("Authorization", authorization)
                        .header("Content-Encoding", "aes128gcm")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(server.encrypt(PushKeys(config.p256dh, config.auth), payload)))
                        .build(),
                    HttpResponse.BodyHandlers.discarding(),
                ).statusCode()

            assertEquals(401, push("/bot/push/test", "vapid t=a.b.c, k=x"))
            assertEquals(404, push("/bot/push/other", server.authorization("https://bot.example.org")))
            assertEquals(201, push("/bot/push/test", server.authorization("https://bot.example.org")))
        } finally {
            http.stop()
        }
        assertEquals(1, mastodon.posted.size)
    }
}
