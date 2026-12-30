package org.litote.motis.mcp.tools

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.MockMotis
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.cache.InMemorySharedCache
import org.litote.motis.mcp.fixture
import org.litote.motis.mcp.realtime.RealtimeOverlay
import org.litote.motis.mcp.respondJson
import org.litote.motis.mcp.transitous
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private const val SNCF_TRIP: String = "20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392"

class TrainTrackerTest {
    private val shared: InMemorySharedCache = InMemorySharedCache()

    /** The delay given by the overlay, in minutes. */
    private var delay: Int = 0

    private val overlay: RealtimeOverlay =
        object : RealtimeOverlay {
            override val source: String = "test"

            override suspend fun patch(stopTimes: List<StopTime>): Map<Int, StopTime> = emptyMap()

            override suspend fun patch(leg: Leg): Leg = leg.copy(realTime = true, to = leg.to.copy(arrival = leg.to.scheduledArrival!! + delay.minutes))
        }

    private fun tracker(motis: MockMotis): TrainTracker =
        MotisTrainTracker(
            MotisGateway(MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine), overlays = listOf(overlay), sharedCache = shared),
        )

    private fun train(tripId: String) = TrackedTrain(tripId, null, "6633", "stop", Instant.parse("2026-10-12T21:00:00Z"))

    private fun MockMotis.trips(): Int = requests.count { it.url.encodedPath == "/api/v6/trip" }

    private fun delayOf(run: TrackedRun): Long {
        val to = run.itinerary.legs.last().to
        return (Instant.parse(to.arrival!!) - Instant.parse(to.scheduledArrival!!)).inWholeMinutes
    }

    @Test
    fun `the timetable of an SNCF train is asked once, its delays read at each check`() =
        runBlocking {
            val motis = transitous()
            val tracker = tracker(motis)
            assertEquals(0, delayOf(tracker.track(train(SNCF_TRIP))))
            delay = 12
            assertEquals(12, delayOf(tracker.track(train(SNCF_TRIP))))
            // another instance: from the shared cache, without the paths
            assertEquals(12, delayOf(tracker(motis).track(train(SNCF_TRIP))))
            assertEquals(1, motis.trips())
            assertEquals(1, shared.writes.size)
            assertTrue(shared.writes.single().startsWith("trackedTrip:v1:"), shared.writes.toString())
        }

    @Test
    fun `another train is asked at each check`() =
        runBlocking {
            val motis = transitous()
            val tracker = tracker(motis)
            repeat(2) { tracker.track(train("20261012_21:00_de-DELFI_1")) }
            assertEquals(2, motis.trips())
            assertEquals(emptyList(), shared.writes)
        }

    @Test
    fun `a train whose trip is gone from the timetable is not another one`() =
        runBlocking {
            val motis =
                MockMotis { request ->
                    if (request.url.encodedPath == "/api/v6/trip") {
                        respondJson("""{"error":"trip not found"}""", HttpStatusCode.NotFound)
                    } else {
                        respondJson("""{"stopTimes":[],"place":{"name":"Lyon","lat":45.0,"lon":4.0,"level":0.0},"previousPageCursor":"","nextPageCursor":""}""")
                    }
                }
            assertFailsWith<MotisToolException> { tracker(motis).track(train("gone")) }
            assertTrue(motis.requests.any { it.url.encodedPath == "/api/v6/stoptimes" })
        }

    @Test
    fun `a train whose trip changed its id is found again by its number`() =
        runBlocking {
            val motis =
                MockMotis { request ->
                    when {
                        request.url.encodedPath == "/api/v6/stoptimes" -> respondJson(fixture("stoptimes"))
                        request.url.parameters["tripId"] == "gone" -> respondJson("""{"error":"trip not found"}""", HttpStatusCode.NotFound)
                        else -> respondJson(fixture("trip"))
                    }
                }
            val gone = train("gone").copy(stopTime = Instant.parse("2026-10-12T21:16:00Z"))
            val run = tracker(motis).track(gone)
            assertEquals(SNCF_TRIP, run.train.tripId)
            assertEquals("6633", run.itinerary.legs.single().trainNumber)
            // the same number at another time: another train
            assertFailsWith<MotisToolException> { tracker(motis).track(gone.copy(stopTime = Instant.parse("2026-10-12T20:16:00Z"))) }
            Unit
        }
}
