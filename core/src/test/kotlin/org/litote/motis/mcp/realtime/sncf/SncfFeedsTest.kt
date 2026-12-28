package org.litote.motis.mcp.realtime.sncf

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.FEED_CALL_TIMEOUT
import org.litote.motis.mcp.FEED_ENGINE
import org.litote.motis.mcp.FEED_READ_TIMEOUT
import org.litote.motis.mcp.upstreamLimits
import org.litote.motis.client.model.Itinerary
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.stream.XMLStreamException
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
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
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

class SncfFeedsTest {
    private fun resource(path: String): ByteArray = SncfFeedsTest::class.java.getResource(path)!!.readBytes()

    private val recordedFeed: ByteArray = resource("/realtime/sncf-trip-updates.pb")
    private val recordedSiri: ByteArray = resource("/realtime/sncf-siri-et.xml")
    private val json: Json = Json { ignoreUnknownKeys = true }
    private val stopTimes: List<StopTime> = json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf.json").decodeToString()).stopTimes
    private val tracksStopTimes: List<StopTime> =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf-tracks.json").decodeToString()).stopTimes

    /** Clock of the tool calls: a minute after the time of the recorded trip updates, before that of the SIRI feed. */
    private val clock: Clock =
        object : Clock {
            var now: Instant = decodeGtfsRt(recordedFeed).feedTime() + 1.minutes

            override fun now(): Instant = now
        }

    /** Clock of the refresh: a minute after the time of the recorded trip updates. */
    private val feedClock: Clock =
        object : Clock {
            override fun now(): Instant = decodeGtfsRt(recordedFeed).feedTime() + 1.minutes
        }

    private fun refresher(
        client: HttpClient = client(),
        baseUrl: String = SNCF_FEED_BASE_URL,
        clock: Clock = feedClock,
        downloadBudget: Duration = SNCF_FEED_DOWNLOAD_BUDGET,
        retryMinimum: Duration = SNCF_FEED_RETRY_MINIMUM,
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ) = SncfFeedRefresher(client, "tests", SncfTrainPublisher(trains, clock), baseUrl, clock, Duration.ZERO, downloadBudget, retryMinimum, timeSource)

    /** Client failing the first request of [feed] with [failure] (after [before]), answering the others as [client]. */
    private fun failingOnce(feed: SncfFeed, failure: Exception, before: suspend () -> Unit = {}): HttpClient {
        val feeds = mapOf(SncfFeed.TRIP_UPDATES to recordedFeed, SncfFeed.TRACKS to recordedSiri, SncfFeed.ALERTS to recordedFeed)
        var failed = false
        return HttpClient(
            MockEngine { request ->
                requests += request.url.toString()
                if (request.url.toString() == feed.url() && !failed) {
                    failed = true
                    before()
                    throw failure
                }
                respond(feeds.getValue(SncfFeed.entries.first { it.url() == request.url.toString() }))
            },
        )
    }

    /** The time of the [feed] whose trains were published, null when none were. */
    private fun published(feed: SncfFeed): Instant? = trains.feedTimes[SncfTrainItems.attribute(feed) + "At"]

    /** State of the trains written. */
    private val trains: InMemorySncfTrainStore = InMemorySncfTrainStore()

    /** Requests of the feeds: also those of the background downloads, on another thread. */
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Background downloads of the feeds, awaited by [awaitRefreshes]. */
    private val refreshes: CoroutineScope = CoroutineScope(SupervisorJob())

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
    fun `the refresh publishes the trains of each feed, from the base URL`() =
        runBlocking {
            val refresher = refresher(client(base = "http://mirror.test/feeds/"), baseUrl = "http://mirror.test/feeds/")

            SncfFeed.entries.forEach { refresher.refresh(it) }

            assertEquals(decodeGtfsRt(recordedFeed).feedTime(), published(SncfFeed.TRIP_UPDATES))
            assertEquals(decodeGtfsRt(recordedFeed).feedTime(), published(SncfFeed.ALERTS))
            assertEquals(TrackIndex.parse(recordedSiri.inputStream()).time, published(SncfFeed.TRACKS))
            assertTrue(trains.attributes.keys.containsAll(SncfTrainItems.tracks(TrackIndex.parse(recordedSiri.inputStream())).keys))
            assertTrue(requests.all { it.startsWith("http://mirror.test/feeds/sncf-") }, "$requests")
        }

