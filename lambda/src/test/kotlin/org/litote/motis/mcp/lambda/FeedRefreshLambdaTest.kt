package org.litote.motis.mcp.lambda

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.InMemorySncfTrainStore
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher
import org.litote.motis.mcp.realtime.sncf.SncfTrainPublisher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant

class FeedRefreshLambdaTest {
    /** An empty GTFS-RT feed: its header only (version "2.0", timestamp 1800000000). */
    private val emptyFeed = byteArrayOf(0x0a, 0x0b, 0x0a, 0x03, 0x32, 0x2e, 0x30, 0x18, 0x80.toByte(), 0xa4.toByte(), 0xa7.toByte(), 0xda.toByte(), 0x06)

    /** A minute after the time of [emptyFeed]. */
    private val clock =
        object : Clock {
            override fun now(): Instant = Instant.fromEpochSeconds(1_800_000_060)
        }

    private val trains = InMemorySncfTrainStore()

    private val lambda =
        FeedRefreshLambda(
            SncfFeedRefresher(
                HttpClient(
                    MockEngine { request ->
                        if (request.url.toString() == SncfFeed.ALERTS.url()) respond(emptyFeed) else respond("", HttpStatusCode.NotFound)
                    },
                ),
                userAgent = null,
                trains = SncfTrainPublisher(trains, InMemoryFeedStore(), clock),
                clock = clock,
            ),
        )

    @Test
    fun `the trains of the feed of the event are published`() {
        assertEquals("""{"feed":"alerts","attributes":0}""", lambda.handle("""{"feed":"alerts"}"""))

        assertEquals(Instant.fromEpochSeconds(1_800_000_000), trains.feedTimes["alAt"])
    }

    @Test
    fun `a feed failing or unknown fails the invocation`() {
        assertFailsWith<IllegalStateException> { lambda.handle("""{"feed":"trip-updates"}""") }
        assertFailsWith<IllegalArgumentException> { lambda.handle("""{"feed":"unknown"}""") }

        assertNull(trains.feedTimes["tuAt"])
    }
}
