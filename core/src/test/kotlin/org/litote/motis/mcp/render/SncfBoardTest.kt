package org.litote.motis.mcp.render

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.StopCallDto
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.dto.withTrains
import java.io.File
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val AT: Instant = Instant.parse("2026-12-05T13:05:00Z")

private fun train(
    scheduled: String,
    time: String?,
    mode: String,
    line: String,
    agency: String,
    headsign: String,
    stops: List<String>,
    trainNumber: String? = null,
    track: String? = null,
    cancelled: Boolean = false,
) = StopTimeDto(
    time = time ?: scheduled,
    scheduledTime = scheduled,
    realTime = time != null,
    cancelled = cancelled,
    mode = mode,
    line = line,
    headsign = headsign,
    track = track,
    agency = agency,
    tripId = "trip-$scheduled-$line",
    trainNumber = trainNumber,
    stops = stops.map { StopCallDto(it) },
)

/** Departures of Paris Gare de Lyon, as the server gives them (their trains, the board of the station). */
private val GARE_DE_LYON: DeparturesResult =
    DeparturesResult(
        stop = PlaceDto(name = "Paris Gare de Lyon", lat = 48.844, lon = 2.374, tz = "Europe/Paris", country = "FR"),
        arriveBy = false,
        stopTimes =
            listOf(
                // after the RER: the board orders the trains by scheduled time
                train("2026-12-05T13:12:00Z", "2026-12-05T13:12:00Z", "HIGHSPEED_RAIL", "TGV INOUI", "SNCF VOYAGEURS", "Marseille Saint-Charles", listOf("Lyon Part-Dieu", "Avignon TGV", "Marseille Saint-Charles"), "6107", track = "K"),
                train("2026-12-05T13:10:00Z", "2026-12-05T13:10:00Z", "REGIONAL_RAIL", "A", "RER", "ZUMO", listOf("Châtelet-Les Halles", "Auber", "Charles de Gaulle-Étoile", "La Défense", "Marne-la-Vallée Chessy"), "ZUMO83", track = "A"),
                train("2026-12-05T13:16:00Z", "2026-12-05T13:36:00Z", "HIGHSPEED_RAIL", "OUIGO", "OUIGO", "Montpellier Sud de France", listOf("Valence TGV", "Nîmes Pont-du-Gard", "Montpellier Sud de France"), "7805", track = "21"),
                train("2026-12-05T13:20:00Z", null, "REGIONAL_RAIL", "TER", "SNCF VOYAGEURS", "Dijon Ville", listOf("Melun", "Montereau", "Sens", "Laroche-Migennes", "Dijon Ville"), "891001", cancelled = true, track = "19"),
                train("2026-12-05T13:24:00Z", null, "HIGHSPEED_RAIL", "TGV Lyria", "TGV Lyria", "Lausanne", listOf("Dijon Ville", "Frasne", "Vallorbe", "Lausanne"), "9261", track = "M"),
                train("2026-12-05T13:30:00Z", "2026-12-05T13:30:00Z", "LONG_DISTANCE", "IC", "SNCF VOYAGEURS", "Clermont-Ferrand", listOf("Nevers", "Moulins-sur-Allier", "Vichy", "Clermont-Ferrand"), "5953"),
                // not on the board: a bus
                train("2026-12-05T13:13:00Z", null, "BUS", "24", "RATP", "Gare Saint-Lazare", listOf("Gare Saint-Lazare")),
            ),
    ).withTrains()

class SncfBoardTest {
    private val resvg: Resvg? by lazy { Resvg.load() }

