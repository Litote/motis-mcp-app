package org.litote.motis.mcp.realtime.sncf

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.mcp.FEED_CALL_TIMEOUT
import org.litote.motis.mcp.FEED_ENGINE
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.client.model.Itinerary
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.StoredFeed
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.measureTimedValue

class SncfFeedsTest {
    private fun resource(path: String): ByteArray = SncfFeedsTest::class.java.getResource(path)!!.readBytes()

    private val recordedFeed = resource("/realtime/sncf-trip-updates.pb")
    private val recordedSiri = resource("/realtime/sncf-siri-et.xml")
    private val json = Json { ignoreUnknownKeys = true }
    private val stopTimes = json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf.json").decodeToString()).stopTimes
    private val tracksStopTimes =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf-tracks.json").decodeToString()).stopTimes

    /** Clock of the tool calls: a minute after the time of the recorded trip updates, before that of the SIRI feed. */
    private val clock =
        object : Clock {
            var now = decodeGtfsRt(recordedFeed).feedTime() + 1.minutes

            override fun now(): Instant = now
        }

    /** Clock of the refresh: a minute after the time of the recorded trip updates. */
    private val feedClock =
        object : Clock {
            override fun now(): Instant = decodeGtfsRt(recordedFeed).feedTime() + 1.minutes
        }

    private fun refresher(
        client: HttpClient = client(),
        store: FeedStore = this.store,
        baseUrl: String = SNCF_FEED_BASE_URL,
        clock: Clock = feedClock,
    ) = SncfFeedRefresher(client, "tests", store, baseUrl, clock, retryDelay = Duration.ZERO)

    /** Store counting its reads. */
    private class CountingStore(private val store: InMemoryFeedStore) : FeedStore by store {
        // atomic: the feeds are read concurrently (two feeds, background reads)
        private val readCount = AtomicInteger()
        val reads: Int get() = readCount.get()

        override suspend fun read(key: String): StoredFeed? = store.read(key).also { readCount.incrementAndGet() }
    }

    private val memory = InMemoryFeedStore(clock)
    private val store = CountingStore(memory)

    /** Requests of the feeds: also those of the background downloads, on another thread. */
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Background downloads of the feeds, awaited by [awaitRefreshes]. */
    private val refreshes = CoroutineScope(SupervisorJob())

    private suspend fun awaitRefreshes() = refreshes.coroutineContext.job.children.toList().joinAll()

    /** A background download left by a failed test does not outlive it. */
    @AfterTest
    fun cancelRefreshes() = refreshes.cancel()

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

