package org.litote.motis.mcp.render

import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.TEST_APP_VIEW
import org.litote.motis.mcp.ServerStores
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.LegDto
import org.litote.motis.mcp.dto.LegPolylines
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.Polyline
import org.litote.motis.mcp.dto.PolylineCodec
import org.litote.motis.mcp.dto.withTrains
import org.litote.motis.mcp.transitous
import java.io.File
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val AT: Instant = Instant.parse("2026-12-05T07:00:00Z")

private val PARIS_EST: PlaceDto = PlaceDto(name = "Paris Est", lat = 48.8768, lon = 2.3592, tz = "Europe/Paris", track = "3")
private val STRASBOURG: PlaceDto = PlaceDto(name = "Strasbourg", lat = 48.5850, lon = 7.7342, tz = "Europe/Paris", track = "1")
private val KARLSRUHE: PlaceDto = PlaceDto(name = "Karlsruhe Hbf", lat = 49.0094, lon = 8.4044, tz = "Europe/Berlin", track = "4")
private val FRANKFURT: PlaceDto = PlaceDto(name = "Frankfurt (Main) Hauptbahnhof", lat = 50.1071, lon = 8.6638, tz = "Europe/Berlin", track = "19")
private val HOME: PlaceDto = PlaceDto(name = "10 rue de Metz", lat = 48.8722, lon = 2.3550, tz = "Europe/Paris")

private fun leg(
    mode: String,
    from: PlaceDto,
    to: PlaceDto,
    start: String,
    end: String,
    line: String? = null,
    agency: String? = null,
    headsign: String? = null,
    trainNumber: String? = null,
    stops: Int = 0,
    color: String? = null,
) = LegDto(
    mode = mode, from = from, to = to, startTime = start, endTime = end, scheduledStartTime = start, scheduledEndTime = end,
    durationSeconds = (Instant.parse(end).epochSecond - Instant.parse(start).epochSecond), realTime = false,
    distanceMeters = if (line == null) 650.0 else null, line = line, headsign = headsign, agency = agency, routeColor = color,
    tripId = line?.let { "trip-$it" }, trainNumber = trainNumber,
    intermediateStops = List(stops) { PlaceDto(name = "Stop $it", lat = 0.0, lon = 0.0) },
)

private fun itinerary(vararg legs: LegDto) =
    ItineraryDto(
        startTime = legs.first().startTime, endTime = legs.last().endTime,
        durationSeconds = Instant.parse(legs.last().endTime).epochSecond - Instant.parse(legs.first().startTime).epochSecond,
        transfers = (legs.count { it.line != null } - 1).toLong().coerceAtLeast(0), legs = legs.toList(),
    )

/** Itineraries from Paris to Frankfurt, as the server gives them (their trains), with the paths of their legs. */
private val PARIS_FRANKFURT: JourneyResult =
    JourneyResult(
        from = HOME.copy(area = "Paris"),
        to = FRANKFURT,
        itineraries =
            listOf(
                itinerary(
                    leg("WALK", HOME, PARIS_EST, "2026-12-05T07:02:00Z", "2026-12-05T07:10:00Z"),
                    leg("HIGHSPEED_RAIL", PARIS_EST, FRANKFURT, "2026-12-05T07:10:00Z", "2026-12-05T11:02:00Z", "ICE 9553", "DB Fernverkehr AG", "Frankfurt (Main) Hauptbahnhof", "9553", 3, "EC0016"),
                ),
                itinerary(
                    leg("HIGHSPEED_RAIL", PARIS_EST, STRASBOURG, "2026-12-05T08:07:00Z", "2026-12-05T09:53:00Z", "TGV INOUI", "SNCF VOYAGEURS", "Strasbourg", "9575", 1),
                    leg("REGIONAL_RAIL", STRASBOURG, KARLSRUHE, "2026-12-05T10:08:00Z", "2026-12-05T11:20:00Z", "RE 2", "DB Regio", "Karlsruhe Hbf", "RE 2 - 2229", 6),
                    leg("HIGHSPEED_RAIL", KARLSRUHE, FRANKFURT, "2026-12-05T11:40:00Z", "2026-12-05T12:45:00Z", "ICE 104", "DB Fernverkehr AG", "Amsterdam Centraal", "104", 2, "EC0016"),
                ),
                itinerary(
                    leg("HIGHSPEED_RAIL", PARIS_EST, FRANKFURT, "2026-12-05T09:55:00Z", "2026-12-05T13:49:00Z", "ICE 9557", "DB Fernverkehr AG", "Frankfurt (Main) Hauptbahnhof", "9557", 4, "EC0016"),
                ),
                // arriving after midnight: the mark of the next day
                itinerary(
                    leg("HIGHSPEED_RAIL", PARIS_EST, FRANKFURT, "2026-12-05T21:10:00Z", "2026-12-05T23:20:00Z", "OUIGO", "OUIGO", "Frankfurt (Main) Hauptbahnhof", "7805", 4),
                ),
            ),
        direct = emptyList(),
    ).withTrains()