    @Test
    fun `a French railway station is drawn like an SNCF board, its trains by scheduled time`() {
        assertEquals("sncf", GARE_DE_LYON.board)
        val image = DeparturesImage(GARE_DE_LYON, Layout.FULL, Messages.of("fr"), AT, "Errance", "Transitous")
        assertEquals(listOf("A", "TGV INOUI", "OUIGO", "TER", "TGV Lyria", "IC"), image.rows.map { it.line })
        val svg = image.svg().content
        assertTrue(svg.contains("""fill="#2b67b0""""), "blue of the departures")
        assertTrue(svg.contains("""rotate(90)""") && svg.contains(">Départs</text>"), "title down the right side")
        // the logos and pictograms embedded, the mission code of the RER, the state of the late and cancelled trains
        assertEquals(5, Regex("""<image """).findAll(svg).count(), svg)
        assertTrue(svg.contains(">ZUMO</text>"), svg)
        // the end of the RER trip, not its mission code given as its headsign
        assertTrue(svg.contains(">Marne-la-Vallée Chessy</text>"), svg)
        // the state on two lines, as in the view
        assertTrue(svg.contains(">retard</text>") && svg.contains(">20\u00a0min</text>"), svg)
        assertTrue(svg.contains(">supprimé</text>"), svg)
        assertTrue(svg.contains("""fill="#b93535""""), "row of the cancelled train")
        assertFalse(svg.contains("Gare Saint-Lazare"), "the bus is not on the board")
        assertNull(image.undrawableText())
        val alt = image.altText()
        assertTrue(alt.contains("A ZUMO · Marne-la-Vallée Chessy"), alt)
        assertTrue(alt.contains("TGV INOUI 6107"), alt)
        // the TGV Lyria without real time, among trains with it: marked theoretical, as in the view
        assertTrue(svg.contains(">${Messages.of("fr").t("departures.theoretical")}</text>"), svg)
    }

    @Test
    fun `the arrivals are green, a station of another country or without trains keeps the generic board`() {
        val arrivals = GARE_DE_LYON.copy(arriveBy = true)
        assertTrue(DeparturesImage(arrivals, Layout.CARD, Messages.of("fr"), AT, null, null).svg().content.contains("""fill="#24842b""""))
        val vienna = GARE_DE_LYON.copy(stop = GARE_DE_LYON.stop.copy(country = "AT", tz = "Europe/Vienna")).withTrains()
        assertNull(vienna.board)
        assertFalse(DeparturesImage(vienna, Layout.CARD, Messages.of("fr"), AT, null, null).svg().content.contains("#2b67b0"))
    }

    @Test
    fun `the rows of a board are those asked, the title down its side never cut by its footer`() {
        val image = DeparturesImage(GARE_DE_LYON, Layout.FULL, Messages.of("fr"), AT, null, null, maxRows = 1)
        assertEquals(listOf("A"), image.rows.map { it.line })
        val svg = image.svg().content
        val height = Regex("""<svg[^>]* height="(\d+)"""").find(svg)!!.groupValues[1].toDouble()
        // header 120, title 64 px from 125, footer 56
        assertTrue(height >= 125 + Fonts.bold.width("Départs", 64.0) + 56, "height $height")
    }

    @Test
    fun `the title down the side of a card fits above its footer`() {
        val svg = DeparturesImage(GARE_DE_LYON, Layout.CARD, Messages.of("en"), AT, null, null).svg().content
        val size = Regex("""rotate\(90\)" font-size="([\d.]+)"""").find(svg)!!.groupValues[1].toDouble()
        // header 104, title from 110.5, footer from 582
        assertTrue(110.5 + Fonts.bold.width("Departures", size) <= 582, "title of $size px")
        // a short title keeps its size: 3.2 units of 26 px
        assertTrue(DeparturesImage(GARE_DE_LYON, Layout.CARD, Messages.of("fr"), AT, null, null).svg().content.contains("""rotate(90)" font-size="83.2""""))
    }

    @Test
    fun `the tracks end before the legs of the letters of the title down the side`() {
        for (layout in listOf(Layout.FULL, Layout.CARD)) {
            val svg = DeparturesImage(GARE_DE_LYON, layout, Messages.of("fr"), AT, null, null).svg().content
            val title = Regex("""translate\(([\d.]+) [\d.]+\) rotate\(90\)" font-size="([\d.]+)"""").find(svg)!!.groupValues
            // the baseline of the title, its letters going below it on its left ("p")
            val legs = title[1].toDouble() - Fonts.bold.descent(title[2].toDouble())
            val tracks =
                Regex("""<rect x="([\d.]+)" y="[\d.]+" width="([\d.]+)"[^>]* stroke="[^"]+" stroke-width="([\d.]+)"""").findAll(svg).toList()
            assertTrue(tracks.isNotEmpty(), "tracks of $layout")
            tracks.forEach { track ->
                val (x, width, stroke) = track.groupValues.drop(1).map(String::toDouble)
                assertTrue(x + width + stroke / 2 <= legs, "track ending at ${x + width + stroke / 2}, title from $legs ($layout)")
            }
        }
    }

    @Test
    fun `resvg draws the pictograms of the SNCF board`() {
        val resvg = resvg
        assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
        val card = resvg!!.png(DeparturesImage(GARE_DE_LYON, Layout.CARD, Messages.of("fr"), AT, "Errance", "Transitous").svg())
        val image = ImageIO.read(card.inputStream())
        assertEquals(1200, image.width)
        assertEquals(630, image.height)
        // the red of the pictogram of the RER A, in the first row
        assertTrue((0 until 80).any { x -> (104 until 200).any { y -> image.getRGB(x, y) and 0xFFFFFF == 0xE3051C } }, "pictogram drawn")
        File("build/render").mkdirs()
        File("build/render/sncf-card.png").writeBytes(card)
        File("build/render/sncf-full.png").writeBytes(resvg.png(DeparturesImage(GARE_DE_LYON, Layout.FULL, Messages.of("fr"), AT, "Errance", "Transitous").svg()))
        File("build/render/sncf-arrivals.png").writeBytes(
            resvg.png(DeparturesImage(GARE_DE_LYON.copy(arriveBy = true), Layout.FULL, Messages.of("en"), AT, "Errance", "Transitous").svg()),
        )
    }
}
