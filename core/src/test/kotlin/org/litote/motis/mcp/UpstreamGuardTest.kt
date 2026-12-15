package org.litote.motis.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpstreamGuardTest {
    private var now: Long = 1_000_000L
    private val logs: MutableList<String> = mutableListOf()
    private val requests: AtomicInteger = AtomicInteger()
    private val sent: Int get() = requests.get()
    private var gate: CompletableDeferred<Unit>? = null
    private val answers: ArrayDeque<() -> Pair<HttpStatusCode, String?>> = ArrayDeque<() -> Pair<HttpStatusCode, String?>>()

    private val client: HttpClient =
        UpstreamGuard("MOTIS", ::motisEndpoint, clock = { now }, log = { logs += it })
            .install(
                HttpClient(
                    MockEngine {
                        requests.incrementAndGet()
                        gate?.await()
                        val (status, retryAfter) = synchronized(answers) { answers.removeFirstOrNull() }?.invoke() ?: (HttpStatusCode.OK to null)
                        respond("{}", status, retryAfter?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf())
                    },
                ),
            )

    private fun answer(status: HttpStatusCode, retryAfter: String? = null) {
        answers += { status to retryAfter }
    }

    private suspend fun stoptimes() = client.get("https://api.transitous.org/api/v6/stoptimes?stopId=x")

    private suspend fun plan() = client.get("https://api.transitous.org/api/v6/plan?fromPlace=a&toPlace=b")

    @Test
    fun `a 429 pauses the calls for its Retry-After, without sending them`() =
        runBlocking {
            answer(HttpStatusCode.TooManyRequests, "120")
            assertEquals(429, stoptimes().status.value)

            now += 60_000
            val paused = assertFailsWith<UpstreamPausedException> { stoptimes() }
            assertEquals(60, paused.retryAfterSeconds)
            assertEquals(1, sent)

            now += 60_000
            assertEquals(200, stoptimes().status.value)
            assertEquals(2, sent)
            assertEquals(
                listOf(
                    "UPSTREAM_ERROR: MOTIS stoptimes: HTTP status 429",
                    "UPSTREAM_PAUSED: MOTIS stoptimes answered HTTP status 429: stoptimes calls paused for 120 s",
                ),
                logs,
            )
        }

    @Test
    fun `a 429 without Retry-After pauses its endpoint only, for a moment`() =
        runBlocking {
            answer(HttpStatusCode.TooManyRequests)
            assertEquals(429, plan().status.value)

            val stats = CallStats()
            withContext(stats) { assertFailsWith<UpstreamPausedException> { plan() } }
            assertEquals(DEFAULT_RATE_LIMIT_PAUSE.inWholeSeconds, stats.pausedSeconds)
            assertEquals(200, stoptimes().status.value)

            now += DEFAULT_RATE_LIMIT_PAUSE.inWholeMilliseconds
            assertEquals(200, plan().status.value)
            assertEquals("UPSTREAM_PAUSED: MOTIS plan answered HTTP status 429: plan calls paused for 10 s", logs.last())
        }

    @Test
    fun `a 503 with a Retry-After pauses all the endpoints`() =
        runBlocking {
            answer(HttpStatusCode.ServiceUnavailable, "60")
            stoptimes()

            assertFailsWith<UpstreamPausedException> { plan() }
            assertEquals("UPSTREAM_PAUSED: MOTIS stoptimes answered HTTP status 503: calls paused for 60 s", logs.last())
        }

    @Test
    fun `a 503 with a Retry-After of 0 pauses the calls for the default pause`() =
        runBlocking {
            answer(HttpStatusCode.ServiceUnavailable, "0")
            stoptimes()

            now += DEFAULT_UPSTREAM_PAUSE.inWholeMilliseconds - 1
            assertFailsWith<UpstreamPausedException> { stoptimes() }
            now += 1
            assertEquals(200, stoptimes().status.value)
            assertEquals("UPSTREAM_PAUSED: MOTIS stoptimes answered HTTP status 503: calls paused for 30 s", logs.last())
        }

    @Test
    fun `a 503 without Retry-After is a failure that does not pause the calls`() =
        runBlocking {
            answer(HttpStatusCode.ServiceUnavailable)
            assertEquals(503, stoptimes().status.value)
            assertEquals(200, stoptimes().status.value)

            assertEquals(listOf("UPSTREAM_ERROR: MOTIS stoptimes: HTTP status 503"), logs)
        }

    @Test
    fun `a Retry-After is bounded by the longest pause, even too large for the milliseconds`() =
        runBlocking {
            for (retryAfter in listOf("86400", "9300000000000000")) {
                answer(HttpStatusCode.TooManyRequests, retryAfter)
                stoptimes()
                now += MAX_UPSTREAM_PAUSE.inWholeMilliseconds - 1
                assertFailsWith<UpstreamPausedException> { stoptimes() }
                now += 1
                assertEquals(200, stoptimes().status.value)
            }
        }

    @Test
    fun `the other failures are logged without a pause, not the errors of MOTIS`() =
        runBlocking {
            answer(HttpStatusCode.BadGateway)
            answer(HttpStatusCode.GatewayTimeout)
            // MOTIS answers a request it cannot handle with a 500 and an error body: not a server down
            answer(HttpStatusCode.InternalServerError)
            answer(HttpStatusCode.NotFound)
            assertEquals(502, stoptimes().status.value)
            assertEquals(504, stoptimes().status.value)
            assertEquals(500, stoptimes().status.value)
            assertEquals(404, stoptimes().status.value)
            assertEquals(200, stoptimes().status.value)

            assertEquals(listOf("UPSTREAM_ERROR: MOTIS stoptimes: HTTP status 502", "UPSTREAM_ERROR: MOTIS stoptimes: HTTP status 504"), logs)
        }

    @Test
    fun `a request without response is logged, its exception as the cause`() =
        runBlocking {
            answers += { throw IOException("connection reset") }
            val failure = assertFailsWith<UpstreamUnansweredException> { stoptimes() }

            assertIs<IOException>(failure.cause)
            assertEquals(listOf("UPSTREAM_ERROR: MOTIS stoptimes: no response (IOException)"), logs)
        }

    @Test
    fun `concurrent answers of a pause start it once, the longest kept`() =
        runBlocking {
            gate = CompletableDeferred()
            answer(HttpStatusCode.TooManyRequests, "60")
            answer(HttpStatusCode.TooManyRequests, "10")
            val calls = List(2) { async { stoptimes() } }
            while (sent < 2) yield()
            gate!!.complete(Unit)
            calls.awaitAll()

            assertEquals(1, logs.count { it.startsWith(UPSTREAM_PAUSED_MARKER) })
            now += 59_000
            assertEquals(1, assertFailsWith<UpstreamPausedException> { stoptimes() }.retryAfterSeconds)
        }

    @Test
    fun `a Retry-After is read in seconds or as an HTTP date`() {
        val now = 1_700_000_000_000L
        assertEquals(30_000, UpstreamGuard.retryAfterMillis(" 30 ", now))
        assertEquals(15_000, UpstreamGuard.retryAfterMillis("Tue, 14 Nov 2023 22:13:35 GMT", now))
        assertEquals(0, UpstreamGuard.retryAfterMillis("Tue, 14 Nov 2023 22:00:00 GMT", now))
        assertNull(UpstreamGuard.retryAfterMillis("-5", now))
        assertNull(UpstreamGuard.retryAfterMillis("later", now))
    }

    @Test
    fun `a paused call of the MOTIS client is a tool error asking to retry`() =
        runBlocking {
            val motis = MockMotis { respond("", HttpStatusCode.TooManyRequests) }
            val gateway = MotisGateway(MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine))
            val stats = CallStats()

            withContext(stats) {
                assertFailsWith<MotisToolException> { gateway.health() }
                val error = assertFailsWith<MotisUnavailableException> { gateway.health() }
                assertEquals(ToolErrorKind.UNAVAILABLE, error.kind)
                assertEquals(DEFAULT_RATE_LIMIT_PAUSE.inWholeSeconds, error.retryAfterSeconds)
            }
            // the paused call is not sent, nor measured
            assertEquals(1, motis.requests.size)
            assertEquals("upstream=1", stats.summary().substringBefore(" ["))
            assertTrue(stats.summary().contains(" paused=${DEFAULT_RATE_LIMIT_PAUSE.inWholeSeconds}s"), stats.summary())
        }
}
