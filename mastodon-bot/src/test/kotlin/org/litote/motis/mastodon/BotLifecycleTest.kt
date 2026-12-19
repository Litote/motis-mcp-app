package org.litote.motis.mastodon

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BotLifecycleTest {
    private val clock =
        object : Clock() {
            var now: Instant = Instant.ofEpochSecond(1_800_000_000)

            override fun instant(): Instant = now

            override fun getZone(): ZoneId = ZoneId.of("UTC")

            override fun withZone(zone: ZoneId): Clock = this
        }

    private var status: HttpStatusCode = HttpStatusCode.OK
    private var bot: Boolean = true
    private var unreachable: Boolean = false
    private val calls: MutableList<String> = mutableListOf()
    private val removed: MutableList<String> = mutableListOf()
    private val notes: MutableList<Parameters> = mutableListOf()
    private val store: InMemoryBotStore = InMemoryBotStore(clock)

    private val http: HttpClient =
        HttpClient(
            MockEngine { request ->
                calls += "${request.method.value} ${request.url.encodedPath}"
                if (unreachable) error("connection refused")
                if (request.url.encodedPath == "/api/v1/statuses") {
                    notes += parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                }
                if (request.method == HttpMethod.Get) {
                    respond(
                        """{"id":"42","username":"transports","bot":$bot,"source":{"language":"fr","privacy":"public"}}""",
                        status,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else {
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )

    private val lifecycle: SelfServiceLifecycle = SelfServiceLifecycle(http, store) { removed += it }

    private fun config(id: String): BotConfig =
        BotConfig(id, "piaille.fr", "token", "private", "p256dh", "auth", "serverKey", "https://b/bot/push/$id", "42", "cid", "csecret")

    private fun later(duration: Duration) {
        clock.now = clock.now.plus(duration)
    }

    @Test
    fun `the bots of the operator are always active, never checked`() =
        runBlocking {
            lifecycle.active("errance")
            assertEquals(BotState.ACTIVE, lifecycle.check(config("errance")))
            assertEquals(emptyList(), calls)
        }

    @Test
    fun `a bot is checked once an hour, removed when its token is refused`() =
        runBlocking {
            val config = config("s-a")
            lifecycle.active("s-a")
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            status = HttpStatusCode.Unauthorized
            // checked a moment ago: its state kept
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            assertEquals(listOf("GET /api/v1/accounts/verify_credentials"), calls)

            later(SelfServiceLifecycle.CHECK_INTERVAL)
            assertEquals(BotState.REMOVED, lifecycle.check(config))
            assertEquals(listOf("s-a"), removed)
        }

    @Test
    fun `a bot no longer marked as one is paused until it is again`() =
        runBlocking {
            val config = config("s-a")
            lifecycle.active("s-a")
            bot = false
            assertEquals(BotState.PAUSED, lifecycle.check(config))
            assertEquals(BotState.PAUSED, lifecycle.check(config))
            later(SelfServiceLifecycle.CHECK_INTERVAL)
            assertEquals(BotState.PAUSED, lifecycle.check(config))
            // told once, on its account alone, in the language of its posts
            val note = notes.single()
            assertEquals("direct", note["visibility"])
            assertTrue(note["status"].orEmpty().startsWith("Ce compte n'est plus marqué comme automatisé"))
            bot = true
            later(SelfServiceLifecycle.CHECK_INTERVAL)
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            assertEquals(3, calls.count { it.startsWith("GET") })
        }

    @Test
    fun `a bot is kept as it was when its server fails`() =
        runBlocking {
            lifecycle.active("s-a")
            status = HttpStatusCode.ServiceUnavailable
            assertEquals(BotState.ACTIVE, lifecycle.check(config("s-a")))
            assertEquals(emptyList(), removed)
        }

    @Test
    fun `a bot paused stays so while its server cannot be reached, without a note`() =
        runBlocking<Unit> {
            val config = config("s-a")
            lifecycle.active("s-a")
            bot = false
            assertEquals(BotState.PAUSED, lifecycle.check(config))
            unreachable = true
            later(SelfServiceLifecycle.CHECK_INTERVAL)
            assertEquals(BotState.PAUSED, lifecycle.check(config))
            assertEquals(1, notes.size)
            assertEquals(emptyList(), removed)
        }

    @Test
    fun `the lifecycle of the operator keeps every bot active`() =
        runBlocking<Unit> {
            BotLifecycle.ALWAYS_ACTIVE.active("s-a")
            assertEquals(BotState.ACTIVE, BotLifecycle.ALWAYS_ACTIVE.check(config("s-a")))
        }

    @Test
    fun `a bot answering no mention for six months is purged, its subscription removed and its token revoked`() =
        runBlocking {
            val config = config("s-a")
            lifecycle.active("s-a")
            later(SelfServiceLifecycle.IDLE.minus(SelfServiceLifecycle.NOTICE).minusDays(1))
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            assertEquals(emptyList(), notes)
            // a month before its purge: told, once
            later(Duration.ofDays(2))
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            later(SelfServiceLifecycle.CHECK_INTERVAL)
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            assertTrue(notes.single()["status"].orEmpty().startsWith("Je n'ai répondu à aucune mention depuis cinq mois"))
            // a mention answered: six months again
            lifecycle.active("s-a")
            later(SelfServiceLifecycle.IDLE.minusDays(1))
            assertEquals(BotState.ACTIVE, lifecycle.check(config))
            assertEquals(emptyList(), removed)

            later(Duration.ofDays(2))
            assertEquals(BotState.REMOVED, lifecycle.check(config))
            assertEquals(listOf("s-a"), removed)
            assertEquals(listOf("DELETE /api/v1/push/subscription", "POST /oauth/revoke"), calls.takeLast(2))
        }
}
