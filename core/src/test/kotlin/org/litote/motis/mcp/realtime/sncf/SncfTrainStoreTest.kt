@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.EntitySelector
import org.litote.motis.mcp.realtime.FeedEntity
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.TripDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class SncfTrainStoreTest {
    private fun resource(path: String): ByteArray = SncfTrainStoreTest::class.java.getResource(path)!!.readBytes()

    private val json: Json = Json { ignoreUnknownKeys = true }
    private val recordedFeed: FeedMessage = decodeGtfsRt(resource("/realtime/sncf-trip-updates.pb"))
    private val tracks: TrackIndex = TrackIndex.parse(resource("/realtime/sncf-siri-et.xml").inputStream())
    private val stopTimes: List<StopTime> = json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf.json").decodeToString()).stopTimes
    private val tracksStopTimes: List<StopTime> =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf-tracks.json").decodeToString()).stopTimes

    private val clock =
        object : Clock {
            var now: Instant = Instant.parse("2026-12-08T10:00:00Z")

            override fun now(): Instant = now
        }

    private val trains: InMemorySncfTrainStore = InMemorySncfTrainStore()

    private fun attribute(number: String, attribute: String) = SncfTrainAttribute(SncfTrainItems.trainKey(number), attribute)

    private fun alert(vararg numbers: String) = GtfsAlert(informedEntity = numbers.map { EntitySelector(trip = TripDescriptor(tripId = "OCESN${it}F")) })

    @Test
    fun `the trip updates of a train alone patch its stop times as the whole feed does`() {
        val whole = TrainIndex(recordedFeed)
        val items = SncfTrainItems.tripUpdates(recordedFeed)

        val patched =
            stopTimes.map { st ->
                SncfTrains.number(st.tripId, st.tripShortName)?.let { items[attribute(it, SncfTrainItems.TRIP_UPDATES)] }?.let { TrainIndex(decodeGtfsRt(it)).patch(st) }
            }

        assertEquals(stopTimes.map(whole::patch), patched)
        assertTrue(patched.any { it != null })
        assertTrue(items.values.sumOf { it.size } < resource("/realtime/sncf-trip-updates.pb").size)
    }

    @Test
    fun `the tracks of a train alone patch its stop times as the whole index does, a train without any track known not written`() {
        val items = SncfTrainItems.tracks(tracks)

        val patched =
            tracksStopTimes.map { st ->
                SncfTrains.number(st.tripId, st.tripShortName)?.let { items[attribute(it, SncfTrainItems.TRACKS)] }?.let { TrackIndex.decode(it).patch(st) }
            }

        assertEquals(tracksStopTimes.map(tracks::patch), patched)
        assertTrue(patched.any { it != null })

        val time = Instant.parse("2026-12-08T10:00:00Z")
        val unknown = TrackIndex(mapOf("1" to listOf(TrackIndex.Journey(mapOf(time to null), emptyMap())), "2" to listOf(TrackIndex.Journey(mapOf(time to "B"), emptyMap()))))
        assertEquals(setOf(attribute("2", SncfTrainItems.TRACKS)), SncfTrainItems.tracks(unknown).keys)
    }

    @Test
    fun `the same feed gives the same attributes, whatever the order of its entities`() {
        val reversed = recordedFeed.copy(entity = recordedFeed.entity.reversed())

        assertEquals(
            SncfTrainItems.tripUpdates(recordedFeed).mapValues { it.value.toList() },
            SncfTrainItems.tripUpdates(reversed).mapValues { it.value.toList() },
        )
    }

    @Test
    fun `an alert is written once by its id, the ids of their alerts in each train, an alert without id or sharing it by its hash`() {
        val feed =
            FeedMessage(
                entity =
                    listOf(
                        FeedEntity(id = "a1", alert = alert("6201", "886865")),
                        FeedEntity(id = "a2", alert = alert("6201")),
                        FeedEntity(id = "", alert = alert("1234")),
                        FeedEntity(id = "d", alert = alert("5")),
                        FeedEntity(id = "d", alert = alert("6")),
                        FeedEntity(id = "none", alert = alert()),
                    ),
            )

        val items = SncfTrainItems.alerts(feed)

        fun ids(number: String) = ProtoBuf.decodeFromByteArray(SncfTrainItems.AlertIds.serializer(), items.getValue(attribute(number, SncfTrainItems.ALERT_IDS))).ids
        assertEquals(listOf("a1", "a2"), ids("6201"))
        assertEquals(listOf("a1"), ids("886865"))
        val noId = ids("1234").single()
        assertTrue(noId.startsWith("~"), noId)
        assertEquals(2, listOf(ids("5").single(), ids("6").single()).distinct().size)
        assertTrue(ids("5").single().startsWith("d~"))
        // an alert informing no train is not written
        assertEquals(5, items.keys.count { it.attribute == SncfTrainItems.ALERT })
        assertEquals(alert("6201"), ProtoBuf.decodeFromByteArray(GtfsAlert.serializer(), items.getValue(SncfTrainAttribute("alert#a2", SncfTrainItems.ALERT))))
        assertEquals(items.keys, SncfTrainItems.alerts(feed).keys)
    }

    @Test
    fun `an alert of stations only is written with its id in the item of each station`() {
        val stations = GtfsAlert(informedEntity = listOf("StopArea:OCE87473009", "StopArea:OCE87471086").map { EntitySelector(stopId = it) })
        val feed = FeedMessage(entity = listOf(FeedEntity(id = "s1", alert = stations), FeedEntity(id = "t1", alert = alert("6201"))))

        val items = SncfTrainItems.alerts(feed)

        assertEquals(setOf("station#8747300", "station#8747108", "train#6201", "alert#s1", "alert#t1"), items.keys.map { it.key }.toSet())
    }

    private fun items(vararg values: Pair<String, String>) = values.associate { [number, value] -> attribute(number, SncfTrainItems.TRIP_UPDATES) to value.encodeToByteArray() }

    private fun stored() = trains.attributes.mapValues { it.value.decodeToString() }

    @Test
    fun `only the attributes changed or removed since the last refresh are written, then the time of the feed`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            val feedTime = Instant.parse("2026-12-08T09:59:30Z")

            val first = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b", "3" to "c"), feedTime)
            assertTrue(first.startsWith("3 attributes, 3 set, 0 removed, 0 failed"), first)

            val second = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "B"), feedTime + 1.minutes)
            assertTrue(second.startsWith("2 attributes, 1 set, 1 removed, 0 failed"), second)
            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("2", "tu") to "B"), stored())
            assertEquals(feedTime + 1.minutes, trains.feedTimes["tuAt"])

            val third = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "B"), feedTime + 2.minutes)
            assertTrue(third.startsWith("2 attributes, 0 set, 0 removed"), third)
        }

    @Test
    fun `an attribute not written is written again by the next refresh`() =
        runBlocking {
            var failing = setOf(attribute("2", "tu"))
            val flaky =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        trains.write(set - failing, removed - failing, expiresAt)
                        return SncfTrainWrite(failed = failing.intersect(set.keys + removed), error = "throttled")
                    }
                }
            val publisher = SncfTrainPublisher(flaky, clock)

            val first = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())
            assertTrue(first.contains("1 failed") && first.contains("feed time not written") && first.endsWith("(throttled)"), first)
            assertEquals(mapOf(attribute("1", "tu") to "a"), stored())
            // a feed written in part: its time not written, the calls ignore it once too old
            assertNull(trains.feedTimes["tuAt"])

            failing = emptySet()
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())
            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("2", "tu") to "b"), stored())
            assertEquals(clock.now(), trains.feedTimes["tuAt"])
        }

    @Test
    fun `the writes beyond the capacity of a refresh are left to the next ones`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock, unitsPerRefresh = 2.0)
            val all = items("1" to "a", "2" to "b", "3" to "c")

            val first = publisher.publish(SncfFeed.TRIP_UPDATES, all, clock.now())
            assertTrue(first.contains("2 set") && first.contains("1 deferred") && first.contains("feed time not written"), first)
            assertEquals(2, trains.attributes.size)

            publisher.publish(SncfFeed.TRIP_UPDATES, all, clock.now())
            assertEquals(3, trains.attributes.size)
            assertEquals(clock.now(), trains.feedTimes["tuAt"])
        }

    @Test
    fun `the removals are written first, then the attributes never written, then the oldest ones`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())
            clock.now += 1.minutes
            val publisher = SncfTrainPublisher(trains, clock, unitsPerRefresh = 2.0)

            // 1 removed, 2 changed, 3 new: the removal and the new one first
            publisher.publish(SncfFeed.TRIP_UPDATES, items("2" to "B", "3" to "c"), clock.now())
            assertEquals(mapOf(attribute("2", "tu") to "b", attribute("3", "tu") to "c"), stored())

            publisher.publish(SncfFeed.TRIP_UPDATES, items("2" to "B", "3" to "c"), clock.now())
            assertEquals(mapOf(attribute("2", "tu") to "B", attribute("3", "tu") to "c"), stored())
        }

    @Test
    fun `no batch of writes starts beyond the budget of a refresh, the others left to the next ones`() =
        runBlocking {
            val time = TestTimeSource()
            val slow =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        time += 20.seconds
                        return trains.write(set, removed, expiresAt)
                    }
                }
            val publisher = SncfTrainPublisher(slow, clock, batch = 1, budget = 30.seconds, timeSource = time)

            val first = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b", "3" to "c"), clock.now())

            assertTrue(first.contains("2 set") && first.contains("1 deferred"), first)
            assertEquals(2, trains.attributes.size)
        }

    @Test
    fun `nothing is written when the trains written cannot be read, the removals would be lost`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            val failing =
                object : SncfTrainStore by trains {
                    override suspend fun readState(attribute: String): SncfTrainState? = error("no table")
                }

            val result = SncfTrainPublisher(failing, clock).publish(SncfFeed.TRIP_UPDATES, items("2" to "b"), clock.now() + 1.minutes)

            assertTrue(result.startsWith("not written"), result)
            assertEquals(mapOf(attribute("1", "tu") to "a"), stored())
            assertEquals(clock.now(), trains.feedTimes["tuAt"])
        }

    @Test
    fun `the time of a feed never goes back, two refreshes overlapping`() =
        runBlocking {
            trains.writeFeedTime("tuAt", clock.now())

            trains.writeFeedTime("tuAt", clock.now() - 1.minutes)

            assertEquals(clock.now(), trains.feedTimes["tuAt"])
        }

    @Test
    fun `an attribute not changed is written again before the TTL of its item ends`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock, ttl = 24.hours, rewriteAfter = 12.hours)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())

            clock.now += 11.hours
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("0 set"))
            clock.now += 2.hours
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("1 set"))
        }

    @Test
    fun `the attributes written unknown, all are written again`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            trains.states["tu"] = byteArrayOf(-1, -1, -1)

            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("1 set"))
        }

    @Test
    fun `the feeds are written apart, each one in its own attribute of the trains`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())

            publisher.publish(SncfFeed.TRACKS, mapOf(attribute("1", SncfTrainItems.TRACKS) to "t".encodeToByteArray()), clock.now())

            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("1", "tr") to "t"), stored())
            assertEquals(setOf("tuAt", "trAt"), trains.feedTimes.keys)
        }

    @Test
    fun `the refresh writes the trains of each feed after it, a failure of the trains not failing it`() =
        runBlocking {
            val feedTime = recordedFeed.feedTime()
            val refreshClock = object : Clock {
                override fun now(): Instant = feedTime + 1.minutes
            }
            val client = HttpClient(MockEngine { request ->
                if (request.url.toString() == SncfFeed.TRIP_UPDATES.url()) respond(resource("/realtime/sncf-trip-updates.pb")) else respond("", HttpStatusCode.NotFound)
            })
            val refresher = SncfFeedRefresher(client, "tests", SncfTrainPublisher(trains, refreshClock), clock = refreshClock)

            refresher.refresh(SncfFeed.TRIP_UPDATES)

            assertEquals(SncfTrainItems.tripUpdates(recordedFeed).keys, trains.attributes.keys)
            assertEquals(feedTime, trains.feedTimes["tuAt"])
            assertNotNull(trains.readState("tu"))

            val broken =
                object : SncfTrainStore by trains {
                    override suspend fun writeFeedTime(attribute: String, time: Instant) = error("no table")
                }
            val failing = SncfFeedRefresher(client, "tests", SncfTrainPublisher(broken, refreshClock), clock = refreshClock)
            assertTrue(failing.refresh(SncfFeed.TRIP_UPDATES) > 0)
            assertFalse(trains.attributes.isEmpty())
        }

    @Test
    fun `the capacity of a refresh follows the units consumed by write, not the period of the feed`() =
        runBlocking {
            // 2.5 units a write
            val costly =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        trains.write(set, removed, expiresAt)
                        return SncfTrainWrite(units = 2.5 * (set.size + removed.size))
                    }
                }
            val publisher = SncfTrainPublisher(costly, clock, unitsPerRefresh = 12.0, batch = 1)
            val tracks = (1..10).associate { attribute("$it", SncfTrainItems.TRACKS) to "t$it".encodeToByteArray() }

            // 12 units, the tracks refreshed every 3 minutes too: a first write of 2.5, then while 2.5 are left: 4 writes, 10 units
            val result = publisher.publish(SncfFeed.TRACKS, tracks, clock.now())

            assertTrue(result.contains("4 set") && result.contains("6 deferred") && result.contains("10.0 units"), result)
        }

    @Test
    fun `the trains changed are written before those only written again for their expiry, which do not hold back the time of the feed`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())
            clock.now += 12.hours + 1.minutes
            val publisher = SncfTrainPublisher(trains, clock, unitsPerRefresh = 1.0)

            // 1 not changed, older than rewriteAfter; 2 changed: 2 first, 1 deferred
            val result = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "B"), clock.now())

            assertTrue(result.contains("1 set") && result.contains("1 deferred") && !result.contains("feed time not written"), result)
            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("2", "tu") to "B"), stored())
            assertEquals(clock.now(), trains.feedTimes["tuAt"])

            // 1 about to expire: it holds back the time of the feed
            clock.now += 11.hours + 30.minutes
            val late = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "B2"), clock.now())
            assertTrue(late.contains("feed time not written"), late)
        }

    @Test
    fun `a batch of writes running at the end of the budget is cut, its attributes written again by the next refresh`() =
        runBlocking {
            var hanging = true
            val slow =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        if (hanging) awaitCancellation()
                        return trains.write(set, removed, expiresAt)
                    }
                }
            val publisher = SncfTrainPublisher(slow, clock, budget = 300.milliseconds)

            val first = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            assertTrue(first.contains("0 set") && first.contains("feed time not written") && first.contains("cut"), first)
            assertTrue(trains.writing.isEmpty())

            hanging = false
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("1 set"))
        }

    @Test
    fun `the budget counts from the start of the refresh`() =
        runBlocking {
            val time = TestTimeSource()
            val started = time.markNow()
            time += 40.seconds

            val result = SncfTrainPublisher(trains, clock, timeSource = time).publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now(), started)

            assertTrue(result.startsWith("not written"), result)
            assertTrue(trains.attributes.isEmpty())
        }

    @Test
    fun `the alerts are written before the trains naming them, and removed after the trains no longer naming them`() =
        runBlocking {
            val writes = mutableListOf<String>()
            val recording =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        writes += set.keys.map { "+${it.key}" } + removed.map { "-${it.key}" }
                        return trains.write(set, removed, expiresAt)
                    }
                }
            val publisher = SncfTrainPublisher(recording, clock, batch = 10)
            fun feed(id: String) = FeedMessage(entity = listOf(FeedEntity(id = id, alert = alert("6201"))))

            publisher.publish(SncfFeed.ALERTS, SncfTrainItems.alerts(feed("a1")), clock.now())
            assertEquals(listOf("+alert#a1", "+train#6201"), writes)

            writes.clear()
            publisher.publish(SncfFeed.ALERTS, SncfTrainItems.alerts(feed("a2")), clock.now())
            assertEquals(listOf("+alert#a2", "+train#6201", "-alert#a1"), writes)
        }

    @Test
    fun `each attribute expires on its own, the writes of the others not keeping it`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock, ttl = 24.hours)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            clock.now += 1.hours

            publisher.publish(SncfFeed.TRACKS, mapOf(attribute("1", SncfTrainItems.TRACKS) to "t".encodeToByteArray()), clock.now())

            assertEquals(clock.now() + 23.hours, trains.expiries[attribute("1", "tu")])
            assertEquals(clock.now() + 24.hours, trains.expiries[attribute("1", "tr")])
        }

    @Test
    fun `the table emptied or replaced, all the trains are written again`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())

            trains.clear()
            val result = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())

            assertTrue(result.contains("2 set"), result)
            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("2", "tu") to "b"), stored())
        }

    @Test
    fun `one write of the trains of a feed at a time, never of a feed older than the one written`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            trains.begin("tu", clock.now(), clock.now() + 1.minutes)

            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).startsWith("not written, another refresh"))
            // another feed is not held back
            assertTrue(publisher.publish(SncfFeed.TRACKS, mapOf(attribute("1", SncfTrainItems.TRACKS) to "t".encodeToByteArray()), clock.now()).contains("1 set"))

            // the write of a refresh killed ends at its lease
            clock.now += 2.minutes
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("1 set"))
            assertTrue(trains.writing.isEmpty())

            val older = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "old"), clock.now() - 1.minutes)
            assertTrue(older.startsWith("not written, the feed of"), older)
            assertEquals("a", stored()[attribute("1", "tu")])
        }

    @Test
    fun `a write failed but maybe applied is written again, whatever its content`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            // applied, but answered as failed (a timeout)
            val applying =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        trains.write(set, removed, expiresAt)
                        return SncfTrainWrite(failed = set.keys + removed, error = "timeout")
                    }
                }
            SncfTrainPublisher(applying, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "b"), clock.now())

            // back to its content of the first write: written again all the same
            val result = SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())

            assertTrue(result.contains("1 set"), result)
            assertEquals(mapOf(attribute("1", "tu") to "a"), stored())
        }

    @Test
    fun `a removal in a batch cut is removed again, or written again when the train comes back`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now())
            // applied, then cut
            val hanging =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        trains.write(set, removed, expiresAt)
                        awaitCancellation()
                    }
                }
            val cut = SncfTrainPublisher(hanging, clock, budget = 300.milliseconds).publish(SncfFeed.TRIP_UPDATES, items("2" to "b"), clock.now())
            assertTrue(cut.contains("cut") && cut.contains("feed time not written"), cut)

            val publisher = SncfTrainPublisher(trains, clock)
            // 1 back with the same content: written again
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b"), clock.now()).contains("1 set"))
            assertEquals(mapOf(attribute("1", "tu") to "a", attribute("2", "tu") to "b"), stored())
        }

    @Test
    fun `a batch with a write failed ends the writes of the refresh, the capacity of the other feeds kept`() =
        runBlocking {
            var batches = 0
            val throttled =
                object : SncfTrainStore by trains {
                    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
                        batches++
                        return SncfTrainWrite(failed = set.keys + removed, error = "throttled")
                    }
                }

            val result = SncfTrainPublisher(throttled, clock, batch = 1).publish(SncfFeed.TRIP_UPDATES, items("1" to "a", "2" to "b", "3" to "c"), clock.now())

            assertEquals(1, batches)
            assertTrue(result.contains("1 failed") && result.contains("2 deferred") && result.endsWith("(throttled)"), result)
        }

    @Test
    fun `the alerts of a train keep the order of the feed`() {
        val feed = FeedMessage(entity = listOf(FeedEntity(id = "z-strike", alert = alert("6201")), FeedEntity(id = "a-works", alert = alert("6201"))))

        val ids = ProtoBuf.decodeFromByteArray(SncfTrainItems.AlertIds.serializer(), SncfTrainItems.alerts(feed).getValue(attribute("6201", SncfTrainItems.ALERT_IDS))).ids

        assertEquals(listOf("z-strike", "a-works"), ids)
    }

    @Test
    fun `the state of the trains not written in time fails the trains, not the refresh, and the write of the feed ends`() =
        runBlocking {
            val stuck =
                object : SncfTrainStore by trains {
                    override suspend fun end(attribute: String, until: Instant) = awaitCancellation()

                    override suspend fun writeState(attribute: String, bytes: ByteArray): Double = awaitCancellation()
                }
            val publisher = SncfTrainPublisher(stuck, clock, finish = 200.milliseconds, endTimeout = 200.milliseconds)

            val failure = runCatching { publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()) }.exceptionOrNull()

            assertTrue(failure is IllegalStateException && failure.message!!.contains("not written within"), "$failure")
            assertNull(trains.feedTimes["tuAt"])
        }

    @Test
    fun `the state of the trains not read in time, nothing is written`() =
        runBlocking {
            SncfTrainPublisher(trains, clock).publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            val slow =
                object : SncfTrainStore by trains {
                    override suspend fun readState(attribute: String): SncfTrainState? = awaitCancellation()
                }

            val result =
                SncfTrainPublisher(slow, clock, stateReadTimeout = 200.milliseconds)
                    .publish(SncfFeed.TRIP_UPDATES, items("2" to "b"), clock.now() + 1.minutes)

            assertTrue(result.startsWith("not written") && result.contains("not read within"), result)
            assertEquals(mapOf(attribute("1", "tu") to "a"), stored())
        }

    @Test
    fun `the state of the trains written is kept by feed in the table, gone with it`() =
        runBlocking {
            val publisher = SncfTrainPublisher(trains, clock)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())
            publisher.publish(SncfFeed.TRACKS, mapOf(attribute("1", SncfTrainItems.TRACKS) to "t".encodeToByteArray()), clock.now())
            assertEquals(setOf("tu", "tr"), trains.states.keys)
            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("0 set"))

            trains.clear()

            assertTrue(publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now()).contains("1 set"))
            assertEquals(mapOf(attribute("1", "tu") to "a"), stored())
        }

    @Test
    fun `the units of the write of the state are taken from the capacity of the feed`() =
        runBlocking {
            // the state written with 2 units: 3 units a minute leave 1 write
            val costly =
                object : SncfTrainStore by trains {
                    override suspend fun readState(attribute: String): SncfTrainState? = trains.readState(attribute)?.let { SncfTrainState(it.bytes, 2.0) }

                    override suspend fun writeState(attribute: String, bytes: ByteArray): Double = trains.writeState(attribute, bytes) + 2.0
                }
            val publisher = SncfTrainPublisher(costly, clock, unitsPerRefresh = 3.0)
            publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "a"), clock.now())

            val result = publisher.publish(SncfFeed.TRIP_UPDATES, items("1" to "b", "2" to "c"), clock.now())

            assertTrue(result.contains("1 set") && result.contains("1 deferred") && result.contains("2.0 of the state"), result)
        }
}
