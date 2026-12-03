package org.litote.motis.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.http.takeFrom
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class CallStatsTest {
    @Test
    fun `the summary gives the calls by endpoint, the longest first, and the hits by cache`() {
        val stats = CallStats()
        stats.upstream("geocode", 120.milliseconds)
        stats.upstream("stoptimes", 500.milliseconds)
        stats.upstream("stoptimes", 700.milliseconds)
        stats.cache("stationLines", hit = false)
        stats.cache("geocode", hit = true)
        stats.cache("geocode", hit = false)

        assertEquals("upstream=3 [stoptimes 2×600ms max 700ms, geocode 120ms] cache [geocode 1/2, stationLines 0/1]", stats.summary())
    }

    @Test
    fun `one line by endpoint with its calls, total and longest duration`() {
        val stats = CallStats()
        stats.upstream("stoptimes", 500.milliseconds)
        stats.upstream("stoptimes", 700.milliseconds)
        stats.upstream("map/routes", 120.milliseconds)
        stats.cache("geocode", hit = true)

        assertEquals(
            listOf(
                "map/routes for departures: 1 calls 120 ms max 120 ms",
                "stoptimes for departures: 2 calls 1200 ms max 700 ms",
            ),
            stats.endpointLines("departures"),
        )
        assertEquals(emptyList(), CallStats().endpointLines("departures"))
    }

    @Test
    fun `the summary of a call without calls nor caches`() {
        assertEquals("upstream=0", CallStats().summary())
    }

    @Test
    fun `the lookups of a named cache are counted in the call`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, TestTimeSource(), name = "test")
            val stats = CallStats()

            withContext(stats) {
                cache.getOrPut("a") { "1" }
                cache.getOrPut("a") { "2" }
                cache.getOrPut("b") { "3" }
            }

            assertEquals("upstream=0 cache [test 1/3]", stats.summary())
        }

    @Test
    fun `the requests of a measured client are counted by endpoint`() =
        runBlocking {
            val client = HttpClient(MockEngine { respondOk("{}") }).measured(::motisEndpoint)
            val stats = CallStats()

            withContext(stats) {
                client.get("https://api.transitous.org/api/v6/stoptimes?stopId=x")
                client.get("https://api.transitous.org/api/experimental/map/routes")
            }
            // outside a tool call: not measured, no failure
            client.get("https://api.transitous.org/api/v1/geocode")

            val summary = stats.summary()
            assertTrue(summary.startsWith("upstream=2 ["), summary)
            assertTrue("stoptimes " in summary && "map/routes " in summary, summary)
        }

    @Test
    fun `the name of a MOTIS endpoint is its path without the API version`() {
        fun endpoint(target: String) = motisEndpoint(HttpRequestBuilder().apply { url.takeFrom(target) })

        assertEquals("plan", endpoint("https://api.transitous.org/api/v6/plan"))
        assertEquals("map/route-details", endpoint("https://api.transitous.org/api/experimental/map/route-details"))
        assertEquals("geocode", endpoint("http://localhost:8080/motis/api/v1/geocode"))
    }
}
