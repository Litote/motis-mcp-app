package org.litote.motis.mcp.render

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.litote.motis.mcp.MockMotis
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.TEST_APP_VIEWS
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.respondJson
import org.litote.motis.mcp.transitous
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedImagesTest {
    private val now = Instant.parse("2026-10-12T08:00:00Z")

    private fun images(motis: MockMotis = transitous(), resvg: Resvg? = null): SharedImages {
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(motis.engine)), config, TEST_APP_VIEWS, InMemoryCityStationsStore())
        return SharedImages(server, resvg, "Errance", "Transitous") { now }
    }

    private fun parameters(vararg values: Pair<String, String>) = parametersOf(values.associate { (name, value) -> name to listOf(value) })

    @Test
    fun `the text alternative of a departures board comes from the departures tool, in the language asked`() =
        runBlocking {
            val motis = transitous()
            val answer = images(motis).answer("departures", "txt", parameters("stopId" to "stop", "lang" to "fr", "at" to "2026-10-12T08:00:00Z"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            assertTrue(answer.text.startsWith("Départs · "), answer.text)
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, answer.cacheSeconds)
            // the time of the board is the instant of the URL, the count the rows of a card
            val stopTimes = motis.requests.first { it.url.encodedPath == "/api/v6/stoptimes" }.url.parameters
            assertEquals("2026-10-12T08:00:00Z", stopTimes["time"])
            assertTrue(answer.text.lines().size <= 1 + SharedImages.CARD_ROWS)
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
            val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(transitous().engine)), config, TEST_APP_VIEWS, InMemoryCityStationsStore())
            val answer = SharedImages.of(server, null, config).answer("departures", "txt", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
        }

    @Test
    fun `a tool error is a 404 with its message`() =
        runBlocking {
            // no place of this name
            val motis = MockMotis { respondJson("[]") }
            val answer = images(motis).answer("departures", "txt", parameters("stop" to "Nowhere"))
            assertEquals(HttpStatusCode.NotFound, answer.status)
            assertTrue(answer.text.isNotBlank())
        }

    @Test
    fun `the image of a departures board is a PNG of the layout asked`() =
        runBlocking {
            val resvg = Resvg.load()
            assumeTrue(resvg != null, "libresvg.so not built (./gradlew :server:buildResvg)")
            val card = images(resvg = resvg).answer("departures", "png", parameters("stopId" to "stop"))
            assertEquals(HttpStatusCode.OK, card.status, card.text)
            assertEquals(ContentType.Image.PNG, card.contentType)
            assertEquals(1200, ImageIO.read(card.body.inputStream()).width)
            val full = images(resvg = resvg).answer("departures", "png", parameters("stopId" to "stop", "layout" to "full"))
            assertEquals(1280, ImageIO.read(full.body.inputStream()).width)
        }
}
