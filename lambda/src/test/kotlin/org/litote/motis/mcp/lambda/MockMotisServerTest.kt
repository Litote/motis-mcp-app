package org.litote.motis.mcp.lambda

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.InMemorySncfTrainStore
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher
import org.litote.motis.mcp.realtime.sncf.SncfTrainPublisher
import kotlin.test.Test
import kotlin.test.assertEquals

class MockMotisServerTest {
    private fun resource(name: String): ByteArray = MockMotisServerTest::class.java.getResourceAsStream("/sncf/$name")!!.readBytes()

    @Test
    fun `the recorded feeds dated now are refreshed, not rejected as stale`() =
        runBlocking {
            val feeds = mapOf(SncfFeed.TRIP_UPDATES to "sncf-trip-updates.pb", SncfFeed.TRACKS to "sncf-siri-et.xml")
            val refresher =
                SncfFeedRefresher(
                    HttpClient(MockEngine { request -> respond(feeds.entries.first { it.key.url() == request.url.toString() }.value.let { dated(it, resource(it)) }) }),
                    userAgent = null,
                    trains = SncfTrainPublisher(InMemorySncfTrainStore(), InMemoryFeedStore()),
                )

            feeds.keys.forEach { refresher.refresh(it) }
        }

    @Test
    fun `a GTFS-RT feed dated now keeps its size but for its timestamp`() {
        val recorded = resource("sncf-trip-updates.pb")

        // the recorded timestamp and the current one are both 5-byte varints
        assertEquals(recorded.size, dated("sncf-trip-updates.pb", recorded).size)
    }
}
