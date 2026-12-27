package org.litote.motis.mcp.dto

import kotlinx.serialization.json.Json
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.EncodedPolyline
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Mode
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.StopTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant

private val json: Json = Json { ignoreUnknownKeys = true }

class TrainEndTest {
    private fun at(hhmm: String) = Instant.parse("2026-11-30T$hhmm:00Z")

    private fun place(name: String, lat: Double, lon: Double, hhmm: String) =
        Place(name = name, lat = lat, lon = lon, arrival = at(hhmm), scheduledArrival = at(hhmm), departure = at(hhmm), scheduledDeparture = at(hhmm))

    private val paris: Place = place("Paris Gare de Lyon", 48.844, 2.374, "10:11")
    private val lyon: Place = place("Lyon-Saint Exupery TGV", 45.721, 5.076, "12:07")
    private val avignon: Place = place("Avignon TGV", 43.921, 4.786, "13:09")
    private val aix: Place = place("Aix en Provence TGV", 43.455, 5.317, "13:32")
    private val marseille: Place = place("Marseille-Saint-Charles", 43.302, 5.380, "13:48")

    /** The Frecciarossa 6105 of the Italian Trenitalia feed: back to Lyon-Saint Exupery after Marseille. */
    private val loop: List<Place> =
        listOf(
            lyon, avignon, aix, marseille,
            place("Aix en Provence TGV", 43.455, 5.317, "14:32"),
            place("Avignon TGV", 43.921, 4.786, "14:55"),
            place("Lyon-Saint Exupery TGV", 45.721, 5.076, "15:48"),
        )

    @Test
    fun `a train goes on to its destination with the next trips of the vehicle`() {
        val first = leg(headsign = "Nice | Monaco").copy(to = marseille, intermediateStops = listOf(avignon, aix))
        val second = leg().copy(from = marseille, to = place("Nice", 43.704, 7.262, "16:20"), intermediateStops = emptyList(), tripId = "6107")
        val back = leg(headsign = "Paris").copy(from = marseille, to = paris, intermediateStops = emptyList(), tripId = "6108")
        assertEquals(listOf("6107"), first.untilDestination(listOf(second, back)).map { it.tripId })
        // back to Paris: another train
        assertEquals(emptyList(), first.untilDestination(listOf(back)))
        // its destination reached already
        assertEquals(emptyList(), leg().untilDestination(listOf(back, second)))
    }

    private fun leg(mode: Mode = Mode.HIGHSPEED_RAIL, headsign: String = "Marseille-Saint-Charles"): Leg {
        val stops = listOf(paris) + loop
        val precision = 6
        return Leg(
            mode = mode,
            from = paris,
            to = stops.last(),
            intermediateStops = stops.subList(1, stops.lastIndex),
            duration = (at("15:48") - at("10:11")).inWholeSeconds,
            startTime = at("10:11"),
            endTime = at("15:48"),
            scheduledStartTime = at("10:11"),
            scheduledEndTime = at("15:48"),
            realTime = false,
            scheduled = true,
            headsign = headsign,
            tripTo = stops.last(),
            tripId = "6105",
            distance = 1200000.0,
            legGeometry = EncodedPolyline(stops.size.toLong(), PolylineCodec.encode(stops.map { it.lat to it.lon }, precision), precision.toLong()),
        )
    }

    @Test
    fun `ends the stops at the announced destination`() {
        val names = loop.map { it.name }
        assertEquals(
            listOf("Lyon-Saint Exupery TGV", "Avignon TGV", "Aix en Provence TGV", "Marseille-Saint-Charles"),
            names.untilHeadsign("MARSEILLE SAINT CHARLES") { it },
        )
        // the last stop is the destination (the train ends there), or the destination is not a stop: the stops as they are
        assertSame(names, names.untilHeadsign("Lyon-Saint Exupery TGV") { it })
        assertSame(names, names.untilHeadsign("Milano Centrale") { it })
        assertSame(names, names.untilHeadsign("") { it })
        assertEquals(listOf("Lyon-Saint Exupery TGV"), listOf("Lyon-Saint Exupery TGV", "Avignon TGV").untilHeadsign("Lyon Saint-Exupery TGV") { it })
    }

    @Test
    fun `ends a train leg at its announced destination, its path cut there`() {
        val ended = leg().endingAtHeadsign()

        assertEquals("Marseille-Saint-Charles", ended.to.name)
        assertEquals(listOf("Lyon-Saint Exupery TGV", "Avignon TGV", "Aix en Provence TGV"), ended.intermediateStops?.map { it.name })
        assertEquals(at("13:48"), ended.endTime)
        assertEquals(at("13:48"), ended.scheduledEndTime)
        assertEquals((at("13:48") - at("10:11")).inWholeSeconds, ended.duration)
        assertEquals(null, ended.distance)
        val path = PolylineCodec.decode(ended.legGeometry.points, 6)
        assertEquals(5, path.size)
        assertEquals(43.302 to 5.380, path.last())

        val itinerary = Itinerary(id = "6105", duration = leg().duration, startTime = at("10:11"), endTime = at("15:48"), transfers = 0, legs = listOf(leg()))
        val trip = itinerary.endingAtHeadsigns()
        assertEquals(at("13:48"), trip.endTime)
        assertEquals((at("13:48") - at("10:11")).inWholeSeconds, trip.duration)
    }

    @Test
    fun `keeps a bus leg, a train ending at its destination and a circular train as they are`() {
        val bus = leg(mode = Mode.BUS)
        assertSame(bus, bus.endingAtHeadsign())
        val train = leg(headsign = "Lyon-Saint Exupery TGV")
        assertSame(train, train.endingAtHeadsign())
        // the destination is the stop of departure: from it
        val circular = leg(headsign = "Paris Gare de Lyon")
        assertSame(circular, circular.endingAtHeadsign())
    }

    @Test
    fun `ends the next stops of a train of a board at its announced destination`() {
        val fixture = TrainEndTest::class.java.getResource("/motis/stoptimes.json")!!.readText()
        val body = json.decodeFromString(TimetableClient.StoptimesResponseBody.serializer(), fixture)
        // the destination is also the end of the trip for MOTIS, its next stops going on (November 2026)
        val train: StopTime = body.stopTimes.first().copy(headsign = "MARSEILLE-SAINT-CHARLES", tripTo = marseille, nextStops = loop)

        assertEquals(4, train.toDto(arriveBy = false).stops?.size)
        assertEquals(4, train.copy(headsign = "").toDto(arriveBy = false).stops?.size)
        assertEquals(7, train.copy(mode = Mode.BUS).toDto(arriveBy = false).stops?.size)
    }
}
