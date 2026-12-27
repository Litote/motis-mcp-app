@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.EncodedPolyline
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.realtime.sncf.decodeGtfsRt
import org.litote.motis.mcp.realtime.sncf.feedTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

private val json: Json = Json { ignoreUnknownKeys = true }

/** Departures recorded from Transitous without real time, with the feeds of the operators then (2026-12-27, 17:52). */
class TrainDelayOverlayTest {
    private val time: TestTimeSource = TestTimeSource()
    private var requests: Int = 0

    private val trenitalia: List<StopTime> = stopTimes("/realtime/stoptimes-trenitalia.json")
    private val trenitaliaFeed: FeedMessage = decodeGtfsRt(resource("/realtime/trenitalia-trip-updates.pb"))
    private val renfe: List<StopTime> = stopTimes("/realtime/stoptimes-renfe.json")
    private val renfeFeed: FeedMessage = decodeGtfsRt(resource("/realtime/renfe-trip-updates.pb"))

    private fun resource(path: String): ByteArray = TrainDelayOverlayTest::class.java.getResource(path)!!.readBytes()

    private fun stopTimes(path: String): List<StopTime> =
        json.decodeFromString<TimetableClient.StoptimesResponseBody>(resource(path).decodeToString()).stopTimes

    private fun client(feed: FeedMessage?): HttpClient =
        HttpClient(
            MockEngine { request ->
                requests++
                assertEquals("tests", request.headers[HttpHeaders.UserAgent])
                feed?.let { respond(ProtoBuf.encodeToByteArray(FeedMessage.serializer(), it)) } ?: respond("", HttpStatusCode.ServiceUnavailable)
            },
        )

    private fun clock(now: Instant): Clock =
        object : Clock {
            override fun now(): Instant = now
        }

    private fun trenitaliaOverlay(feed: FeedMessage? = trenitaliaFeed, age: Duration = 30.seconds) =
        TrenitaliaRealtimeOverlay(client(feed), "tests", timeSource = time, clock = clock((feed ?: trenitaliaFeed).feedTime() + age))

    private fun renfeOverlay(feed: FeedMessage = renfeFeed) =
        RenfeRealtimeOverlay(client(feed), "tests", timeSource = time, clock = clock(feed.feedTime()))

    private fun FeedMessage.at(time: Instant): FeedMessage = copy(header = header.copy(timestamp = time.epochSeconds))

    private fun FeedMessage.mapTrips(change: (TripUpdate) -> TripUpdate): FeedMessage =
        copy(entity = entity.map { e -> e.copy(tripUpdate = e.tripUpdate?.let(change)) })

    private fun FeedMessage.cancel(tripId: String): FeedMessage =
        mapTrips {
            if (it.trip.tripId == tripId) TripUpdate(it.trip.copy(scheduleRelationship = TripDescriptor.CANCELED)) else it
        }

    private fun List<StopTime>.train(number: String, date: String = "20261227"): StopTime =
        first { it.tripShortName == number && it.tripId.startsWith(date) }

    private fun RealtimeOverlay.patchOne(stopTime: StopTime): StopTime? = runBlocking { patch(listOf(stopTime))[0] }

    private fun StopTime.delay(): Duration = place.departure!! - place.scheduledDeparture!!

    /** Leg of the trip of [stopTime] from its stop to its terminus, without real time. */
    private fun legOf(stopTime: StopTime): Leg {
        val next = stopTime.nextStops!!
        return Leg(
            mode = stopTime.mode,
            from = stopTime.place,
            to = next.last(),
            duration = 0,
            startTime = stopTime.place.departure!!,
            endTime = next.last().arrival!!,
            scheduledStartTime = stopTime.place.scheduledDeparture!!,
            scheduledEndTime = next.last().scheduledArrival!!,
            realTime = false,
            scheduled = true,
            legGeometry = EncodedPolyline(points = "", precision = 6, length = 0),
            tripId = stopTime.tripId,
            tripShortName = stopTime.tripShortName,
            intermediateStops = next.dropLast(1),
        )
    }

