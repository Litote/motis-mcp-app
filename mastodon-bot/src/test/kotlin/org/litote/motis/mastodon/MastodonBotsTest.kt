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
        var reads: Int = 0
        var down: Boolean = false

        override suspend fun all(): List<BotConfig> {
            reads++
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
    private fun bots(store: Store, servers: Map<String, MockMastodon> = emptyMap(), lifecycle: BotLifecycle = BotLifecycle.ALWAYS_ACTIVE): MastodonBots =
        MastodonBots(store, clock, lifecycle) { config ->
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
            // not known yet: sent again by its server, which a 404 would make drop the subscription
            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(a))

            store.configs["a"] = a
            clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            assertEquals(HttpStatusCode.Created, bots.push(a))
            assertEquals(1, mastodon.posted.size)
            assertEquals(setOf("a"), bots.bots.keys)
        }

    @Test
    fun `pushes to bots not known read the configurations once a minute at most, whatever their ids, never for an id that cannot be one`() =
        runBlocking {
            val store = Store()
            val bots = bots(store)

            listOf("a", "b", "c", "d").forEach { assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(config(it))) }
            assertEquals(1, store.reads)

            assertEquals(HttpStatusCode.NotFound, bots.push("../a", null, null, ByteArray(0)))
            assertEquals(HttpStatusCode.NotFound, bots.push("A", null, null, ByteArray(0)))
            assertEquals(1, store.reads)

            clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(config("e")))
            assertEquals(2, store.reads)
        }

    @Test
    fun `a bot loaded is not read again at each push`() =
        runBlocking {
            val store = Store()
            val a = config("a")
            store.configs["a"] = a
            val bots = bots(store)

            repeat(3) {
                assertEquals(HttpStatusCode.Unauthorized, bots.push(a, "vapid t=a.b.c, k=x"))
                clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            }
            assertEquals(1, store.reads)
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
            clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            assertEquals(HttpStatusCode.Unauthorized, bots.push(a, "vapid t=a.b.c, k=x"))
        }

    @Test
    fun `a configuration whose id cannot be one is left out`() =
        runBlocking {
            val store = Store()
            store.configs["x"] = config("x").copy(id = "../x")
            val bots = bots(store)
            bots.sweep()
            assertEquals(emptySet(), bots.bots.keys)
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
            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(config("b")))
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
            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(config("b")))
            assertEquals(Duration.ofMinutes(1), MastodonBots.READ_INTERVAL)
        }

    @Test
    fun `a reload reads the configurations at once, a bot installed again taken with its new keys`() =
        runBlocking {
            val store = Store()
            val a = config("a")
            store.configs["a"] = a
            val bots = bots(store)
            bots.sweep()
            val again = config("a")
            store.configs["a"] = again
            bots.reload()
            assertEquals(2, store.reads)
            assertEquals(again, bots.bots.getValue("a").config)
        }

    @Test
    fun `a push not decrypted reads the configurations again, a bot installed again by another instance answered with its new keys`() =
        runBlocking {
            val store = Store()
            val old = config("a")
            store.configs["a"] = old
            val bots = bots(store, mapOf("a" to MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))))
            assertEquals(HttpStatusCode.Created, bots.push(old))

            val again = config("a")
            store.configs["a"] = again
            // read a moment ago: sent again later, rather than its subscription dropped by a 4xx
            assertEquals(HttpStatusCode.ServiceUnavailable, bots.push(again))
            assertEquals(1, store.reads)
            clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            assertEquals(HttpStatusCode.Created, bots.push(again))
            assertEquals(2, store.reads)

            // not decrypted with the configuration as it is
            clock.now = clock.now.plus(MastodonBots.READ_INTERVAL)
            assertEquals(HttpStatusCode.BadRequest, bots.push(old))
            assertEquals(3, store.reads)
        }

    /** The states of the bots, as set by the tests, the checks counted. */
    private class States : BotLifecycle {
        val states: MutableMap<String, BotState> = mutableMapOf()
        val checked: MutableList<String> = mutableListOf()

        override suspend fun check(config: BotConfig): BotState {
            checked += config.id
            return states[config.id] ?: BotState.ACTIVE
        }

        override suspend fun active(id: String) {}
    }

    @Test
    fun `a bot paused ignores its mentions, a bot removed is forgotten`() =
        runBlocking {
            val store = Store()
            val a = config("a")
            val b = config("b")
            store.configs += mapOf("a" to a, "b" to b)
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            val states = States()
            val bots = bots(store, mapOf("a" to mastodon, "b" to mastodon), states)
            states.states["a"] = BotState.PAUSED
            states.states["b"] = BotState.REMOVED
            bots.sweep()
            assertEquals(listOf("a", "b"), states.checked.sorted())
            assertEquals(0, mastodon.posted.size)
            assertEquals(setOf("a"), bots.bots.keys)

            // taken, not answered: a 4xx would make its server drop the subscription
            assertEquals(HttpStatusCode.Created, bots.push(a))
            assertEquals(0, mastodon.posted.size)
            states.states["a"] = BotState.ACTIVE
            assertEquals(HttpStatusCode.Created, bots.push(a))
            assertEquals(1, mastodon.posted.size)
        }

    @Test
    fun `a bot whose state cannot be checked answers its mentions`() =
        runBlocking<Unit> {
            val store = Store()
            val a = config("a")
            store.configs += mapOf("a" to a)
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            val failing =
                object : BotLifecycle {
                    override suspend fun check(config: BotConfig): BotState = error("store down")

                    override suspend fun active(id: String) = error("store down")
                }
            val bots = bots(store, mapOf("a" to mastodon), failing)
            assertEquals(HttpStatusCode.Created, bots.push(a))
            assertEquals(1, mastodon.posted.size)
            assertEquals(setOf("a"), bots.bots.keys)
        }
}