    @Test
    fun `a feed unavailable or not a GTFS-RT one is not published`() =
        runBlocking {
            val refresher = refresher(client(feeds = mapOf(SncfFeed.ALERTS to "<html>maintenance</html>".encodeToByteArray())))

            assertFailsWith<IllegalStateException> { refresher.refresh(SncfFeed.TRIP_UPDATES) }
            assertFailsWith<Exception> { refresher.refresh(SncfFeed.ALERTS) }

            assertNull(published(SncfFeed.TRIP_UPDATES))
            assertNull(published(SncfFeed.ALERTS))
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

            assertEquals(decodeGtfsRt(recordedFeed).feedTime(), published(SncfFeed.TRIP_UPDATES))
            assertTrue(published(SncfFeed.TRACKS) != null)
            assertEquals(404, notFound.status)
            assertNull(published(SncfFeed.ALERTS))
            assertEquals(listOf(SncfFeed.TRIP_UPDATES, SncfFeed.TRIP_UPDATES, SncfFeed.TRACKS, SncfFeed.TRACKS, SncfFeed.ALERTS).map { it.url() }, requests)
        }

    @Test
    fun `a feed whose download failed early is downloaded once again`() =
        runBlocking {
            refresher(failingOnce(SncfFeed.TRACKS, IOException("Connection reset"))).refresh(SncfFeed.TRACKS)

            assertTrue(published(SncfFeed.TRACKS) != null)
            assertEquals(listOf(SncfFeed.TRACKS, SncfFeed.TRACKS).map { it.url() }, requests)
        }

    @Test
    fun `a feed whose download failed too late in the refresh is not downloaded again, the trains still written in time`() =
        runBlocking {
            val time = TestTimeSource()
            val late = failingOnce(SncfFeed.TRACKS, IOException("Socket timeout has expired")) { time += SNCF_FEED_DOWNLOAD_BUDGET - SNCF_FEED_RETRY_MINIMUM + 1.seconds }

            assertFailsWith<IOException> { refresher(late, timeSource = time).refresh(SncfFeed.TRACKS) }

            assertNull(published(SncfFeed.TRACKS))
            assertEquals(listOf(SncfFeed.TRACKS.url()), requests)
        }

    @Test
    fun `a feed stalled in the middle of its body fails early enough to be downloaded again`() {
        // the time taken by the longest downloads of the tracks before the server stalls
        val beforeStall = 5.seconds

        assertTrue(SNCF_FEED_DOWNLOAD_BUDGET - beforeStall - FEED_READ_TIMEOUT - SNCF_FEED_RETRY_DELAY >= SNCF_FEED_RETRY_MINIMUM)
    }

    @Test
    fun `a SIRI feed stalled in the middle of its body is downloaded once again`() =
        runBlocking {
            val connections = AtomicInteger()
            val testEnded = CountDownLatch(1)
            // a server sending half of the feed then nothing on its first connection, the whole feed on the second one
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                repeat(2) {
                    thread(isDaemon = true) {
                        val _ = runCatching {
                            server.accept().use { socket ->
                                val sent = if (connections.incrementAndGet() == 1) recordedSiri.size / 2 else recordedSiri.size
                                socket.getInputStream().read(ByteArray(4096))
                                socket.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Length: ${recordedSiri.size}\r\n\r\n".encodeToByteArray())
                                    write(recordedSiri, 0, sent)
                                    flush()
                                }
                                testEnded.await()
                            }
                        }
                    }
                }
                val client = HttpClient(OkHttp) { engine { config { upstreamLimits(FEED_CALL_TIMEOUT, 300.milliseconds) } } }