    @Test
    fun `a Trenitalia train has the delays of the French feed, whose times are the scheduled ones`() {
        val patched = assertNotNull(trenitaliaOverlay().patchOne(trenitalia.train("6105")))

        assertTrue(patched.realTime)
        assertFalse(patched.tripCancelled)
        assertEquals(1935.seconds, patched.delay())
        val lyon = patched.nextStops!!.first()
        assertEquals(1550.seconds, lyon.arrival!! - lyon.scheduledArrival!!)
        assertEquals(1289.seconds, lyon.departure!! - lyon.scheduledDeparture!!)
    }

    @Test
    fun `a Trenitalia train has the same delays when the times of the feed are the estimated ones`() {
        val estimated =
            trenitaliaFeed.mapTrips { tu ->
                fun StopTimeEvent.estimated() = copy(time = time + delay)
                tu.copy(stopTimeUpdate = tu.stopTimeUpdate.map { it.copy(arrival = it.arrival?.estimated(), departure = it.departure?.estimated()) })
            }
        val patched = assertNotNull(trenitaliaOverlay(estimated).patchOne(trenitalia.train("6105")))

        assertEquals(1935.seconds, patched.delay())
    }

    @Test
    fun `a Trenitalia train never leaves early`() {
        assertEquals(Duration.ZERO, trenitaliaOverlay().patchOne(trenitalia.train("6651"))!!.delay())
    }

    @Test
    fun `a Trenitalia train is on time from the hour of its departure only`() {
        val overlay = trenitaliaOverlay()

        assertEquals(Duration.ZERO, overlay.patchOne(trenitalia.train("6119"))!!.delay())
        assertNull(overlay.patchOne(trenitalia.train("6655")))
        assertNull(overlay.patchOne(trenitalia.train("6105", "20261228")))
        assertEquals(1, requests)
    }

    @Test
    fun `a stop missing in the French feed keeps the delay of the one before`() {
        val train = trenitalia.train("9287")
        val patched = trenitaliaOverlay().patchOne(train)!!
        val terminus = patched.nextStops!!.last()

        assertEquals("Europe/Rome", terminus.tz)
        val last = trenitaliaFeed.entity.first { it.tripUpdate?.trip?.routeId == "9287" }.tripUpdate!!.stopTimeUpdate.last().departure!!
        assertEquals(last.delay.seconds, terminus.arrival!! - terminus.scheduledArrival!!)
    }

    @Test
    fun `a cancelled Trenitalia trip is cancelled, without the times of its stops`() {
        val id = trenitaliaFeed.entity.first { it.tripUpdate?.trip?.routeId == "6119" }.tripUpdate!!.trip.tripId
        val overlay = trenitaliaOverlay(trenitaliaFeed.cancel(id))
        val patched = overlay.patchOne(trenitalia.train("6119"))!!

        assertTrue(patched.tripCancelled)
        assertTrue(patched.nextStops!!.all { it.cancelled == true })
        assertEquals(true, runBlocking { overlay.patch(legOf(trenitalia.train("6119"))) }!!.cancelled)
    }

    @Test
    fun `the French feed is not downloaded for a train in Italy only, nor with real time`() {
        fun org.litote.motis.client.model.Place.inItaly() = copy(tz = "Europe/Rome")
        val train = trenitalia.train("6105")
        val italian = train.copy(place = train.place.inItaly(), nextStops = train.nextStops!!.map { it.inItaly() })
        val overlay = trenitaliaOverlay()

        assertNull(overlay.patchOne(italian))
        assertNull(overlay.patchOne(train.copy(realTime = true)))
        assertNull(overlay.patchOne(renfe.first()))
        assertEquals(0, requests)
    }

