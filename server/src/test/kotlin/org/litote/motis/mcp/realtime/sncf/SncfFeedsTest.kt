package org.litote.motis.mcp.realtime.sncf

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.Itinerary
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.StoredFeed
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class SncfFeedsTest {
    private fun resource(path: String): ByteArray = SncfFeedsTest::class.java.getResource(path)!!.readBytes()

    private val recordedFeed = resource("/realtime/sncf-trip-updates.pb")
    private val recordedSiri = resource("/realtime/sncf-siri-et.xml")
    private val json = Json { ignoreUnknownKeys = true }
    private val stopTimes = json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf.json").decodeToString()).stopTimes
    private val tracksStopTimes =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf-tracks.json").decodeToString()).stopTimes

    private val clock =
        object : Clock {
            var now = Instant.parse("2026-12-01T08:00:00Z")

            override fun now(): Instant = now
        }

    /** Store counting its reads. */
    private class CountingStore(private val store: InMemoryFeedStore) : FeedStore by store {
        var reads = 0

        override suspend fun read(key: String): StoredFeed? = store.read(key).also { reads++ }
    }

    private val memory = InMemoryFeedStore(clock)
    private val store = CountingStore(memory)
    private val requests = mutableListOf<String>()

    /** Client answering the feeds of the SNCF at [base] with [feeds], by path: a 503 for the others. */
    private fun client(
        base: String = SNCF_FEED_BASE_URL,
        feeds: Map<SncfFeed, ByteArray> = mapOf(SncfFeed.TRIP_UPDATES to recordedFeed, SncfFeed.TRACKS to recordedSiri, SncfFeed.ALERTS to recordedFeed),
    ) = HttpClient(
        MockEngine { request ->
            assertEquals("tests", request.headers[HttpHeaders.UserAgent])
            requests += request.url.toString()
            feeds.entries.firstOrNull { it.key.url(base) == request.url.toString() }?.let { respond(it.value) }
                ?: respond("", HttpStatusCode.ServiceUnavailable)
        },
    )

    @Test
    fun `a track index read back from its encoding gives the same tracks, and the tracks not known yet`() {
        val index = TrackIndex.parse(recordedSiri.inputStream())
        val encoded = index.encode()

        val decoded = TrackIndex.decode(encoded)

        assertEquals(index.size, decoded.size)
        assertEquals(tracksStopTimes.map { index.patch(it)?.place?.track }, tracksStopTimes.map { decoded.patch(it)?.place?.track })
        assertTrue(tracksStopTimes.any { decoded.patch(it) != null })
        assertTrue(encoded.size * 5 < recordedSiri.size, "${encoded.size} bytes for ${recordedSiri.size}")
    }

    @Test
    fun `the refresh writes each feed, the SIRI one as a track index, from the base URL`() =
        runBlocking {
            val refresher = SncfFeedRefresher(client(base = "http://mirror.test/feeds/"), "tests", store, "http://mirror.test/feeds/")

            SncfFeed.entries.forEach { refresher.refresh(it) }

            assertContentEquals(recordedFeed, store.read(SncfFeed.TRIP_UPDATES.key)!!.bytes)
            assertContentEquals(recordedFeed, store.read(SncfFeed.ALERTS.key)!!.bytes)
            assertContentEquals(TrackIndex.parse(recordedSiri.inputStream()).encode(), store.read(SncfFeed.TRACKS.key)!!.bytes)
            assertEquals(clock.now, store.read(SncfFeed.TRACKS.key)!!.writtenAt)
            assertTrue(requests.all { it.startsWith("http://mirror.test/feeds/sncf-") }, "$requests")
        }

    @Test
    fun `a feed unavailable or not a GTFS-RT one is not written`() =
        runBlocking {
            val refresher = SncfFeedRefresher(client(feeds = mapOf(SncfFeed.ALERTS to "<html>maintenance</html>".encodeToByteArray())), "tests", store)

            assertFailsWith<IllegalStateException> { refresher.refresh(SncfFeed.TRIP_UPDATES) }
            assertFailsWith<Exception> { refresher.refresh(SncfFeed.ALERTS) }

            assertNull(store.read(SncfFeed.TRIP_UPDATES.key))
            assertNull(store.read(SncfFeed.ALERTS.key))
        }

    @Test
    fun `the feeds are known by their id`() {
        assertEquals(SncfFeed.TRACKS, SncfFeed.byId("tracks"))
        assertFailsWith<IllegalArgumentException> { SncfFeed.byId("siri") }
    }

    private fun overlay(time: TestTimeSource = TestTimeSource()) = SncfRealtimeOverlay(client(), "tests", timeSource = time, store = store, clock = clock)

    /** [feeds] written in the store [age] ago, as the refresh writes them. */
    private suspend fun stored(vararg feeds: SncfFeed, age: Duration = 1.minutes) {
        feeds.forEach { feed ->
            val written = InMemoryFeedStore(clock).also { SncfFeedRefresher(client(), "tests", it).refresh(feed) }.read(feed.key)!!
            memory.put(feed.key, StoredFeed(written.bytes, clock.now - age))
        }
        requests.clear()
    }

    private val sncfStopTimes get() = stopTimes.withIndex().filter { (_, st) -> st.tripId.contains("_fr-horaires-sncf_") }.map { it.index }.toSet()

    @Test
    fun `the overlay reads the feeds from the store, without downloading them`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS)
            val overlay = overlay()

            assertEquals(sncfStopTimes, overlay.patch(stopTimes).keys)
            assertEquals(
                mapOf("895853" to "D", "12176" to "I", "5332" to "J", "18511" to "K", "889421" to "B", "886760" to "G", "893905" to "D"),
                overlay.patch(tracksStopTimes).values.associate { it.tripShortName to it.place.track },
            )
            assertEquals(emptyList(), requests)
        }

    @Test
    fun `the stored trip updates are read again after 30 seconds, the tracks after a minute, not served stale`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS)
            val time = TestTimeSource()
            val overlay = overlay(time)

            overlay.patch(stopTimes)
            assertEquals(2, store.reads)
            time += 31.seconds
            overlay.patch(stopTimes)
            assertEquals(3, store.reads)
            time += 30.seconds
            overlay.patch(stopTimes)
            assertEquals(5, store.reads)
            assertEquals(emptyList(), requests)
        }

    @Test
    fun `a stored feed too old or missing is downloaded`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, age = 4.minutes)

            assertEquals(sncfStopTimes, overlay().patch(stopTimes).keys)

            assertEquals(setOf(SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRACKS.url()), requests.toSet())
        }

    @Test
    fun `a feed downloaded rather than read from the store is kept as without a store, 1 and 3 minutes`() =
        runBlocking {
            val time = TestTimeSource()
            val overlay = overlay(time)

            overlay.patch(stopTimes)
            assertEquals(2, requests.size)
            time += 59.seconds
            overlay.patch(stopTimes)
            assertEquals(2, requests.size)
            time += 2.seconds
            overlay.patch(stopTimes)
            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url()), requests.drop(2))
            time += 2.minutes
            overlay.patch(stopTimes)
            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRACKS.url()), requests.drop(2).sorted())
        }

    @Test
    fun `the alerts are read from the store`() =
        runBlocking {
            stored(SncfFeed.ALERTS, age = 20.minutes)
            val alerts = SncfAlerts(client(), "tests", store = store, clock = clock)

            alerts.addToStopTimes(stopTimes, null)
            alerts.addToItineraries(emptyList<Itinerary>(), null)

            assertEquals(1, store.reads)
            assertEquals(emptyList(), requests)
        }
}