                try {
                    refresher(client, baseUrl = "http://localhost:${server.localPort}/").refresh(SncfFeed.TRACKS)
                } finally {
                    testEnded.countDown()
                    client.close()
                }
            }

            assertTrue(published(SncfFeed.TRACKS) != null)
            assertEquals(2, connections.get())
        }

    @Test
    fun `the second download of a feed ends within the time of the downloads of the refresh`() =
        runBlocking {
            val slow =
                HttpClient(
                    MockEngine { request ->
                        requests += request.url.toString()
                        if (requests.size == 1) throw IOException("Connection reset")
                        delay(10.seconds)
                        respond(recordedFeed)
                    },
                )

            val [error, duration] =
                measureTimedValue {
                    assertFailsWith<SncfFeedTimeoutException> {
                        refresher(slow, downloadBudget = 500.milliseconds, retryMinimum = 100.milliseconds).refresh(SncfFeed.TRIP_UPDATES)
                    }
                }

            assertTrue(error.message!!.contains("not ended within"), error.message)
            assertTrue(duration < 5.seconds, "$duration")
            assertEquals(2, requests.size)
            assertNull(published(SncfFeed.TRIP_UPDATES))
        }

    @Test
    fun `a download is done again after an error of the server, a network error or a SIRI feed cut, not after another error`() {
        val cut = XMLStreamException("ParseError at [row,col]:[1,20333727]\nMessage: XML document structures must start and end within the same entity.")

        assertEquals("HTTP status 503", retryReason(SncfFeedHttpException(503)))
        assertNull(retryReason(SncfFeedHttpException(404)))
        assertEquals("network error (IOException: Socket closed)", retryReason(IllegalStateException(IOException("Socket closed"))))
        assertEquals("XML cut (ParseError at [row,col]:[1,20333727])", retryReason(cut))
        assertNull(retryReason(IllegalStateException("no journey in the SIRI feed")))
    }

    @Test
    fun `the progress of a download tells whether its response came and when its body was last read`() {
        val time = TestTimeSource()
        val progress = DownloadProgress(time)
        assertEquals("no response", progress.toString())

        time += 300.milliseconds
        progress.responded()
        assertEquals(1000, progress.body(ByteArray(1000).inputStream()).use { it.readBytes() }.size)
        time += 10.seconds

        assertEquals("response in 300ms, 1000 bytes read, the last ones 10s ago", progress.toString())
    }

    @Test
    fun `a feed answered twice with an error of the server is not published`() =
        runBlocking {
            val error = assertFailsWith<SncfFeedHttpException> { refresher(client(feeds = emptyMap())).refresh(SncfFeed.TRIP_UPDATES) }

            assertEquals(503, error.status)
            assertEquals(2, requests.size)
            assertNull(published(SncfFeed.TRIP_UPDATES))
        }

    @Test
    fun `a GTFS-RT feed older than its limit by its own time is not published, so that its trains age`() =
        runBlocking {
            val late =
                object : Clock {
                    override fun now(): Instant = feedClock.now() + SncfFeed.TRIP_UPDATES.maxAge
                }

            val error = assertFailsWith<IllegalStateException> { refresher(clock = late).refresh(SncfFeed.TRIP_UPDATES) }
            refresher(clock = late).refresh(SncfFeed.ALERTS)

            assertTrue(error.message!!.contains("older than 3m"), error.message)
            assertNull(published(SncfFeed.TRIP_UPDATES))
            assertEquals(decodeGtfsRt(recordedFeed).feedTime(), published(SncfFeed.ALERTS))
        }

    @Test
    fun `a SIRI feed older than its limit by its own time, or without it, is not published`() =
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
            assertNull(published(SncfFeed.TRACKS))
        }

    @Test
    fun `a SIRI feed without any journey is not published`() =
        runBlocking {
            val emptySiri = "<Siri><ServiceDelivery><EstimatedTimetableDelivery/></ServiceDelivery></Siri>".encodeToByteArray()

            assertFailsWith<IllegalStateException> { refresher(client(feeds = mapOf(SncfFeed.TRACKS to emptySiri))).refresh(SncfFeed.TRACKS) }

            assertNull(published(SncfFeed.TRACKS))
        }

    @Test
    fun `the reading of a SIRI feed stalled ends with its cancellation, not with the timeout of the HTTP call`() =
        runBlocking {
            // a server sending the beginning of the feed, then nothing until the end of the test
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                thread(isDaemon = true) {
                    // the socket closed at the end of the test
                    val _ = runCatching {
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

                val [result, duration] =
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

    private val sncfStopTimes: Set<Int> get() = stopTimes.withIndex().filter { [_, st] -> st.tripId.contains("_fr-horaires-sncf_") }.map { it.index }.toSet()

    @Test
    fun `the overlay downloads the feeds, kept 1 and 3 minutes, then downloaded again in the background while served stale`() =
        runBlocking {
            val time = TestTimeSource()
            val overlay = SncfRealtimeOverlay(client(), "tests", timeSource = time, backgroundScope = refreshes)

            assertEquals(sncfStopTimes, overlay.patch(stopTimes).keys)
            assertEquals(
                mapOf("895853" to "D", "12176" to "I", "5332" to "J", "18511" to "K", "889421" to "B", "886760" to "G", "893905" to "D"),
                overlay.patch(tracksStopTimes).values.associate { it.tripShortName to it.place.track },
            )
            assertEquals(setOf(SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRACKS.url()), requests.toSet())
            assertEquals(2, requests.size)
            time += 61.seconds
            // stale trip updates: served, downloaded again in the background
            assertEquals(sncfStopTimes, overlay.patch(stopTimes).keys)
            awaitRefreshes()
            assertEquals(listOf(SncfFeed.TRIP_UPDATES.url()), requests.drop(2))
            time += 2.minutes
            overlay.patch(stopTimes)
            awaitRefreshes()
            assertEquals(setOf(SncfFeed.TRIP_UPDATES.url(), SncfFeed.TRACKS.url()), requests.drop(3).toSet())
        }

    @Test
    fun `the alerts are downloaded once for the calls`() =
        runBlocking {
            val alerts = SncfAlerts(client(), "tests", backgroundScope = refreshes)

            alerts.addToStopTimes(stopTimes, null)
            alerts.addToItineraries(emptyList<Itinerary>(), null)
            alerts.addToStopTimes(stopTimes, null)

            assertEquals(listOf(SncfFeed.ALERTS.url()), requests)
        }
}
