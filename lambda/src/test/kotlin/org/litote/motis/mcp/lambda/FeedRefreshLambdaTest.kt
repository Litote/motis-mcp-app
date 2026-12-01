package org.litote.motis.mcp.lambda

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FeedRefreshLambdaTest {
    /** An empty GTFS-RT feed: its header only (version "2.0"). */
    private val emptyFeed = byteArrayOf(0x0a, 0x05, 0x0a, 0x03, 0x32, 0x2e, 0x30)

    private val store = InMemoryFeedStore()

    private val lambda =
        FeedRefreshLambda(
            SncfFeedRefresher(
                HttpClient(
                    MockEngine { request ->
                        if (request.url.toString() == SncfFeed.ALERTS.url()) respond(emptyFeed) else respond("", HttpStatusCode.NotFound)
                    },
                ),
                userAgent = null,
                store = store,
            ),
        )

    @Test
    fun `the feed of the event is refreshed into the store`() {
        assertEquals("""{"feed":"alerts","bytes":7}""", lambda.handle("""{"feed":"alerts"}"""))

        assertContentEquals(emptyFeed, runBlocking { store.read(SncfFeed.ALERTS.key) }!!.bytes)
    }

    @Test
    fun `a feed failing or unknown fails the invocation`() {
        assertFailsWith<IllegalStateException> { lambda.handle("""{"feed":"trip-updates"}""") }
        assertFailsWith<IllegalArgumentException> { lambda.handle("""{"feed":"unknown"}""") }

        assertNull(runBlocking { store.read(SncfFeed.TRIP_UPDATES.key) })
    }
}
