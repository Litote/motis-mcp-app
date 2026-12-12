package org.litote.motis.mcp

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class UpstreamLimitsTest {
    @Test
    fun `the calls to a data source run 16 at once and end within their timeout`() {
        val client = OkHttpClient.Builder().upstreamLimits(25.seconds).build()

        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(25_000, client.callTimeoutMillis)
        assertEquals(10_000, client.readTimeoutMillis)
    }

    @Test
    fun `the server of a real-time feed may be silent longer than the default of OkHttp, within the time of its call`() {
        val client = OkHttpClient.Builder().upstreamLimits(FEED_CALL_TIMEOUT, FEED_READ_TIMEOUT).build()

        assertEquals(20_000, client.readTimeoutMillis)
        assert(FEED_READ_TIMEOUT < FEED_CALL_TIMEOUT)
    }

    @Test
    fun `MOTIS may take the whole time of its call to answer, not only the 10 s of OkHttp`() {
        val client = OkHttpClient.Builder().upstreamLimits(MOTIS_CALL_TIMEOUT, MOTIS_CALL_TIMEOUT).build()

        assertEquals(50_000, client.callTimeoutMillis)
        assertEquals(50_000, client.readTimeoutMillis)
    }

    @Test
    fun `the calls to MOTIS have more time than those of the real-time feeds, within the 60 s of the Lambda`() {
        assert(MOTIS_CALL_TIMEOUT > FEED_CALL_TIMEOUT)
        assert(MOTIS_CALL_TIMEOUT < 60.seconds)
    }
}

class RoutingLimitsTest {
    @Test
    fun `the journeys are asked to MOTIS 2 at once, Transitous answering a third one with a 429`() =
        runBlocking {
            val inFlight = AtomicInteger()
            val most = AtomicInteger()
            val motis =
                MockMotis {
                    most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    delay(50)
                    inFlight.decrementAndGet()
                    respondJson(fixture("plan"))
                }
            val gateway = MotisGateway(MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine), repairShapes = false)

            // different journeys: not shared by the cache of the minute
            List(5) { i -> async { gateway.plan(PlanQuery(from = "a$i", to = "b")) } }.awaitAll()

            assertEquals(5, motis.requests.size)
            assertEquals(2, most.get())
        }
}
