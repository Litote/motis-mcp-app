package org.litote.motis.mastodon

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.push.PushKeys
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class MastodonBotsTest {
    private val server: PushSender = PushSender()
    private val responder: BotResponder = BotResponder({ _, _, _ -> Attachment.Text("Departures") }, null, ZoneId.of("UTC"))
    private val payload: String = """{"access_token":"x","notification_id":3,"notification_type":"mention","title":"t","body":"b"}"""

    private val clock =
        object : Clock() {
            var now: Instant = Instant.ofEpochSecond(1_800_000_000)

            override fun instant(): Instant = now

            override fun getZone(): ZoneId = ZoneId.of("UTC")

            override fun withZone(zone: ZoneId): Clock = this
        }

    /** The configurations of a store changed by the tests, its reads counted, failing while [down]. */
    private class Store : BotConfigs {
        val configs: MutableMap<String, BotConfig> = mutableMapOf()
        val reads: MutableList<String> = mutableListOf()
        var down: Boolean = false

        override suspend fun config(id: String): BotConfig? {
            reads += id
            check(!down) { "store down" }
            return configs[id]
        }

        override suspend fun all(): List<BotConfig> {
            check(!down) { "store down" }
            return configs.values.toList()
        }
    }

    private fun config(id: String): BotConfig =
        runBlocking {
            val keys = WebPushKeys.generate()
            BotConfig(id, "example.social", "token", keys.privateKey, keys.publicKeys.p256dh, keys.publicKeys.auth, server.serverKey, "https://bot.example.org/bot/push/$id")
        }

    /** The bots of [store], each answering through the mock server of its id in [servers] (an empty one otherwise). */
    private fun bots(store: Store, servers: Map<String, MockMastodon> = emptyMap()): MastodonBots =
        MastodonBots(store, clock) { config ->
            val mastodon = servers[config.id] ?: MockMastodon()
            val bot = MastodonBot(config.id, ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, InMemoryBotStore())
            EnrolledBot(config, bot, PushReceiver(config, bot))
        }

    private suspend fun MastodonBots.push(config: BotConfig, authorization: String = server.authorization("https://bot.example.org")): HttpStatusCode =
        push(config.id, authorization, "aes128gcm", server.encrypt(PushKeys(config.p256dh, config.auth), payload))

    @Test
    fun `a bot stored while the bots run answers its pushes, without restart`() =
        runBlocking {
            val store = Store()
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            val bots = bots(store, mapOf("a" to mastodon))
            val a = config("a")
            assertEquals(HttpStatusCode.NotFound, bots.push(a))

            store.configs["a"] = a
            clock.now = clock.now.plus(MastodonBots.MISSING_TTL)
            assertEquals(HttpStatusCode.Created, bots.push(a))
            assertEquals(1, mastodon.posted.size)
            assertEquals(setOf("a"), bots.bots.keys)
        }

    @Test
    fun `an id without configuration is read again only after a while, an id that cannot be one never`() =
        runBlocking {
            val store = Store()
            val bots = bots(store)
            val a = config("a")

            repeat(3) { assertEquals(HttpStatusCode.NotFound, bots.push(a)) }
            assertEquals(listOf("a"), store.reads)

            assertEquals(HttpStatusCode.NotFound, bots.push("../a", null, null, ByteArray(0)))
            assertEquals(HttpStatusCode.NotFound, bots.push("A", null, null, ByteArray(0)))
            assertEquals(listOf("a"), store.reads)

            clock.now = clock.now.plus(MastodonBots.MISSING_TTL)
            assertEquals(HttpStatusCode.NotFound, bots.push(a))
            assertEquals(listOf("a", "a"), store.reads)
        }

    @Test
    fun `a bot loaded is not read again at each push`() =
        runBlocking {
            val store = Store()
            val a = config("a")
            store.configs["a"] = a
            val bots = bots(store)

            repeat(3) { assertEquals(HttpStatusCode.Unauthorized, bots.push(a, "vapid t=a.b.c, k=x")) }
            assertEquals(listOf("a"), store.reads)
        }

    @Test
    fun `a push is answered 503 while the configurations cannot be read, for its server to send it again`() =
        runBlocking {
            val store = Store()
            val a = config("a")
            store.configs["a"] = a
            store.down = true
            val bots = bots(store)

            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(a))
            store.down = false
            assertEquals(HttpStatusCode.Unauthorized, bots.push(a, "vapid t=a.b.c, k=x"))
        }

    @Test
    fun `a configuration stored under the id of another bot is left out`() =
        runBlocking {
            val store = Store()
            store.configs["a"] = config("b")
            assertEquals(HttpStatusCode.NotFound, bots(store).push(config("a")))
        }

    @Test
    fun `each sweep reads the configurations again, the bots added, changed and removed with them`() =
        runBlocking {
            val recent = Instant.now().minusSeconds(60).toString()
            val store = Store()
            val a = config("a")
            store.configs["a"] = a
            val servers = mapOf("b" to MockMastodon(mutableMapOf("4" to MockMastodon.mention("4", "Lyon", createdAt = recent))))
            val bots = bots(store, servers)

            bots.sweep()
            assertEquals(setOf("a"), bots.bots.keys)
            val loaded = bots.bots.getValue("a")

            store.configs["b"] = config("b")
            bots.sweep()
            assertEquals(setOf("a", "b"), bots.bots.keys)
            assertEquals(1, servers.getValue("b").posted.size)
            // unchanged: the same bot, its decryptor kept
            assertEquals(loaded, bots.bots.getValue("a"))

            // enrolled again: new keys
            val again = config("a")
            store.configs["a"] = again
            store.configs.remove("b")
            bots.sweep()
            assertEquals(setOf("a"), bots.bots.keys)
            assertEquals(again, bots.bots.getValue("a").config)
            assertEquals(HttpStatusCode.NotFound, bots.push(config("b")))
        }

    @Test
    fun `the sweep goes on with the bots already loaded while the configurations cannot be read`() =
        runBlocking {
            val recent = Instant.now().minusSeconds(60).toString()
            val store = Store()
            store.configs["a"] = config("a")
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon", createdAt = recent)))
            val bots = bots(store, mapOf("a" to mastodon))
            assertEquals(HttpStatusCode.Unauthorized, bots.push(store.configs.getValue("a"), "vapid t=a.b.c, k=x"))

            store.down = true
            bots.sweep()
            assertEquals(setOf("a"), bots.bots.keys)
            assertEquals(1, mastodon.posted.size)
        }

    @Test
    fun `fixed bots are those given`() =
        runBlocking {
            val a = config("a")
            val bot = MastodonBot("a", ReadSdk(MockMastodon().config), SendSdk(MockMastodon().config), responder, InMemoryBotStore())
            val bots = MastodonBots(mapOf("a" to EnrolledBot(a, bot, PushReceiver(a, bot))))
            assertEquals(HttpStatusCode.Unauthorized, bots.push(a, "vapid t=a.b.c, k=x"))
            assertEquals(HttpStatusCode.NotFound, bots.push(config("b")))
            assertEquals(Duration.ofMinutes(15), MastodonBots.MISSING_TTL)
        }
}