private fun path(vararg points: Pair<Double, Double>) = Polyline(PolylineCodec.encode(points.toList(), 6), 6)

private val PATHS: LegPolylines =
    LegPolylines(
        itineraries =
            listOf(
                listOf(
                    path(HOME.lat to HOME.lon, 48.874 to 2.357, PARIS_EST.lat to PARIS_EST.lon),
                    path(PARIS_EST.lat to PARIS_EST.lon, 48.95 to 4.0, 49.12 to 6.18, 49.23 to 7.0, 49.44 to 7.77, 49.48 to 8.47, FRANKFURT.lat to FRANKFURT.lon),
                ),
            ),
    )

private fun parameters(vararg values: Pair<String, String>) = parametersOf(values.associate { [name, value] -> name to listOf(value) })

class JourneyImageTest {
    private val resvg: Resvg? by lazy { Resvg.load() }

    @Test
    fun `the plural forms of the languages of the images`() {
        assertEquals(listOf("one", "other", "other"), listOf(1L, 2L, 0L).map { Messages.pluralCategory("en", it) })
        assertEquals(listOf("one", "one", "other"), listOf(0L, 1L, 2L).map { Messages.pluralCategory("fr", it) })
        assertEquals(listOf("one", "few", "many", "many", "few"), listOf(1L, 2L, 5L, 12L, 22L).map { Messages.pluralCategory("pl", it) })
        assertEquals(listOf("one", "few", "many", "one", "many"), listOf(1L, 3L, 5L, 21L, 11L).map { Messages.pluralCategory("ru", it) })
        assertEquals(listOf("other", "one"), listOf(0L, 1L).map { Messages.pluralCategory("pt-PT", it) })
        // as Intl.PluralRules (CLDR): 101 is "few" in Romanian
        assertEquals(listOf("few", "one", "few", "other", "few", "other"), listOf(0L, 1L, 19L, 20L, 101L, 120L).map { Messages.pluralCategory("ro", it) })
        assertEquals("2 correspondances", Messages.of("fr").plural("transfers", 2))
        assertEquals("0 correspondance", Messages.of("fr").plural("transfers", 0))
        assertEquals("5 пересадок", Messages.of("ru").plural("transfers", 5))
    }

