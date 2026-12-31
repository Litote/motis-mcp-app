@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.EntitySelector
import org.litote.motis.mcp.realtime.FeedEntity
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.TranslatedString
import org.litote.motis.mcp.realtime.Translation
import org.litote.motis.mcp.realtime.TripDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class SncfTrainReaderTest {
    private fun resource(path: String): ByteArray = SncfTrainReaderTest::class.java.getResource(path)!!.readBytes()

    private val json: Json = Json { ignoreUnknownKeys = true }
    private val recordedFeed: FeedMessage = decodeGtfsRt(resource("/realtime/sncf-trip-updates.pb"))
    private val tracks: TrackIndex = TrackIndex.parse(resource("/realtime/sncf-siri-et.xml").inputStream())

    /** Departures of Lyon Part Dieu recorded from Transitous: the first one is the TER 886865. */
    private val stopTimes: List<StopTime> = json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf.json").decodeToString()).stopTimes
    private val tracksStopTimes: List<StopTime> =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource("/realtime/stoptimes-sncf-tracks.json").decodeToString()).stopTimes

    private val clock =
        object : Clock {
            var now: Instant = recordedFeed.feedTime() + 1.minutes

            override fun now(): Instant = now
        }

    private val trains: InMemorySncfTrainStore = InMemorySncfTrainStore()
    private val publisher: SncfTrainPublisher = SncfTrainPublisher(trains, clock)
    private val time: TestTimeSource = TestTimeSource()
    private val reader: SncfTrainReader = SncfTrainReader(trains, clock, time)

    private fun alert(text: String, vararg numbers: String) =
        GtfsAlert(
            informedEntity = numbers.map { EntitySelector(trip = TripDescriptor(tripId = "OCESN${it}F")) },
            headerText = TranslatedString(listOf(Translation(text, "fr"))),
        )

    private suspend fun publishAlerts(vararg alerts: Pair<String, GtfsAlert>) {
        val feed = FeedMessage(entity = alerts.map { [id, alert] -> FeedEntity(id = id, alert = alert) })
        publisher.publish(SncfFeed.ALERTS, SncfTrainItems.alerts(feed), clock.now())
    }

    @Test
    fun `the trains read patch the stop times as the whole feeds do`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            publisher.publish(SncfFeed.TRACKS, SncfTrainItems.tracks(tracks), clock.now())
            val overlay = SncfTrainRealtimeOverlay(reader)

            val patched = overlay.patch(stopTimes)
            val tracked = overlay.patch(tracksStopTimes)

            assertEquals(patchSncf(sncfWithoutRealTime(stopTimes), TrainIndex(recordedFeed), tracks), patched)
            assertTrue(patched.isNotEmpty())
            assertEquals(patchSncf(sncfWithoutRealTime(tracksStopTimes), TrainIndex(recordedFeed), tracks), tracked)
            assertTrue(tracked.values.any { it.place.track != null })
        }

    @Test
    fun `the train read patches the leg of a trip as the whole feed does`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            val overlay = SncfTrainRealtimeOverlay(reader)
            val legs = stopTimes.filter { !it.nextStops.isNullOrEmpty() && it.place.scheduledDeparture != null }.map(::legOf)

            val patched = legs.map { overlay.patch(it) }

            assertEquals(legs.map { if (SncfTrains.isSncfTrip(it.tripId)) TrainIndex(recordedFeed).patch(it) else null }, patched)
            assertTrue(patched.any { it?.realTime == true })
        }

    @Test
    fun `a leg with real time, of another operator, without number or whose train is not read is left as it is`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            val overlay = SncfTrainRealtimeOverlay(reader)
            val leg =
                stopTimes
                    .filter { !it.nextStops.isNullOrEmpty() && it.place.scheduledDeparture != null }
                    .map(::legOf)
                    .first { overlay.patch(it) != null }
            val failing =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead = error("throttled")
                }

            assertEquals(null, overlay.patch(leg.copy(realTime = true)))
            assertEquals(null, overlay.patch(leg.copy(tripId = "20261208_08:07_fr-lyon-tcl_302")))
            assertEquals(null, overlay.patch(leg.copy(tripShortName = "TER")))
            assertEquals(null, SncfTrainRealtimeOverlay(SncfTrainReader(failing, clock, time)).patch(leg))
            // the feed too old
            clock.now += 3.minutes
            assertEquals(null, SncfTrainRealtimeOverlay(SncfTrainReader(trains, clock, time)).patch(leg))
        }

    @Test
    fun `the trains of a feed too old are not used, the other feeds are`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            publisher.publish(SncfFeed.TRACKS, SncfTrainItems.tracks(tracks), clock.now())
            // trip updates 4 minutes old (3 at most), tracks 3 minutes (10)
            clock.now += 3.minutes

            val realtime = reader.read(setOf("886865", "6201"))!!

            assertEquals(null, realtime.tripUpdates)
            assertTrue(realtime.tracks != null)
            assertEquals(null, realtime.alerts)
        }

    @Test
    fun `the alerts of a train are read with it, an alert missing skipped`() =
        runBlocking {
            publishAlerts("a1" to alert("Voitures hors quai", "886865"), "a2" to alert("Grève", "886865", "6201"))
            trains.attributes.remove(SncfTrainAttribute(SncfTrainItems.alertKey("a1"), SncfTrainItems.ALERT))

            val result = SncfTrainAlerts(reader).addToStopTimes(stopTimes, listOf("fr"))

            assertEquals(listOf("Grève"), result.first().place.alerts?.map { it.headerText })
            assertTrue(result.drop(1).all { it.place.alerts.isNullOrEmpty() })
        }

    @Test
    fun `a train read is kept for a while, its real time and its alerts read once`() =
        runBlocking {
            var reads = 0
            val counting =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead {
                        reads++
                        return trains.read(keys, now)
                    }
                }
            val reader = SncfTrainReader(counting, clock, time)
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())

            SncfTrainRealtimeOverlay(reader).patch(stopTimes)
            SncfTrainAlerts(reader).addToStopTimes(stopTimes, null)
            assertEquals(1, reads)

            time += 30.seconds
            SncfTrainRealtimeOverlay(reader).patch(stopTimes)
            assertEquals(2, reads)
        }

    @Test
    fun `a read failing or too slow gives the stop times without real time`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            val failing =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead = error("throttled")
                }
            val slow =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead = awaitCancellation()
                }

            assertEquals(emptyMap(), SncfTrainRealtimeOverlay(SncfTrainReader(failing, clock, time)).patch(stopTimes))
            assertEquals(emptyMap(), SncfTrainRealtimeOverlay(SncfTrainReader(slow, clock, time, timeout = 100.milliseconds)).patch(stopTimes))
            assertEquals(stopTimes, SncfTrainAlerts(SncfTrainReader(failing, clock, time)).addToStopTimes(stopTimes, null))
        }

    @Test
    fun `an attribute past its expiry is not read`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            val key = SncfTrainAttribute(SncfTrainItems.trainKey("886865"), SncfTrainItems.TRIP_UPDATES)

            assertTrue(key in trains.read(listOf(key.key), clock.now()).attributes)
            assertTrue(key !in trains.read(listOf(key.key), clock.now() + 25.hours).attributes)
        }

    @Test
    fun `the tracks of several trains are merged`() {
        val merged = TrackIndex.merge(SncfTrainItems.tracks(tracks).values.map(TrackIndex::decode))

        assertEquals(tracksStopTimes.map(tracks::patch), tracksStopTimes.map(merged::patch))
    }

    private fun counting(store: SncfTrainStore, reads: MutableList<Collection<String>>) =
        object : SncfTrainStore by store {
            override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead {
                reads += keys
                return store.read(keys, now)
            }
        }

    @Test
    fun `an attribute not decoded is left out, the other trains patched`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            publishAlerts("a1" to alert("Grève", "886865"))
            val patchedNumber = SncfTrainRealtimeOverlay(SncfTrainReader(trains, clock, time)).patch(stopTimes).values.first().tripShortName
            trains.attributes[SncfTrainAttribute(SncfTrainItems.trainKey(SncfTrains.number(null, patchedNumber)!!), SncfTrainItems.TRIP_UPDATES)] = byteArrayOf(-1, -1, -1)
            trains.attributes[SncfTrainAttribute(SncfTrainItems.trainKey("886865"), SncfTrainItems.ALERT_IDS)] = byteArrayOf(-1, -1, -1)

            val reader = SncfTrainReader(trains, clock, time)
            val patched = SncfTrainRealtimeOverlay(reader).patch(stopTimes)

            assertTrue(patched.values.none { it.tripShortName == patchedNumber })
            assertEquals(stopTimes, SncfTrainAlerts(reader).addToStopTimes(stopTimes, null))
        }

    @Test
    fun `a read failed, no read for a while, the trains cached served meanwhile`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            var failing = false
            val reads = mutableListOf<Collection<String>>()
            val flaky =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead {
                        reads += keys
                        if (failing) error("throttled")
                        return trains.read(keys, now)
                    }
                }
            val reader = SncfTrainReader(flaky, clock, time)
            val overlay = SncfTrainRealtimeOverlay(reader)
            val expected = overlay.patch(stopTimes)

            failing = true
            time += 25.seconds
            // read once, failed: the trains cached served, the alerts not read again
            assertEquals(expected, overlay.patch(stopTimes))
            SncfTrainAlerts(reader).addToStopTimes(stopTimes, null)
            assertEquals(2, reads.size)

            failing = false
            time += 31.seconds
            overlay.patch(stopTimes)
            assertEquals(3, reads.size)
        }

    @Test
    fun `a train not read (throttled) is read again by the next call, meta not read fails the read`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            var unread = setOf(SncfTrainItems.trainKey("886865"))
            val reads = mutableListOf<Collection<String>>()
            val throttled =
                object : SncfTrainStore by trains {
                    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead {
                        reads += keys
                        val read = trains.read(keys - unread, now)
                        return SncfTrainRead(read.attributes, read.feedTimes, unread.intersect(keys.toSet()))
                    }
                }
            val reader = SncfTrainReader(throttled, clock, time)

            reader.read(setOf("886865", "6201"))
            reader.read(setOf("886865", "6201"))
            assertEquals(listOf(SncfTrainItems.trainKey("886865"), SncfTrainItems.META), reads[1])

            unread = setOf(SncfTrainItems.META)
            assertEquals(null, SncfTrainReader(throttled, clock, time).read(setOf("6201")))
        }

    @Test
    fun `the alerts of the station of a board are read with its trains, in one read of the items`() =
        runBlocking {
            publisher.publish(SncfFeed.TRIP_UPDATES, SncfTrainItems.tripUpdates(recordedFeed), recordedFeed.feedTime())
            val storm = GtfsAlert(informedEntity = listOf(EntitySelector(stopId = "StopArea:OCE87723197")), headerText = TranslatedString(listOf(Translation("Tempête", "fr"))))
            publishAlerts("s1" to storm, "a1" to alert("Grève", "886865"))
            val reads = mutableListOf<Collection<String>>()
            val reader = SncfTrainReader(counting(trains, reads), clock, time)

            SncfTrainRealtimeOverlay(reader).patch(stopTimes)
            val result = SncfTrainAlerts(reader).addToStopTimes(stopTimes, null)

            assertEquals(listOf("Grève", "Tempête"), result.first().place.alerts?.map { it.headerText })
            // the trains and the station, then their alerts
            assertEquals(2, reads.size)
        }

    @Test
    fun `the alerts are not read when their feed is too old`() =
        runBlocking {
            publishAlerts("a1" to alert("Grève", "886865"))
            clock.now += 31.minutes
            val reads = mutableListOf<Collection<String>>()

            SncfTrainAlerts(SncfTrainReader(counting(trains, reads), clock, time)).addToStopTimes(stopTimes, null)

            assertEquals(1, reads.size)
        }
}