        assertEquals(Instant.parse("2026-10-31T10:35:21.807Z"), index.time)
        assertEquals(Instant.parse("2026-10-31T10:35:21Z"), decoded.time)
        assertEquals(index.size, decoded.size)
        assertEquals(tracksStopTimes.map { index.patch(it)?.place?.track }, tracksStopTimes.map { decoded.patch(it)?.place?.track })
        assertTrue(tracksStopTimes.any { decoded.patch(it) != null })
        assertTrue(encoded.size * 5 < recordedSiri.size, "${encoded.size} bytes for ${recordedSiri.size}")
    }

    @Test
    fun `the refresh writes each feed, the SIRI one as a track index, from the base URL`() =
        runBlocking {
            val refresher = refresher(client(base = "http://mirror.test/feeds/"), baseUrl = "http://mirror.test/feeds/")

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
            val refresher = refresher(client(feeds = mapOf(SncfFeed.ALERTS to "<html>maintenance</html>".encodeToByteArray())))

            assertFailsWith<IllegalStateException> { refresher.refresh(SncfFeed.TRIP_UPDATES) }
            assertFailsWith<Exception> { refresher.refresh(SncfFeed.ALERTS) }

            assertNull(store.read(SncfFeed.TRIP_UPDATES.key))
            assertNull(store.read(SncfFeed.ALERTS.key))
        }

    @Test
    fun `a feed answered with an error of the server is downloaded once again, not one answered with another error`() =
        runBlocking {
            val statuses = mutableMapOf(SncfFeed.TRIP_UPDATES to ArrayDeque(listOf(HttpStatusCode.ServiceUnavailable)), SncfFeed.TRACKS to ArrayDeque(listOf(HttpStatusCode.BadGateway)))
            val feeds = mapOf(SncfFeed.TRIP_UPDATES to recordedFeed, SncfFeed.TRACKS to recordedSiri, SncfFeed.ALERTS to recordedFeed)
            val flaky =
                HttpClient(
                    MockEngine { request ->
                        requests += request.url.toString()
                        val feed = SncfFeed.entries.first { it.url() == request.url.toString() }
                        statuses[feed]?.removeFirstOrNull()?.let { respond("", it) } ?: respond(feeds.getValue(feed))
                    },
                )

            refresher(flaky).refresh(SncfFeed.TRIP_UPDATES)
            refresher(flaky).refresh(SncfFeed.TRACKS)
            statuses[SncfFeed.ALERTS] = ArrayDeque(listOf(HttpStatusCode.NotFound))
            val notFound = assertFailsWith<SncfFeedHttpException> { refresher(flaky).refresh(SncfFeed.ALERTS) }

            assertContentEquals(recordedFeed, store.read(SncfFeed.TRIP_UPDATES.key)!!.bytes)
            assertTrue(store.read(SncfFeed.TRACKS.key) != null)
            assertEquals(404, notFound.status)
            assertNull(store.read(SncfFeed.ALERTS.key))
            assertEquals(listOf(SncfFeed.TRIP_UPDATES, SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS, SncfFeed.TRACKS, SncfFeed.ALERTS).map { it.url() }, requests)
        }

    @Test
    fun `a feed answered twice with an error of the server is not written`() =
        runBlocking {
            val error = assertFailsWith<SncfFeedHttpException> { refresher(client(feeds = emptyMap())).refresh(SncfFeed.TRIP_UPDATES) }

            assertEquals(503, error.status)
            assertEquals(2, requests.size)
            assertNull(store.read(SncfFeed.TRIP_UPDATES.key))
        }

    @Test
    fun `a GTFS-RT feed older than its limit by its own time is not written, so that the stored one ages`() =
        runBlocking {
            val late =
                object : Clock {
                    override fun now(): Instant = feedClock.now() + SncfFeed.TRIP_UPDATES.maxAge
                }

            val error = assertFailsWith<IllegalStateException> { refresher(clock = late).refresh(SncfFeed.TRIP_UPDATES) }
            refresher(clock = late).refresh(SncfFeed.ALERTS)

            assertTrue(error.message!!.contains("older than 3m"), error.message)
            assertNull(store.read(SncfFeed.TRIP_UPDATES.key))
            assertContentEquals(recordedFeed, store.read(SncfFeed.ALERTS.key)!!.bytes)
        }

    @Test
    fun `a SIRI feed older than its limit by its own time, or without it, is not written`() =
        runBlocking {
            val siriTime = TrackIndex.parse(recordedSiri.inputStream()).time!!
            val late =
                object : Clock {
                    override fun now(): Instant = siriTime + SncfFeed.TRACKS.maxAge + 1.seconds
                }
            val untimedSiri = recordedSiri.decodeToString().replace(Regex("<ResponseTimestamp>[^<]*</ResponseTimestamp>"), "").encodeToByteArray()

            val error = assertFailsWith<IllegalStateException> { refresher(clock = late).refresh(SncfFeed.TRACKS) }
            assertFailsWith<IllegalStateException> { refresher(client(feeds = mapOf(SncfFeed.TRACKS to untimedSiri))).refresh(SncfFeed.TRACKS) }

            assertTrue(error.message!!.contains("older than 10m"), error.message)
            assertNull(store.read(SncfFeed.TRACKS.key))
        }

    @Test
    fun `a SIRI feed without any journey is not written`() =
        runBlocking {
            val emptySiri = "<Siri><ServiceDelivery><EstimatedTimetableDelivery/></ServiceDelivery></Siri>".encodeToByteArray()

            assertFailsWith<IllegalStateException> { refresher(client(feeds = mapOf(SncfFeed.TRACKS to emptySiri))).refresh(SncfFeed.TRACKS) }

            assertNull(store.read(SncfFeed.TRACKS.key))
        }

    @Test
    fun `the reading of a SIRI feed stalled ends with its cancellation, not with the timeout of the HTTP call`() =
        runBlocking {
            // a server sending the beginning of the feed, then nothing until the end of the test
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { socket ->
                            socket.getInputStream().read(ByteArray(4096))
                            val head = "<Siri><ServiceDelivery>"
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n$head".encodeToByteArray())
                                flush()
                            }
                            Thread.sleep(FEED_CALL_TIMEOUT.inWholeMilliseconds)
                        }
                    }
                }
                val client = HttpClient(FEED_ENGINE)

                val (result, duration) =
                    measureTimedValue {
                        withTimeoutOrNull(500.milliseconds) { readSncfTracks(client, "http://localhost:${server.localPort}/siri", null) }
                    }

                assertNull(result)
                assertTrue(duration < 5.seconds, "$duration")
            }
        }

    @Test
    fun `the feeds are known by their id`() {
        assertEquals(SncfFeed.TRACKS, SncfFeed.byId("tracks"))
        assertFailsWith<IllegalArgumentException> { SncfFeed.byId("siri") }
    }

    private fun overlay(time: TestTimeSource = TestTimeSource()) = SncfRealtimeOverlay(client(), "tests", timeSource = time, store = store, clock = clock, backgroundScope = refreshes)

    /** [feeds] written in the store [age] ago, as the refresh writes them. */
    private suspend fun stored(vararg feeds: SncfFeed, age: Duration = 1.minutes) {
        feeds.forEach { feed ->
            val written = InMemoryFeedStore(clock).also { refresher(store = it).refresh(feed) }.read(feed.key)!!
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
    fun `the stored trip updates are read again after 30 seconds, the tracks after a minute, in the background while served stale`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS)
            val time = TestTimeSource()
            val overlay = overlay(time)

            overlay.patch(stopTimes)
            assertEquals(2, store.reads)
            time += 31.seconds
            assertEquals(sncfStopTimes, overlay.patch(stopTimes).keys)
            awaitRefreshes()
            assertEquals(3, store.reads)
            time += 30.seconds
            overlay.patch(stopTimes)
            awaitRefreshes()
            assertEquals(5, store.reads)
            // too old to be served stale: read by the call
            time += 6.minutes
            overlay.patch(stopTimes)
            assertEquals(7, store.reads)
            assertEquals(emptyList(), requests)
        }

    @Test
    fun `a prefetch reads the stored feeds before the first call`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS)
            val overlay = overlay()

            overlay.prefetch()
            awaitRefreshes()
            assertEquals(2, store.reads)

            assertEquals(sncfStopTimes, overlay.patch(stopTimes).keys)
            assertEquals(2, store.reads)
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
    fun `a stored feed written recently but older than its limit by its own time is downloaded`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS, age = 10.seconds)
            // written 10 seconds ago, but the trip updates of 3 minutes and 1 second ago
            clock.now += 2.minutes + 1.seconds

            assertEquals(sncfStopTimes, overlay().patch(stopTimes).keys)

            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url()), requests)
        }

    @Test
    fun `a feed downloaded rather than read from the store is kept 1 and 3 minutes, downloaded again by a call only`() =
        runBlocking {
            val time = TestTimeSource()
            val overlay = overlay(time)

            overlay.patch(stopTimes)
            assertEquals(2, requests.size)
            time += 61.seconds
            // stale trip updates: read again from the store in the background, not downloaded
            overlay.patch(stopTimes)
            awaitRefreshes()
            assertEquals(2, requests.size)
            assertEquals(3, store.reads)
            // too old to be served (1 minute + 90 s): downloaded by the call
            time += 90.seconds
            overlay.patch(stopTimes)
            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url()), requests.drop(2))
            // stale tracks: not downloaded in the background either
            time += 30.seconds
            overlay.patch(stopTimes)
            awaitRefreshes()
            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url()), requests.drop(2))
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

    @Test
    fun `the gateway prefetches the stored feeds of its overlays and alert sources`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS, SncfFeed.ALERTS)
            val alerts = SncfAlerts(client(), "tests", store = store, clock = clock, backgroundScope = refreshes)
            val gateway = MotisGateway(MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(), overlays = listOf(overlay()), alertSources = listOf(alerts))

            gateway.prefetchFeeds()
            awaitRefreshes()

            assertEquals(3, store.reads)
            alerts.addToStopTimes(stopTimes, null)
            assertEquals(3, store.reads)
            assertEquals(emptyList(), requests)
        }

    @Test
    fun `a prefetch does not download the stored feeds too old, left to the calls`() =
        runBlocking {
            stored(SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS, age = 20.minutes)
            val overlay = overlay()

            overlay.prefetch()
            awaitRefreshes()
            assertEquals(emptyList(), requests)

            overlay.patch(stopTimes)
            assertEquals(setOf(SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRACKS.url()), requests.toSet())
        }

    @Test
    fun `without a store, a prefetch downloads nothing`() =
        runBlocking {
            SncfRealtimeOverlay(client(), "tests", backgroundScope = refreshes).prefetch()
            SncfAlerts(client(), "tests", backgroundScope = refreshes).prefetch()
            awaitRefreshes()

            assertEquals(emptyList(), requests)
        }
}