    @Test
    fun `a trip of Trenitalia has the delays of its departures`() {
        val leg = runBlocking { trenitaliaOverlay().patch(legOf(trenitalia.train("6105"))) }!!

        assertTrue(leg.realTime)
        assertEquals(1935.seconds, leg.startTime - leg.scheduledStartTime)
        assertEquals(leg.to.arrival, leg.endTime)
    }

    @Test
    fun `a feed unavailable or no longer updated is not used`() {
        assertNull(trenitaliaOverlay(feed = null).patchOne(trenitalia.train("6105")))
        assertNull(trenitaliaOverlay(age = 20.minutes).patchOne(trenitalia.train("6105")))
    }

    @Test
    fun `the feed is downloaded again after a minute`() {
        val overlay = trenitaliaOverlay()
        repeat(2) { overlay.patchOne(trenitalia.train("6105")) }
        assertEquals(1, requests)

        time += 61.seconds
        overlay.patchOne(trenitalia.train("6105"))
        assertEquals(2, requests)
    }

    @Test
    fun `a Renfe train renamed since the import of Transitous has its delay at its stops to come`() {
        val overlay = renfeOverlay()
        // Barcelona - Marseille, and the same train from Madrid
        val today = renfe.filter { it.tripShortName == "09725" && it.tripId.startsWith("20261227") }
        assertEquals(2, today.size)

        today.forEach { train ->
            val patched = overlay.patchOne(train)!!
            assertTrue(patched.realTime)
            assertEquals(840.seconds, patched.delay())
            assertTrue(patched.nextStops!!.all { it.arrival!! - it.scheduledArrival!! == 840.seconds })
        }
        // the same train the next day
        assertNull(overlay.patchOne(renfe.train("09725", "20261228")))
    }

    @Test
    fun `a Renfe train missing from the feed stays without real time`() {
        val without = renfeFeed.copy(entity = renfeFeed.entity.filterNot { it.tripUpdate!!.trip.tripId.startsWith("09725") })

        assertNull(renfeOverlay(without).patchOne(renfe.train("09725")))
    }

    @Test
    fun `the delay of a Renfe train does not apply to the stops it left`() {
        val train = renfe.train("09725")
        val departure = train.place.scheduledDeparture!!
        val overlay = renfeOverlay(renfeFeed.at(departure + 30.minutes))

        assertNull(overlay.patchOne(train))
        val leg = runBlocking { overlay.patch(legOf(train)) }!!
        assertEquals(leg.scheduledStartTime, leg.startTime)
        assertEquals(840.seconds, leg.endTime - leg.scheduledEndTime)
    }

    @Test
    fun `a Renfe train hours early is an error of the feed, one a little early is on time`() {
        fun overlay(delay: Long) =
            renfeOverlay(
                renfeFeed.mapTrips { tu -> tu.copy(stopTimeUpdate = tu.stopTimeUpdate.map { it.copy(arrival = it.arrival?.copy(delay = delay)) }) },
            )

        assertNull(overlay(-18480).patchOne(renfe.train("09725")))
        assertEquals(Duration.ZERO, overlay(-120).patchOne(renfe.train("09725"))!!.delay())
    }

    @Test
    fun `a cancelled Renfe trip is cancelled the day of the feed, not its other variants`() {
        val train = renfe.first { "_097253" in it.tripId }
        val other = renfe.first { "_097251" in it.tripId }
        val feed = renfeFeed.cancel("0972532026-12-26")

        assertTrue(renfeOverlay(feed).patchOne(train)!!.tripCancelled)
        assertFalse(renfeOverlay(feed).patchOne(other)!!.tripCancelled)
        // still in the feed after midnight: not the train of the next day
        val tomorrow = renfe.first { "_097253" in it.tripId && it.tripId.startsWith("20261228") }
        assertNull(renfeOverlay(feed.at(feed.feedTime() + 7.hours)).patchOne(tomorrow))
    }
}
