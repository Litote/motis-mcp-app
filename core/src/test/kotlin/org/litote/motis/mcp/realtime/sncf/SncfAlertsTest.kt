@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.litote.motis.client.client.RoutingClient
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.AlertCause
import org.litote.motis.client.model.AlertEffect
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.MockMotis
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.StopTimesQuery
import org.litote.motis.mcp.dto.activeAlerts
import org.litote.motis.mcp.dto.isActive
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.realtime.EntitySelector
import org.litote.motis.mcp.realtime.FeedEntity
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.GtfsTimeRange
import org.litote.motis.mcp.realtime.TranslatedString
import org.litote.motis.mcp.realtime.Translation
import org.litote.motis.mcp.realtime.TripDescriptor
import org.litote.motis.mcp.respondJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class SncfAlertsTest {
    private val json: Json = Json { ignoreUnknownKeys = true }
    private val stopTimesJson: String = javaClass.getResource("/realtime/stoptimes-sncf.json")!!.readText()

    /** Departures of Lyon Part Dieu recorded from Transitous: the first one is the TER 886865. */
    private val stopTimes: List<StopTime> = json.decodeFromString<TimetableClient.StoptimesResponseBody>(stopTimesJson).stopTimes

    private var requests: Int = 0

    private fun translated(vararg texts: Pair<String, String>) = TranslatedString(texts.map { [lang, text] -> Translation(text, lang) })

    /** Alert of the feed of the SNCF for the trains [numbers], as it names them (e.g. `OCESN886865F`), with 2 stops. */
    private fun alert(vararg numbers: String, header: TranslatedString = translated("fr" to "Voitures hors quai", "en" to "Coaches off platform")) =
        GtfsAlert(
            activePeriod = listOf(GtfsTimeRange(start = 1787562540, end = 1797116340)),
            informedEntity =
                numbers.flatMap { n ->
                    listOf("StopArea:OCE87276782", "StopArea:OCE87296418").map { EntitySelector(trip = TripDescriptor(tripId = "OCESN${n}F"), stopId = it) }
                },
            effect = 8,
            headerText = header,
            descriptionText = translated("fr" to "<p>Les dernières voitures ne seront pas reçues à quai.</p>", "en" to "<p>The last coaches will not stop at the platform.</p>"),
        )

    /** Alert of the feed of the SNCF for the stations [codes] (UIC with check digit) only. */
    private fun stationAlert(vararg codes: String) =
        GtfsAlert(
            informedEntity = codes.map { EntitySelector(stopId = "StopArea:OCE$it") },
            effect = 8,
            headerText = translated("fr" to "Équipement en gare hors-service"),
        )

    private fun feed(vararg alerts: GtfsAlert): ByteArray =
        ProtoBuf.encodeToByteArray(FeedMessage.serializer(), FeedMessage(entity = alerts.mapIndexed { i, a -> FeedEntity(id = "$i", alert = a) }))

    private fun sncfAlerts(answer: () -> ByteArray?) =
        SncfAlerts(
            HttpClient(
                MockEngine { request ->
                    assertEquals("tests", request.headers[HttpHeaders.UserAgent])
                    requests++
                    answer()?.let { respond(it) } ?: respond("", HttpStatusCode.ServiceUnavailable)
                },
            ),
            userAgent = "tests",
            timeSource = TestTimeSource(),
        )

    @Test
    fun `the alerts of a train are added to its stop times, in the language asked`() =
        runBlocking {
            val alerts = sncfAlerts { feed(alert("886865", "999999")) }

            val english = alerts.addToStopTimes(stopTimes, listOf("en"))
            val french = alerts.addToStopTimes(stopTimes, null)

            assertEquals(listOf("Coaches off platform"), english.first().place.alerts?.map { it.headerText })
            assertEquals(listOf("Voitures hors quai"), french.first().place.alerts?.map { it.headerText })
            assertTrue(english.drop(1).all { it.place.alerts.isNullOrEmpty() })
            // the feed is cached
            assertEquals(1, requests)
        }

    @Test
    fun `the alerts of the SNCF go through the departures of the gateway as the others`() =
        runBlocking {
            val motis = MockMotis { respondJson(stopTimesJson) }
            val config = MotisMcpConfig(contact = "https://example.org/tests")
            val gateway = MotisGateway(config.clientConfiguration(motis.engine), alertSources = listOf(sncfAlerts { feed(alert("886865")) }))

            val departures = gateway.stopTimes(StopTimesQuery(stopId = stopTimes.first().place.stopId!!)).toDto(arriveBy = false)

            val dto = departures.stopTimes.first().pendingAlerts.single()
            assertEquals("Voitures hors quai", dto.header)
            assertEquals("Les dernières voitures ne seront pas reçues à quai.", dto.description)
            assertNull(dto.effect)
            // the end of an alert of a train is that of the train: not told
            assertNull(dto.end)
        }

    @Test
    fun `the alerts of a train are added to its legs`() =
        runBlocking {
            val plan = json.decodeFromString<RoutingClient.PlanResponseBody>(javaClass.getResource("/motis/plan.json")!!.readText())
            val itinerary = plan.itineraries.first()
            val transit = itinerary.legs.indexOfFirst { it.tripId != null }
            val sncf =
                itinerary.copy(
                    legs =
                        itinerary.legs.mapIndexed { i, leg ->
                            if (i == transit) leg.copy(tripId = stopTimes.first().tripId, tripShortName = "886865") else leg
                        },
                )

            val result = sncfAlerts { feed(alert("886865")) }.addToItineraries(listOf(sncf, itinerary), listOf("fr"))

            assertEquals(listOf("Voitures hors quai"), result[0].legs[transit].alerts?.map { it.headerText })
            assertSame(itinerary, result[1])
        }

    @Test
    fun `the alerts of a TER of a regional feed, without short name, are added to its stop times and legs`() =
        runBlocking {
            val tripId = "20261231_11:21_fr-horaires-theoriques-de-loffre-du-reseau-ferre-regional-de-transport_OCESN847633F1187_F:TER:FR:Line::X"
            val stopTime = stopTimes.first().copy(tripId = tripId, tripShortName = "", headsign = "847633")
            val plan = json.decodeFromString<RoutingClient.PlanResponseBody>(javaClass.getResource("/motis/plan.json")!!.readText())
            val itinerary = plan.itineraries.first()
            val transit = itinerary.legs.indexOfFirst { it.tripId != null }
            val ter = itinerary.copy(legs = itinerary.legs.mapIndexed { i, leg -> if (i == transit) leg.copy(tripId = tripId, tripShortName = null) else leg })
            val alerts = sncfAlerts { feed(alert("847633")) }

            assertEquals(listOf("Voitures hors quai"), alerts.addToStopTimes(listOf(stopTime), null).single().place.alerts?.map { it.headerText })
            assertEquals(listOf("Voitures hors quai"), alerts.addToItineraries(listOf(ter), null).single().legs[transit].alerts?.map { it.headerText })
        }

    @Test
    fun `an alert of stations only is added to the SNCF trains there, not to the other ones`() =
        runBlocking {
            val stopTimes = stopTimes + stopTimes.first().copy(tripId = "20261031_08:07_fr-lyon-tcl_302")
            val here = sncfAlerts { feed(stationAlert("87723197")) }.addToStopTimes(stopTimes, null)
            val elsewhere = sncfAlerts { feed(stationAlert("87473009")) }.addToStopTimes(stopTimes, null)

            here.forEach { st ->
                val expected = if (SncfTrains.isSncfTrip(st.tripId)) listOf("Équipement en gare hors-service") else emptyList()
                assertEquals(expected, st.place.alerts.orEmpty().map { it.headerText })
            }
            assertEquals(stopTimes, elsewhere)
        }

    @Test
    fun `an alert of trains at some stations is not an alert of these stations`() =
        runBlocking {
            val alert = alert("999999").let { a -> a.copy(informedEntity = a.informedEntity.map { it.copy(stopId = "StopArea:OCE87723197") }) }

            assertEquals(stopTimes, sncfAlerts { feed(alert) }.addToStopTimes(stopTimes, null))
        }

    @Test
    fun `an alert of stations only is added to the ends of the legs, not to the legs passing there`() =
        runBlocking {
            val plan = json.decodeFromString<RoutingClient.PlanResponseBody>(javaClass.getResource("/motis/plan.json")!!.readText())
            val itinerary = plan.itineraries.first()
            val transit = itinerary.legs.indexOfFirst { it.tripId != null }
            val lyon = stopTimes.first().place
            // Saint-Brieuc
            val brittany = lyon.copy(name = "Saint-Brieuc", lat = 48.50758, lon = -2.76500)
            // Rennes
            val rennes = lyon.copy(name = "Rennes", lat = 48.10352, lon = -1.67233)
            fun itinerary(from: Place, to: Place, stops: List<Place>) =
                itinerary.copy(
                    legs =
                        itinerary.legs.mapIndexed { i, leg ->
                            if (i == transit) leg.copy(tripId = stopTimes.first().tripId, tripShortName = "886865", from = from, to = to, intermediateStops = stops) else leg
                        },
                )
            val alerts = sncfAlerts { feed(stationAlert("87473009")) }

            val [leaving, arriving, passing] =
                alerts.addToItineraries(
                    listOf(itinerary(brittany, rennes, emptyList()), itinerary(rennes, brittany, emptyList()), itinerary(lyon, rennes, listOf(brittany))),
                    null,
                ).map { it.legs[transit] }

            assertEquals(1, leaving.from.alerts?.size)
            assertTrue(leaving.to.alerts.isNullOrEmpty())
            assertEquals(1, arriving.to.alerts?.size)
            assertEquals(1, arriving.toDto().pendingAlerts.size)
            assertEquals(itinerary(lyon, rennes, listOf(brittany)).legs[transit], passing)
        }

    @Test
    fun `the feed is not downloaded without SNCF trains, and a feed unavailable changes nothing`() =
        runBlocking {
            val unavailable = sncfAlerts { null }
            val others = stopTimes.filterNot { SncfTrains.isSncfTrip(it.tripId) }

            assertSame(others, unavailable.addToStopTimes(others, null))
            assertEquals(0, requests)
            assertEquals(stopTimes, unavailable.addToStopTimes(stopTimes, null))
            assertEquals(1, requests)
        }

    @Test
    fun `the causes, effects and periods are those of MOTIS`() {
        val alert = alert("1").copy(cause = 9, effect = 1, activePeriod = listOf(GtfsTimeRange(start = 1787562540, end = 0))).toMotis(null)

        assertEquals(AlertCause.MAINTENANCE, alert.cause)
        assertEquals(AlertEffect.NO_SERVICE, alert.effect)
        assertEquals(Instant.fromEpochSeconds(1787562540), alert.communicationPeriod?.single()?.start)
        assertNull(alert("1").copy(cause = 0, effect = 99).toMotis(null).cause)
        assertNull(alert("1").copy(effect = 99).toMotis(null).effect)
    }

    /** Whether the alert of [header] and [description], active from [start] to [end], is given to a train at [time]. */
    private fun given(time: String, header: String, description: String = "", start: String = "2026-12-31T12:21:00+01:00", end: String = "2027-01-01T23:59:00+01:00") =
        GtfsAlert(
            activePeriod = listOf(GtfsTimeRange(Instant.parse(start).epochSeconds, Instant.parse(end).epochSeconds)),
            headerText = translated("de" to "Der Zug wird gelöscht", "fr" to header),
            descriptionText = translated("fr" to description),
        ).toMotis(listOf("de")).isActive(Instant.parse(time), Instant.parse(time))

    @Test
    fun `a cancellation without its day is that of the last day of its period`() {
        // the TGV 8630 of Brest, with the alert of the storm of the next day
        assertFalse(given("2026-12-31T14:13:00+01:00", "Train supprimé"))
        assertTrue(given("2027-01-01T14:13:00+01:00", "Train supprimé"))
        assertTrue(given("2027-01-01T00:10:00+01:00", "<p>Train supprimé.</p>", "<p>certains TGV sont supprimés sur les plages horaires</p>"))
        // published on the day of the train
        assertTrue(given("2026-12-31T14:13:00+01:00", "Train supprimé.", end = "2026-12-31T20:00:00+01:00"))
        // until the arrival after midnight of a train of the day before
        assertTrue(given("2026-12-31T21:00:00+01:00", "Train supprimé", end = "2027-01-01T01:14:00+01:00"))
    }

    @Test
    fun `a train cancelled by the real time has the cancellation without its day before the last one`() =
        runBlocking {
            val running = stopTimes.first().copy(cancelled = false, tripCancelled = false)
            val departure = running.place.departure!!
            // published an hour before the departure, until the next day
            val storm =
                alert("886865", header = translated("fr" to "Train supprimé"))
                    .copy(activePeriod = listOf(GtfsTimeRange((departure - 1.hours).epochSeconds, (departure + 24.hours).epochSeconds)))
            val alerts = sncfAlerts { feed(storm) }
            suspend fun headers(stopTime: StopTime) =
                alerts.addToStopTimes(listOf(stopTime), null).single().place.alerts.activeAlerts(departure).map { it.header }

            assertEquals(emptyList(), headers(running))
            assertEquals(listOf("Train supprimé"), headers(running.copy(tripCancelled = true)))
            assertEquals(listOf("Train supprimé"), headers(running.copy(cancelled = true)))

            val plan = json.decodeFromString<RoutingClient.PlanResponseBody>(javaClass.getResource("/motis/plan.json")!!.readText())
            val itinerary = plan.itineraries.first()
            val leg = itinerary.legs.first { it.tripId != null }.copy(tripId = running.tripId, tripShortName = "886865", alerts = null)
            suspend fun legHeaders(cancelled: Boolean?) =
                alerts.addToItineraries(listOf(itinerary.copy(legs = listOf(leg.copy(cancelled = cancelled)))), null)
                    .single().legs.single().alerts.activeAlerts(departure).map { it.header }

            assertEquals(emptyList(), legHeaders(null))
            assertEquals(listOf("Train supprimé"), legHeaders(true))
        }

    @Test
    fun `a cancellation telling its days, and the other alerts, keep their whole period`() {
        val first = "2026-12-31T14:13:00+01:00"

        assertTrue(given(first, "860666 : train supprimé les 31/12/2026 et 01/01/2027."))
        assertTrue(given(first, "Train supprimé", "Le train 860666 est supprimé les 31/12 et 01/01."))
        assertTrue(given(first, "Trafic fortement perturbé"))
        assertTrue(given(first, "Attention, certaines gares non desservies"))
    }

    @Test
    fun `the text is in the first language translated, else in French, else the first one`() {
        val text = translated("de" to "Störung", "fr" to "Perturbation", "en" to "Disruption")

        assertEquals("Disruption", text.text(listOf("pt", "en-GB")))
        assertEquals("Perturbation", text.text(listOf("pt")))
        assertEquals("Störung", translated("de" to "Störung").text(listOf("en")))
        assertEquals("", null.text(listOf("en")))
    }
}
