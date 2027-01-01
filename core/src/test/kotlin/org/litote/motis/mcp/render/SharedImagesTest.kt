package org.litote.motis.mcp.render

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.litote.motis.mcp.FIXTURES
import org.litote.motis.mcp.MockMotis
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.TEST_APP_VIEW
import org.litote.motis.mcp.ServerStores
import org.litote.motis.mcp.cache.InMemorySharedCache
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.fixture
import org.litote.motis.mcp.respondJson
import org.litote.motis.mcp.transitous
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedImagesTest {
    private val now: Instant = Instant.parse("2026-10-12T08:00:00Z")

    private fun images(motis: MockMotis = transitous(), resvg: Resvg? = null, sharedCache: SharedCache? = null): SharedImages {
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(motis.engine)), config, TEST_APP_VIEW, ServerStores())
        return SharedImages(server, resvg, "Errance", "Transitous", sharedCache = sharedCache ?: NoSharedCache) { now }
    }

    private fun parameters(vararg values: Pair<String, String>) = parametersOf(values.associate { [name, value] -> name to listOf(value) })

    @Test
    fun `the text alternative of a departures board comes from the departures tool, in the language asked`() =
        runBlocking {
            val motis = transitous()
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "lang" to "fr", "at" to "2026-10-12T08:00:00Z"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            assertTrue(answer.text.startsWith("Départs · "), answer.text)
            // the time of the URL is now: its real time changes within minutes
            assertEquals(SharedImages.NOW_CACHE_SECONDS, answer.cacheSeconds)
            // the time of the board is the instant of the URL, the count the rows of a card
            val stopTimes = motis.requests.first { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters
            assertEquals("2026-10-12T08:00:00Z", stopTimes["time"])
            assertTrue(answer.text.lines().size <= 1 + SharedImages.CARD_ROWS)
        }

    @Test
    fun `the board of a railway stop served by many buses asks its trains only, to fill the image`() =
        runBlocking {
            val motis = MockMotis { request -> respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") busyStop(request.url.parameters) else fixture(FIXTURES.getValue(request.url.encodedPath))) }
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "at" to "2026-10-12T08:00:00Z"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            // a train every 15 minutes, among buses every 2 minutes: 2 trains in the first 15 departures
            assertEquals(SharedImages.CARD_ROWS, answer.text.lines().count { "Train" in it }, answer.text)
            val modes = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["radius"] == null }.map { it.url.parameters["mode"] }
            assertEquals(2, modes.size)
            assertNull(modes.first())
            assertTrue(modes.last()!!.split(",").containsAll(listOf("REGIONAL_RAIL", "TRAM")), modes.last())
        }

    @Test
    fun `a board with enough trains, or with the modes of the URL, is asked once`() =
        runBlocking {
            val motis = MockMotis { request -> respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") busyStop(request.url.parameters) else fixture(FIXTURES.getValue(request.url.encodedPath))) }
            images(motis).answer("departures", "txt", parameters("stopId" to "stop", "modes" to "BUS,REGIONAL_RAIL"))
            images(motis).answer("departures", "txt", parameters("stopId" to "stop", "count" to "1"))
            assertEquals(2, motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["radius"] == null })
        }

    @Test
    fun `the board of a station with tabs draws its first tab, its trains without its RER, as the view opens on it`() =
        runBlocking {
            val motis = MockMotis { request -> respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") station(request.url.parameters) else fixture(FIXTURES.getValue(request.url.encodedPath))) }
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "at" to "2026-10-12T08:00:00Z"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            val rows = answer.text.lines().drop(1)
            assertTrue(rows.isNotEmpty() && rows.all { "TGV" in it }, answer.text)
            // the trains around the stop, then the tab, given with the first result: not asked again
            val boards = motis.requests.filter { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["fetchStops"] != "false" && it.url.parameters["pageCursor"] == null }
            assertEquals(2, boards.count { "HIGHSPEED_RAIL" in it.url.parameters["mode"].orEmpty() && "SUBURBAN" in it.url.parameters["mode"].orEmpty() && it.url.parameters["radius"] == "200" })
            // the URL choosing its modes: drawn as asked
            val rer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "at" to "2026-10-12T08:00:00Z", "modes" to "REGIONAL_RAIL"))
            assertTrue(rer.text.lines().drop(1).none { "TGV" in it }, rer.text)
        }

    /**
     * The n next stop times of a station of [parameters], of the modes asked: a TGV every 20 minutes, a RER A every 3
     * minutes, a bus every 5 minutes.
     */
    private fun station(parameters: io.ktor.http.Parameters): String {
        val fixture = Json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val template = fixture.getValue("stopTimes").jsonArray.first().jsonObject
        val n = parameters["n"]!!.toInt()
        val modes = parameters["mode"]?.split(",")
        val start = Instant.parse("2026-10-12T08:00:00Z")
        data class Line(val mode: String, val agency: String, val name: String, val every: Long)
        val lines = listOf(Line("HIGHSPEED_RAIL", "SNCF VOYAGEURS", "TGV INOUI", 1200), Line("REGIONAL_RAIL", "RER", "A", 180), Line("BUS", "RATP", "24", 300))
        val stopTimes =
            lines
                .filter { modes == null || it.mode in modes }
                .flatMap { line -> (0 until n).map { i -> line to start.plusSeconds(i * line.every + 30) } }
                .sortedBy { it.second }
                .take(n)
                .mapIndexed { i, [line, time] ->
                    val place = template.getValue("place").jsonObject
                    val number = if (line.mode == "HIGHSPEED_RAIL") "66${10 + i}" else ""
                    JsonObject(
                        template + mapOf(
                            "mode" to JsonPrimitive(line.mode),
                            "agencyName" to JsonPrimitive(line.agency),
                            "routeShortName" to JsonPrimitive(line.name),
                            "tripShortName" to JsonPrimitive(number),
                            "displayName" to JsonPrimitive("${line.name} $number".trim()),
                            "headsign" to JsonPrimitive("${line.name} $i"),
                            "tripId" to JsonPrimitive("${line.name}-$i"),
                            "place" to JsonObject(place + mapOf("departure" to JsonPrimitive(time.toString()), "scheduledDeparture" to JsonPrimitive(time.toString()))),
                        ),
                    )
                }
        return JsonObject(fixture + ("stopTimes" to JsonArray(stopTimes))).toString()
    }

    /**
     * The n next stop times of a RER stop of [parameters]: a train ("Train <i>") every 15 minutes, among buses every 2
     * minutes ("Bus <i>"); the trains only when a mode is asked.
     */
    private fun busyStop(parameters: io.ktor.http.Parameters): String {
        val fixture = Json.parseToJsonElement(fixture("stoptimes")).jsonObject
        val template = fixture.getValue("stopTimes").jsonArray.first().jsonObject
        val n = parameters["n"]!!.toInt()
        val trainsOnly = parameters["mode"] != null
        val start = Instant.parse("2026-10-12T08:00:00Z")
        val trains = (0 until n).map { i -> Triple("Train $i", "REGIONAL_RAIL", start.plusSeconds(i * 900L + 60)) }
        val buses = if (trainsOnly) emptyList() else (0 until n).map { i -> Triple("Bus $i", "BUS", start.plusSeconds(i * 120L)) }
        val stopTimes =
            (trains + buses).sortedBy { it.third }.take(n).map { [name, mode, time] ->
                val place = template.getValue("place").jsonObject
                JsonObject(
                    template + mapOf(
                        "mode" to JsonPrimitive(mode),
                        "headsign" to JsonPrimitive(name),
                        "tripId" to JsonPrimitive(name),
                        "routeShortName" to JsonPrimitive(if (mode == "BUS") "171" else "C"),
                        "place" to JsonObject(place + mapOf("departure" to JsonPrimitive(time.toString()), "scheduledDeparture" to JsonPrimitive(time.toString()))),
                    ),
                )
            }
        return JsonObject(fixture + ("stopTimes" to JsonArray(stopTimes))).toString()
    }

    @Test
    fun `the image and the text alternative of a URL describe the same result of the tool, also on another instance`() =
        runBlocking {
            val motis = transitous()
            val stoptimes = { motis.requests.count { it.url.encodedPath == "/api/v6/stoptimes" } }
            val shared = InMemorySharedCache()
            val url = parameters("stopId" to "stop", "lang" to "fr", "at" to "2026-10-12T08:00:00Z")
            val first = images(motis, sharedCache = shared)
            val text = first.answer("departures", "txt", url)
            assertEquals(HttpStatusCode.OK, text.status, text.text)
            val calls = stoptimes()
            // the attachment (the image and its text) of the same URL, then the text in the dark theme: no new call
            assertEquals(text.text, (first.attachment("departures", url) as SharedImages.Attachment.Text).text)
            assertEquals(text.text, first.answer("departures", "txt", parameters("stopId" to "stop", "lang" to "fr", "at" to "2026-10-12T08:00:00Z", "theme" to "dark")).text)
            assertEquals(calls, stoptimes())
            // another instance (Lambda) reads the result of the first one in the shared cache
            assertEquals(text.text, images(motis, sharedCache = shared).answer("departures", "txt", url).text)
            assertEquals(calls, stoptimes())
            // another URL calls the tool again
            images(motis, sharedCache = shared).answer("departures", "txt", parameters("stopId" to "stop", "lang" to "en", "at" to "2026-10-12T08:00:00Z"))
            assertTrue(stoptimes() > calls)
        }

    @Test
    fun `a time fixed by the URL is kept an hour out of the hours of the real time, until it enters them`() =
        runBlocking {
            val images = images()
            fun cacheSeconds(at: String): Int? = runBlocking { images.answer("departures", "txt", parameters("stopId" to "stop", "at" to at)).also { assertEquals(HttpStatusCode.OK, it.status, "$at: ${it.text}") }.cacheSeconds }
            // now is 2026-10-12T08:00:00Z: an hour before it to 3 hours after it, a minute
            assertEquals(SharedImages.NOW_CACHE_SECONDS, cacheSeconds("2026-10-12T07:00:00Z"))
            assertEquals(SharedImages.NOW_CACHE_SECONDS, cacheSeconds("2026-10-12T11:00:00Z"))
            // out of them: an hour, the past or tomorrow
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, cacheSeconds("2026-10-12T06:59:00Z"))
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, cacheSeconds("2026-10-13T08:00:00Z"))
            // in 3 hours and a half: until it is in 3 hours, half an hour
            assertEquals(1800, cacheSeconds("2026-10-12T11:30:00Z"))
        }

    @Test
    fun `without a time, the board of now is cached a minute, in English without a language`() =
        runBlocking {
            val answer = images().answer("departures", "txt", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            assertTrue(answer.text.startsWith("Departures · "), answer.text)
            assertEquals(SharedImages.NOW_CACHE_SECONDS, answer.cacheSeconds)
        }

    @Test
    fun `invalid requests are rejected without calling MOTIS`() =
        runBlocking {
            val motis = transitous()
            val images = images(motis)
            assertEquals(HttpStatusCode.NotFound, images.answer("unknown", "png", parameters()).status)
            assertEquals(HttpStatusCode.NotFound, images.answer("departures", "gif", parameters("stop" to "Lyon")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("departures", "txt", parameters()).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("departures", "txt", parameters("stop" to "Lyon", "at" to "tomorrow")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("departures", "txt", parameters("stop" to "Lyon", "layout" to "huge")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("departures", "txt", parameters("stop" to "Lyon", "theme" to "blue")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("departures", "txt", parameters("stop" to "Lyon", "count" to "1000")).status)
            assertTrue(motis.requests.isEmpty())
        }

    @Test
    fun `without resvg, the text alternatives work and the images are unavailable`() =
        runBlocking {
            assertEquals(HttpStatusCode.ServiceUnavailable, images().answer("departures", "png", parameters("stopId" to "stop")).status)
        }

    @Test
    fun `the images of a server are signed with its title and the source of its data`() =
        runBlocking {
            assertEquals("Transitous", SharedImages.sourceOf(MotisMcpConfig.DEFAULT_BASE_URL))
            assertEquals("motis.example.org", SharedImages.sourceOf("http://motis.example.org:8080/api"))
            assertNull(SharedImages.sourceOf("motis.example.org"))
            val config = MotisMcpConfig(contact = "https://example.org/tests")
            val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(transitous().engine)), config, TEST_APP_VIEW, ServerStores())
            val answer = SharedImages.of(server, null, config).answer("departures", "txt", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
        }

    @Test
    fun `an invalid argument of the tool is a 400, a failure of MOTIS a 5xx not cached`() =
        runBlocking {
            val invalid = images().answer("departures", "txt", parameters("stopId" to "stop", "modes" to "FOO"))
            assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.text)
            assertTrue(invalid.text.startsWith("Invalid argument"), invalid.text)
            assertEquals(60, invalid.cacheSeconds)
            val unavailable = images(MockMotis { respondJson("", HttpStatusCode.ServiceUnavailable) }).answer("departures", "txt", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status, unavailable.text)
            assertNull(unavailable.cacheSeconds)
            val failed = images(MockMotis { respondJson("", HttpStatusCode.NotImplemented) }).answer("departures", "txt", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.BadGateway, failed.status, failed.text)
            assertNull(failed.cacheSeconds)
        }

    @Test
    fun `an unknown stop id is a 404, cached a minute`() =
        runBlocking {
            val motis = MockMotis { respondJson("""{"error":"no radius: stop_found=false, center_parsed=false"}""", HttpStatusCode.BadRequest) }
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "fr-horaires-sncf_XXX"))
            assertEquals(HttpStatusCode.NotFound, answer.status, answer.text)
            assertTrue(answer.text.startsWith("Unknown stop id"), answer.text)
            assertEquals(60, answer.cacheSeconds)
        }

    @Test
    fun `an instant with an offset is read with the + of the URL decoded as a space`() =
        runBlocking {
            val answer = images().answer("departures", "txt", parameters("stopId" to "stop", "at" to "2026-10-12T10:00:00 02:00"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
        }

    @Test
    fun `an unknown place is a 404 with the message of the tool`() =
        runBlocking {
            // no place of this name, nor stop of this id
            val motis =
                MockMotis { request ->
                    if (request.url.encodedPath == "/api/v6/stoptimes") respondJson("""{"error":"stop not found"}""", HttpStatusCode.NotFound) else respondJson("[]")
                }
            val answer = images(motis).answer("departures", "txt", parameters("stop" to "Nowhere"))
            assertEquals(HttpStatusCode.NotFound, answer.status)
            assertTrue(answer.text.startsWith("No place found"), answer.text)
            assertEquals(60, answer.cacheSeconds)
            // with a local time: the time zone of the stop is not read from the error (the bot asking "paris nantes demain")
            val timed = images(motis).attachment("departures", parameters("stop" to "Nowhere", "time" to "2026-10-13T08:00"))
            assertEquals(HttpStatusCode.NotFound, (timed as SharedImages.Attachment.Failure).status)
            assertEquals("Nowhere", timed.notFound)
        }

    @Test
    fun `a local time of departures is read by the tool in the time zone of the stop, and fixes the image`() =
        runBlocking {
            val motis = transitous()
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "time" to "2026-10-12T10:00"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            // 10:00 in Paris is now: kept a minute, as now
            assertEquals(SharedImages.NOW_CACHE_SECONDS, answer.cacheSeconds)
            // 22:00 in Paris, 12 hours after now: an hour (it would be in the hours of the real time read in UTC + 14)
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, images(motis).answer("departures", "txt", parameters("stopId" to "stop", "time" to "2026-10-12T22:00")).cacheSeconds)
            // the first request reads the time zone of the stop: Lyon Part Dieu, 10:00 in Paris in October
            val stopTimes = motis.requests.first { it.url.encodedPath == "/api/v6/stoptimes" && it.url.parameters["time"] != null }.url.parameters
            assertEquals("2026-10-12T08:00:00Z", stopTimes["time"])
        }

    @Test
    fun `an attachment is the text alternative of the result without resvg, the error of the tool without result`() =
        runBlocking {
            val parameters = parameters("stopId" to "stop", "lang" to "fr", "layout" to "full")
            val attachment = images().attachment("departures", parameters)
            assertTrue(attachment is SharedImages.Attachment.Text, attachment.toString())
            assertEquals(images().answer("departures", "txt", parameters).text, attachment.text)
            val nowhere =
                MockMotis { request ->
                    if (request.url.encodedPath == "/api/v6/stoptimes") respondJson("""{"error":"stop not found"}""", HttpStatusCode.NotFound) else respondJson("[]")
                }
            val failure = images(nowhere).attachment("departures", parameters("stop" to "Nowhere"))
            assertTrue(failure is SharedImages.Attachment.Failure, failure.toString())
            assertEquals(HttpStatusCode.NotFound, failure.status)
            // the place not found, to tell it in the language of the reader
            assertEquals("Nowhere", failure.notFound)
            assertNull(failure.ambiguous)
            assertEquals(HttpStatusCode.NotFound, (images().attachment("unknown", parameters) as SharedImages.Attachment.Failure).status)
        }

    @Test
    fun `an attachment of a board without departure is empty, its text telling there is none`() =
        runBlocking {
            val empty = JsonObject(Json.parseToJsonElement(fixture("stoptimes")).jsonObject + ("stopTimes" to JsonArray(emptyList()))).toString()
            val motis = MockMotis { request -> respondJson(if (request.url.encodedPath == "/api/v6/stoptimes") empty else fixture(FIXTURES.getValue(request.url.encodedPath))) }
            val attachment = images(motis).attachment("departures", parameters("stopId" to "stop", "lang" to "fr", "layout" to "full"))
            assertTrue(attachment is SharedImages.Attachment.Empty, attachment.toString())
            assertTrue(attachment.text.startsWith("Départs · "), attachment.text)
        }

    @Test
    fun `the stops of a train by its number at a station are a text only, with the link of its trip`() =
        runBlocking {
            val parameters = parameters("train" to "6633", "stopId" to "stop", "time" to "2026-10-12T23:00", "lang" to "fr", "layout" to "full")
            val attachment = images().attachment("trip", parameters)
            assertTrue(attachment is SharedImages.Attachment.Text, attachment.text)
            // the number and terminus of the train, then its stops
            assertEquals(
                "6633 Lyon Perrache\n21:00 Paris Gare de Lyon Hall 1 - 2\n22:23 Le Creusot-TGV\n22:44 Mâcon - Loché TGV\n23:16 Lyon Part Dieu\n23:24 Lyon Perrache",
                attachment.text,
            )
            // shorter: from the station where it was asked (Lyon Part Dieu), where the train goes
            assertEquals("6633 Lyon Perrache\n23:16 Lyon Part Dieu\n23:24 Lyon Perrache", attachment.short)
            assertEquals("20261012_21:00_fr-horaires-sncf_FR:ServiceJourney::SN6633FERRE_12999392", attachment.link?.get("tripId"))
            assertEquals("Europe/Paris", attachment.zone?.id)
            assertEquals(attachment.text, images().answer("trip", "txt", parameters).text)
            assertEquals(HttpStatusCode.NotFound, images().answer("trip", "png", parameters).status)
            assertEquals(HttpStatusCode.BadRequest, (images().attachment("trip", parameters("train" to "6633")) as SharedImages.Attachment.Failure).status)
            // by the name of the station at an instant, the same train
            val byName = images().attachment("trip", parameters("train" to "6633", "stop" to "Lyon Part-Dieu", "at" to "2026-10-12T21:00:00Z", "lang" to "fr"))
            assertEquals(attachment.text, byName.text)
            // by its trip: the whole trip only, without other trains
            val byTrip = images().attachment("trip", parameters("tripId" to attachment.link!!["tripId"]!!, "lang" to "fr"))
            assertTrue(byTrip is SharedImages.Attachment.Text, byTrip.text)
            assertEquals(attachment.text, byTrip.text)
            assertNull(byTrip.short)
            assertEquals(emptyList(), byTrip.otherTrains)
        }

    @Test
    fun `the failure of an ambiguous place gives its candidates, to show them in the language of the reader`() =
        runBlocking {
            val homonyms =
                MockMotis {
                    respondJson(
                        """
                        [
                          {"id":"bordeaux","name":"Saint Michel","type":"STOP","lat":44.834,"lon":-0.563,"score":-21.85,"areas":[{"name":"Bordeaux","adminLevel":8,"matched":false,"default":true}],"tokens":[]},
                          {"id":"bourges","name":"Saint Michel","type":"STOP","lat":47.105,"lon":2.424,"score":-21.5,"areas":[{"name":"Bourges","adminLevel":8,"matched":false,"default":true}],"tokens":[]}
                        ]
                        """.trimIndent(),
                    )
                }
            val failure = images(homonyms).attachment("departures", parameters("stop" to "Saint-Michel"))
            // the preview of its link: the image of the site
            Resvg.load()?.let { resvg ->
                val preview = images(homonyms, resvg).answer("departures", "png", parameters("stop" to "Saint-Michel", "layout" to "card"))
                assertEquals(HttpStatusCode.Found to SharedImages.SITE_PREVIEW, preview.status to preview.location)
            }
            assertTrue(failure is SharedImages.Attachment.Failure, failure.toString())
            val ambiguous = failure.ambiguous!!
            assertEquals("Saint-Michel", ambiguous.input)
            assertEquals(listOf("Saint Michel, Bordeaux", "Saint Michel, Bourges"), ambiguous.candidates.map { it.text })
            assertEquals(listOf("Bordeaux", "Bourges"), ambiguous.candidates.map { it.area })
            assertNull(images().attachment("unknown", parameters()).let { (it as SharedImages.Attachment.Failure).ambiguous })
        }

    @Test
    fun `an attachment is the PNG of the result with its text alternative`() =
        runBlocking {
            val resvg = Resvg.load()
            assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
            val attachment = images(resvg = resvg).attachment("departures", parameters("stopId" to "stop", "layout" to "full"))
            assertTrue(attachment is SharedImages.Attachment.Image, attachment.toString())
            assertEquals(1280, ImageIO.read(attachment.png.inputStream()).width)
            assertTrue(attachment.text.startsWith("Departures · "), attachment.text)
        }

    @Test
    fun `the image of a departures board is a PNG of the layout asked`() =
        runBlocking {
            val resvg = Resvg.load()
            assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
            val card = images(resvg = resvg).answer("departures", "png", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.OK, card.status, card.text)
            assertEquals(ContentType.Image.PNG, card.contentType)
            assertEquals(1200, ImageIO.read(card.body.inputStream()).width)
            val full = images(resvg = resvg).answer("departures", "png", parameters("stopId" to "stop", "layout" to "full"))
            assertEquals(1280, ImageIO.read(full.body.inputStream()).width)
            // a name in letters the fonts do not have: refused rather than drawn blank, its text alternative still works
            val tokyo =
                MockMotis { request ->
                    val stopTimes = request.url.encodedPath == "/api/v6/stoptimes"
                    respondJson(if (stopTimes) fixture("stoptimes").replace("\"Lyon Part Dieu\"", "\"東京駅\"") else error("unexpected ${request.url}"))
                }
            // a link preview (layout=card, as the pages /v ask it): the image of the site
            val preview = images(tokyo, resvg).answer("departures", "png", parameters("stopId" to "stop", "layout" to "card"))
            assertEquals(HttpStatusCode.Found, preview.status, preview.text)
            assertEquals(SharedImages.SITE_PREVIEW, preview.location)
            assertEquals(HttpStatusCode.UnprocessableEntity, images(tokyo, resvg).answer("departures", "png", parameters("stopId" to "stop")).status)
            val refused = images(tokyo, resvg).answer("departures", "png", parameters("stopId" to "stop", "layout" to "full"))
            assertEquals(HttpStatusCode.UnprocessableEntity, refused.status, refused.text)
            assertTrue("東京駅" in refused.text, refused.text)
            assertEquals(HttpStatusCode.OK, images(tokyo, resvg).answer("departures", "txt", parameters("stopId" to "stop")).status)
        }

    @Test
    fun `a train asked by its number is kept a minute during the day after the time asked`() =
        runBlocking {
            suspend fun cacheSeconds(time: String): Int? =
                images().answer("trip", "txt", parameters("train" to "6633", "stopId" to "stop", "time" to time)).also { assertEquals(HttpStatusCode.OK, it.status, it.text) }.cacheSeconds
            // now is 10:00 in Paris: the train of today, searched from the start of the day
            assertEquals(SharedImages.NOW_CACHE_SECONDS, cacheSeconds("2026-10-12T02:00"))
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, cacheSeconds("2026-10-11T02:00"))
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, cacheSeconds("2026-10-13T02:00"))
        }
}