    @Test
    fun `the itineraries of a journey, as in the list of the view`() {
        val image = JourneyImage(PARIS_FRANKFURT, PATHS, Layout.CARD, Messages.of("fr"), AT, "Errance", "Transitous")
        val svg = image.svg().content
        assertTrue(svg.contains(">10 rue de Metz (Paris) – Frankfurt (Main) Hauptbahnhof</text>"), svg)
        assertTrue(svg.contains(">08:02 – 12:02</text>"), svg)
        assertTrue(svg.contains(">4 h 00 · direct</text>"), svg)
        assertTrue(svg.contains(">22:10 – 00:20 J+1</text>"), svg)
        // the badges: the ICE in its color, the logo of the TGV INOUI with its number
        assertTrue(svg.contains("""fill="#EC0016""""), svg)
        assertTrue(svg.contains(">9575</text>") && svg.contains("<image "), svg)
        // the card has no detail
        assertFalse(svg.contains("<polyline"), svg)
        assertNull(image.undrawableText())
        val alt = image.altText()
        assertTrue(alt.startsWith("10 rue de Metz (Paris) → Frankfurt (Main) Hauptbahnhof · sam. 5 déc.\n08:02 → 12:02 · 4 h 00 · direct · ICE 9553"), alt)
        // the number of a train once, not again after a line that has it ("ICE 9553")
        assertEquals("08:02 → 12:02 · 4 h 00 · direct · ICE 9553", alt.lines()[1])
        assertTrue(alt.lines().any { it.endsWith(" · TGV INOUI 9575, RE 2 2229, ICE 104") }, alt)
    }

    @Test
    fun `an address or a position as origin or destination has the time zone of the legs`() {
        // MOTIS gives no time zone to the places of a journey that are not stops, the walk from the address included
        val noTz = { place: PlaceDto -> if (place.name == HOME.name) place.copy(tz = null) else place }
        val journey =
            PARIS_FRANKFURT.copy(
                from = PARIS_FRANKFURT.from.copy(tz = null),
                to = FRANKFURT.copy(tz = null),
                itineraries = PARIS_FRANKFURT.itineraries.map { itinerary -> itinerary.copy(legs = itinerary.legs.map { it.copy(from = noTz(it.from), to = noTz(it.to)) }) },
            )
        assertEquals("Europe/Paris", JourneyImage.originTimeZone(journey))
        // the destination without time zone: the one of the stop where the last leg ends
        assertEquals("Europe/Berlin", JourneyImage.destinationTimeZone(journey))
        val svg = JourneyImage(journey, null, Layout.CARD, Messages.of("fr"), AT, null, null).svg().content
        assertTrue(svg.contains(">08:02 – 12:02</text>"), svg)
        assertTrue(svg.contains(">22:10 – 00:20 J+1</text>"), svg)
    }

    @Test
    fun `the day under the title is the one of the first itinerary, the marks of the other days from the day asked`() {
        // asked at 23:50 in Paris on Friday: the itineraries leave on Saturday
        val image = JourneyImage(PARIS_FRANKFURT, null, Layout.CARD, Messages.of("fr"), Instant.parse("2026-12-04T22:50:00Z"), null, null)
        val alt = image.altText()
        assertTrue(alt.lines()[0].endsWith(" · sam. 5 déc."), alt)
        assertTrue(alt.lines()[1].startsWith("08:02 J+1 → 12:02 J+1"), alt)
    }

    @Test
    fun `the itinerary chosen in an older link is highlighted and detailed, by its scheduled departure and arrival`() {
        val chosen = ChosenItinerary.parse("2026-12-05T08:07:00Z/2026-12-05T12:45:00Z")
        assertEquals(chosen, ChosenItinerary.Transit.of(PARIS_FRANKFURT.itineraries[1]))
        val full = JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null, selected = chosen)
        // the legs of the second itinerary in the text, not those of the first
        assertTrue(full.altText().contains("\n09:07 Paris Est · track 3 · TGV INOUI"), full.altText())
        assertFalse(full.altText().contains("ICE 9553 · "), full.altText())
        assertTrue(full.svg().content.contains("#e4e9fe"), "the row of the itinerary chosen")

        // not in the result (the same departure, another arrival): the image of the journey, the first one detailed and no row highlighted
        val missing = JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null, selected = ChosenItinerary.parse("2026-12-05T08:07:00Z/2026-12-05T13:00:00Z"))
        assertFalse(missing.svg().content.contains("#e4e9fe"))
        assertEquals(JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null).altText(), missing.altText())
    }

    @Test
    fun `the itinerary chosen in the view is found by its rank`() {
        val chosen = ChosenItinerary.parse("2")
        assertEquals(ChosenItinerary.Ranked(2), chosen)
        val full = JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null, selected = chosen)
        assertTrue(full.altText().contains("\n09:07 Paris Est · track 3 · TGV INOUI"), full.altText())
        assertTrue(full.svg().content.contains("#e4e9fe"), "the row of the itinerary chosen")

        // beyond the itineraries by public transport: none chosen
        val beyond = JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null, selected = ChosenItinerary.parse("9"))
        assertFalse(beyond.svg().content.contains("#e4e9fe"))
        assertNull(ChosenItinerary.parse("0"))
    }

    @Test
    fun `the journey of the dark theme has the colors of the dark views, its dark lines outlined and lightened`() {
        // the itinerary by TGV INOUI detailed: its map and timeline
        val tgv = ChosenItinerary.parse("2")
        val dark = JourneyImage(PARIS_FRANKFURT, PATHS, Layout.FULL, Messages.of("en"), AT, null, null, selected = tgv, theme = Theme.DARK).svg().content
        assertTrue("""fill="#1e1f22"/>""" in dark, dark)
        assertTrue("""fill="#2a2b2f"""" in dark, dark)
        // the TGV INOUI: its logo on the blue of the SNCF boards, outlined; its path lightened
        assertTrue("""fill="${LineColors.SNCF_BLUE}" stroke="#45474d" stroke-width="2"/>""" in dark, dark)
        val path = LineColors.shade(LineColors.SNCF_BLUE, 0.45)
        assertTrue("""stroke="$path"""" in dark, dark)
        assertFalse("""stroke="${LineColors.SNCF_BLUE}" stroke-width="6"""" in dark, dark)
        val light = JourneyImage(PARIS_FRANKFURT, PATHS, Layout.FULL, Messages.of("en"), AT, null, null, selected = tgv).svg().content
        assertFalse("#1e1f22" in light)
        assertTrue("""stroke="${LineColors.SNCF_BLUE}" stroke-width="6"""" in light, light)
    }

    @Test
    fun `two itineraries on the same first train are told apart by their arrival`() {
        val first = PARIS_FRANKFURT.itineraries[0]
        // the same walk and train, then a slower end
        val other = itinerary(first.legs[0], first.legs[1].copy(endTime = "2026-12-05T11:30:00Z", scheduledEndTime = "2026-12-05T11:30:00Z"))
        val journey = PARIS_FRANKFURT.copy(itineraries = listOf(first, other))
        val image = JourneyImage(journey, null, Layout.FULL, Messages.of("en"), AT, null, null, selected = ChosenItinerary.Transit.of(other))
        assertTrue(image.altText().contains("\n08:10 Paris Est · track 3 · ICE 9553 · 12:30 "), image.altText())
    }

    @Test
    fun `the detail starts at the origin and ends at the destination, with their times`() {
        val image = JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null)
        assertTrue(image.altText().contains("\n08:02 10 rue de Metz (Paris) · "), image.altText())
        assertTrue(image.altText().contains(" · 08:10 Paris Est\n08:10 Paris Est"), image.altText())
    }

    @Test
    fun `the itinerary chosen after the rows drawn takes the place of the last one`() {
        val walk = itinerary(leg("WALK", HOME, FRANKFURT, "2026-12-05T07:00:00Z", "2026-12-06T13:00:00Z"))
        val journey = PARIS_FRANKFURT.copy(direct = listOf(walk))
        // a direct one, named by its mode: its times are those of the request
        assertEquals(ChosenItinerary.Direct("WALK"), ChosenItinerary.parse("WALK"))
        val card = JourneyImage(journey, null, Layout.CARD, Messages.of("en"), AT, null, null, maxRows = 3, selected = ChosenItinerary.parse("WALK"))
        val rows = card.altText().lines().drop(1).filter { "→" in it }
        assertEquals(3, rows.size, card.altText())
        assertTrue(rows[2].startsWith("08:00 → 14:00"), card.altText())
        assertTrue(card.svg().content.contains("#e4e9fe"))
    }

    @Test
    fun `an itinerary of a link edited by hand names none`() {
        assertNull(ChosenItinerary.parse("2026-12-07T10"))
        assertNull(ChosenItinerary.parse("2026-12-07T10:07:00Z"))
        assertNull(ChosenItinerary.parse("2026-12-07T10:07:00Z/soon"))
        assertEquals(
            ChosenItinerary.Transit(Instant.parse("2026-12-07T09:07:00Z"), Instant.parse("2026-12-07T11:00:00Z")),
            ChosenItinerary.parse("2026-12-07T10:07:00 01:00/2026-12-07T11:00:00Z"),
        )
    }

    @Test
    fun `a train number is left out only when the line has it as a word`() {
        val leg = leg("REGIONAL_RAIL", STRASBOURG, KARLSRUHE, "2026-12-05T10:08:00Z", "2026-12-05T11:20:00Z", "RE 12", "DB Regio", "Karlsruhe Hbf", "1", 6)
        val journey = PARIS_FRANKFURT.copy(itineraries = listOf(itinerary(leg))).withTrains()
        val alt = JourneyImage(journey, null, Layout.CARD, Messages.of("en"), AT, null, null).altText()
        assertTrue(alt.lines()[1].endsWith(" · RE 12 1"), alt)
    }

    @Test
    fun `a position is named as in the view, not START or END`() {
        val start = PlaceDto(name = "START", lat = 48.87, lon = 2.35)
        val end = PlaceDto(name = "END", lat = 50.1, lon = 8.66)
        val journey =
            PARIS_FRANKFURT.copy(
                from = start,
                to = end,
                itineraries =
                    listOf(
                        itinerary(
                            leg("WALK", start, PARIS_EST, "2026-12-05T07:02:00Z", "2026-12-05T07:10:00Z"),
                            leg("HIGHSPEED_RAIL", PARIS_EST, FRANKFURT, "2026-12-05T07:10:00Z", "2026-12-05T11:02:00Z", "ICE 9553", "DB Fernverkehr AG", "Frankfurt (Main) Hauptbahnhof", "9553", 3, "EC0016"),
                            leg("WALK", FRANKFURT, end, "2026-12-05T11:02:00Z", "2026-12-05T11:10:00Z"),
                        ),
                    ),
            ).withTrains()
        val image = JourneyImage(journey, null, Layout.FULL, Messages.of("fr"), AT, null, null)
        assertTrue(image.altText().startsWith("Départ → Arrivée · "), image.altText())
        assertFalse(image.svg().content.contains("START"), image.svg().content)
    }

    @Test
    fun `a stop without time zone in the timeline has the one of the journey`() {
        // an on-demand ride from an address: its place has no time zone
        val ride = leg("FLEX", HOME.copy(tz = null), PARIS_EST, "2026-12-05T07:02:00Z", "2026-12-05T07:10:00Z", "Flex", "Flex", "Paris Est")
        val journey = PARIS_FRANKFURT.copy(itineraries = listOf(itinerary(ride))).withTrains()
        val image = JourneyImage(journey, null, Layout.FULL, Messages.of("en"), AT, null, null)
        assertTrue(image.svg().content.contains(">08:02</text>"), image.svg().content)
        assertTrue(image.altText().contains("\n08:02 10 rue de Metz · Flex · 08:10 Paris Est"), image.altText())
    }

    @Test
    fun `the timeline writes the number of a train beside its line, and the mark of another day under the time`() {
        val re = JourneyImage(PARIS_FRANKFURT.copy(itineraries = listOf(PARIS_FRANKFURT.itineraries[1])), null, Layout.FULL, Messages.of("en"), AT, null, null).svg().content
        assertTrue(re.contains(">2229</text>"), re)
        assertFalse(re.contains("RE 2 - 2229"), re)
        val night = JourneyImage(PARIS_FRANKFURT.copy(itineraries = listOf(PARIS_FRANKFURT.itineraries[3])), null, Layout.FULL, Messages.of("fr"), AT, null, null).svg().content
        assertTrue(night.contains(">00:20</text>") && night.contains(">J+1</text>"), night)
    }

    @Test
    fun `the full image details the first itinerary beside its paths`() {
        val image = JourneyImage(PARIS_FRANKFURT, PATHS, Layout.FULL, Messages.of("en"), AT, "Errance", "Transitous")
        val svg = image.svg()
        assertEquals(1280, svg.width)
        // the paths: the walk dotted, the ICE in its color on a white casing
        assertTrue(svg.content.contains("stroke-dasharray"), svg.content)
        assertTrue(svg.content.contains("""<polyline points="""") && svg.content.contains("""stroke="#EC0016""""), svg.content)
        // the stops of the timeline, their track, the stops of the leg
        assertTrue(svg.content.contains(">Paris Est</text>") && svg.content.contains(">track 3</text>"), svg.content)
        assertTrue(svg.content.contains(">3 stops · 3 h 52 · DB Fernverkehr AG</text>"), svg.content)
        assertTrue(svg.content.contains(">Walk · 8 min · 650 m</text>"), svg.content)
        assertTrue(image.altText().contains("\n08:10 Paris Est · track 3 · ICE 9553 · 12:02 Frankfurt (Main) Hauptbahnhof"), image.altText())
        // without the paths (another server): straight lines between the ends of the legs
        assertTrue(JourneyImage(PARIS_FRANKFURT, null, Layout.FULL, Messages.of("en"), AT, null, null).svg().content.contains("<polyline"))
    }

    @Test
    fun `a track the fonts cannot draw refuses the full image, a blank one is left out`() {
        fun withTrack(track: String) =
            PARIS_FRANKFURT.copy(
                itineraries =
                    listOf(
                        itinerary(
                            leg("HIGHSPEED_RAIL", PARIS_EST.copy(track = track), FRANKFURT, "2026-12-05T07:10:00Z", "2026-12-05T11:02:00Z", "ICE 9553", "DB Fernverkehr AG", "Frankfurt (Main) Hauptbahnhof", "9553", 3, "EC0016"),
                        ),
                    ),
            )
        assertEquals("1番線", JourneyImage(withTrack("1番線"), null, Layout.FULL, Messages.of("en"), AT, null, null).undrawableText())
        // the card has no timeline: its tracks are not drawn
        assertNull(JourneyImage(withTrack("1番線"), null, Layout.CARD, Messages.of("en"), AT, null, null).undrawableText())
        val blank = JourneyImage(withTrack(" "), null, Layout.FULL, Messages.of("en"), AT, null, null)
        assertNull(blank.undrawableText())
        assertTrue(blank.altText().contains("\n08:10 Paris Est · ICE 9553 · 12:02"), blank.altText())
    }

    @Test
    fun `a color of 3 digits is shaded and read as the views do`() {
        assertEquals(LineColors.shade("#ffcc00", -0.5), LineColors.shade("#fc0", -0.5))
        assertEquals("#111111", LineColors.textOn("#fc0"))
    }

    @Test
    fun `a journey without itinerary says so`() {
        val none = PARIS_FRANKFURT.copy(itineraries = emptyList())
        val image = JourneyImage(none, null, Layout.FULL, Messages.of("en"), AT, null, null)
        assertTrue(image.svg().content.contains(">No itinerary found.</text>"))
        assertTrue(image.altText().endsWith("\nNo itinerary found."), image.altText())
    }

    @Test
    fun `the image of a journey comes from plan_journey, with the places of the URL`() =
        runBlocking {
            val motis = transitous()
            val config = MotisMcpConfig(contact = "https://example.org/tests")
            val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(motis.engine)), config, TEST_APP_VIEW, ServerStores())
            val images = SharedImages(server, null, "Errance", "Transitous") { AT }
            val answer = images.answer("journey", "txt", parameters("from" to "48.87,2.35", "to" to "50.1,8.66", "lang" to "fr", "at" to "2026-12-05T07:00:00Z", "count" to "3"))
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            assertTrue(answer.text.lines().size in 2..4, answer.text)
            val plan = motis.requests.first { it.url.encodedPath == "/api/v6/plan" }.url.parameters
            assertEquals("2026-12-05T07:00:00Z", plan["time"])
            assertEquals(HttpStatusCode.BadRequest, images.answer("journey", "txt", parameters("from" to "Paris")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("journey", "txt", parameters("to" to "Lyon")).status)
            assertEquals(HttpStatusCode.BadRequest, images.answer("journey", "txt", parameters("from" to "Paris", "to" to "Lyon", "count" to "11")).status)
        }

    @Test
    fun `the image of a journey keeps the options of the itineraries, the position as origin and a local time`() =
        runBlocking {
            val motis = transitous()
            val config = MotisMcpConfig(contact = "https://example.org/tests")
            val server = createMotisMcpServer(MotisGateway(config.clientConfiguration(motis.engine)), config, TEST_APP_VIEW, ServerStores())
            val images = SharedImages(server, null, "Errance", "Transitous") { AT }
            val answer =
                images.answer(
                    "journey",
                    "txt",
                    parameters("position" to "48.87,2.35", "to" to "50.1,8.66", "time" to "2026-12-24T18:00", "maxTransfers" to "0", "wheelchair" to "true"),
                )
            assertEquals(HttpStatusCode.OK, answer.status, answer.text)
            // a local time fixes the image, as 'at'
            assertEquals(SharedImages.FIXED_CACHE_SECONDS, answer.cacheSeconds)
            val plan = motis.requests.first { it.url.encodedPath == "/api/v6/plan" }.url.parameters
            assertTrue(plan["fromPlace"].orEmpty().startsWith("48.87,2.35"), plan["fromPlace"])
            assertEquals("0", plan["maxTransfers"])
            assertEquals("WHEELCHAIR", plan["pedestrianProfile"])
            // the local time in the time zone of the origin (Paris: +01:00 in December)
            assertEquals("2026-12-24T17:00:00Z", plan["time"])
            // 'at' wins over 'time'; an empty 'time' is now, cached a minute
            assertEquals(
                HttpStatusCode.OK,
                images.answer("journey", "txt", parameters("from" to "48.87,2.35", "to" to "50.1,8.66", "at" to "2026-12-05T07:00:00Z", "time" to "soon")).status,
            )
            assertEquals(SharedImages.NOW_CACHE_SECONDS, images.answer("journey", "txt", parameters("from" to "48.87,2.35", "to" to "50.1,8.66", "time" to "")).cacheSeconds)
            // an invalid option is refused by the tool
            assertEquals(HttpStatusCode.BadRequest, images.answer("journey", "txt", parameters("from" to "48.87,2.35", "to" to "50.1,8.66", "maxTransfers" to "many")).status)
        }

    @Test
    fun `resvg draws the image of a journey`() {
        val resvg = resvg
        assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
        val card = resvg!!.png(JourneyImage(PARIS_FRANKFURT, PATHS, Layout.CARD, Messages.of("fr"), AT, "Errance", "Transitous").svg())
        val image = ImageIO.read(card.inputStream())
        assertEquals(1200, image.width)
        assertEquals(630, image.height)
        File("build/render").mkdirs()
        File("build/render/journey-card.png").writeBytes(card)
        File("build/render/journey-full.png").writeBytes(resvg.png(JourneyImage(PARIS_FRANKFURT, PATHS, Layout.FULL, Messages.of("fr"), AT, "Errance", "Transitous").svg()))
    }
}
