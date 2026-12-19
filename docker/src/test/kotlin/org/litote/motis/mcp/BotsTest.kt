package org.litote.motis.mcp

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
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
import org.litote.motis.mastodon.Renderer
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class BotsTest {
    private val server: PushSender = PushSender()
    private val dir: File = createTempDirectory("bots").toFile()
    private val renderer: Renderer = Renderer { _, _, _ -> Attachment.Text("Departures") }
    private val payload: String = """{"access_token":"x","notification_id":3,"notification_type":"mention","title":"t","body":"b"}"""

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    // a server refusing at once: the sweep of a bot read from a file fails without waiting
    private fun config(id: String = "test", endpoint: String = "https://bot.example.org/bot/push/$id", host: String = "127.0.0.1:1"): BotConfig =
        runBlocking {
            val keys = WebPushKeys.generate()
            BotConfig(id, host, "token", keys.privateKey, keys.publicKeys.p256dh, keys.publicKeys.auth, server.serverKey, endpoint)
        }

    private fun bots(config: BotConfig, mastodon: MockMastodon): MastodonBots {
        val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), BotResponder(renderer, null, ZoneId.of("UTC")), InMemoryBotStore())
        return MastodonBots(mapOf(config.id to EnrolledBot(config, bot, PushReceiver(config, bot))))
    }

    /** Runs [module] on a server of a free port, with the compression of the MCP server, given to [test]. */
    private fun serve(module: Application.() -> Unit, test: (port: Int) -> Unit) {
        val http =
            embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                install(Compression) { gzip() }
                module()
            }.start()
        try {
            test(runBlocking { http.engine.resolvedConnectors().first().port })
        } finally {
            http.stop()
        }
    }

    private fun push(port: Int, path: String, config: BotConfig, authorization: String = server.authorization("https://bot.example.org")): Int =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Authorization", authorization)
                .header("Content-Encoding", "aes128gcm")
                .POST(HttpRequest.BodyPublishers.ofByteArray(server.encrypt(PushKeys(config.p256dh, config.auth), payload)))
                .build(),
            HttpResponse.BodyHandlers.discarding(),
        ).statusCode()

    @Test
    fun `the configuration directory is read from the environment, with a default`() {
        assertEquals(File(DEFAULT_BOT_CONFIG_DIR), botConfigDir(emptyMap()))
        assertEquals(File(DEFAULT_BOT_CONFIG_DIR), botConfigDir(mapOf("MOTIS_BOT_CONFIG_DIR" to " ")))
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
        File(dir, "bot-e.json").mkdir()

        assertEquals(listOf(valid), botConfigs(dir))
    }

    @Test
    fun `the bots of the environment are the files of its directory, read while the server runs`() =
        runBlocking {
            val env = mapOf("MOTIS_BOT_CONFIG_DIR" to dir.path, "MOTIS_BOT_REQUESTS_PER_HOUR" to "2")
            val bots = mastodonBots(env, renderer, null, InMemoryBotStore())
            assertEquals(emptySet(), bots.bots.keys)

            File(dir, "bot-a.json").writeText(config("a").toJson())
            bots.sweep()
            assertEquals(setOf("a"), bots.bots.keys)
        }

    @Test
    fun `the configuration of a bot is its file, if valid`() =
        runBlocking {
            val configs = DirectoryBotConfigs(dir)
            val valid = config("a")
            File(dir, "bot-a.json").writeText(valid.toJson())
            File(dir, "bot-c.json").writeText(config("c", endpoint = "http://localhost:3001/bot/push/c").toJson())

            assertEquals(valid, configs.config("a"))
            assertNull(configs.config("b"))
            assertNull(configs.config("c"))
            assertEquals(listOf(valid), configs.all())
        }

    @Test
    fun `the server serves the pushes of the bots of its directory, a file added without restart`() {
        val env = mapOf("MOTIS_BOT_CONFIG_DIR" to dir.path)
        val config = config("a")
        serve({ mastodonBots(env, renderer, null) }) { port ->
            assertEquals(404, push(port, "/bot/push/b", config))

            File(dir, "bot-a.json").writeText(config.toJson())
            assertEquals(401, push(port, "/bot/push/a", config, "vapid t=a.b.c, k=x"))
            assertEquals(404, push(port, "/bot/push/other", config))
        }
    }

    @Test
    fun `the pushes of the server of a bot are answered, through the compression of the server`() {
        val config = config()
        val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))

        // no sweep: the pushes only
        serve({ mastodonBots(bots(config, mastodon), InMemoryBotStore(), interval = null) }) { port ->
            assertEquals(401, push(port, "/bot/push/test", config, "vapid t=a.b.c, k=x"))
            assertEquals(404, push(port, "/bot/push/other", config))
            assertEquals(201, push(port, "/bot/push/test", config))
        }
        assertEquals(1, mastodon.posted.size)
    }

    @Test
    fun `the mentions that no push brought are answered by the sweep, at the start then at each interval`() {
        val recent = Instant.now().minusSeconds(60).toString()
        val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon", createdAt = recent)))

        serve({ mastodonBots(bots(config(), mastodon), InMemoryBotStore(), interval = Duration.ofMillis(50)) }) {
            runBlocking {
                withTimeout(10.seconds) { while (mastodon.posted.isEmpty()) delay(20) }
                // answered once, the sweeps going on
                delay(200)
            }
        }
        assertEquals(1, mastodon.posted.size)
    }

    @Test
    fun `the enrolment without its options tells how to use it, with the exit code 2`() {
        assertEquals(2, start(arrayOf("enroll", "--bot", "a"), mapOf("MOTIS_BOT_CONFIG_DIR" to dir.path), Buffer(), Buffer()))
        assertEquals(0, start(arrayOf("--help"), emptyMap(), Buffer(), Buffer()))
    }
}
