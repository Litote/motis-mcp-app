package org.litote.motis.mcp.render

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.StopCallDto
import org.litote.motis.mcp.dto.StopTimeDto
import java.io.File
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Departures of Lyon Part-Dieu: on time, late, cancelled, without real time, with a long destination. */
val SAMPLE_DEPARTURES: DeparturesResult =
    DeparturesResult(
        stop = PlaceDto(name = "Lyon Part-Dieu", lat = 45.7605, lon = 4.8597, tz = "Europe/Paris", country = "FR"),
        arriveBy = false,
        stopTimes =
            listOf(
                stopTime("2026-12-05T13:10:00Z", "2026-12-05T13:10:00Z", line = "TGV INOUI", headsign = "Paris Gare de Lyon", track = "7", realTime = true),
                stopTime("2026-12-05T13:17:00Z", "2026-12-05T13:12:00Z", line = "TER", headsign = "Grenoble", track = "11", realTime = true, color = "0088CE"),
                stopTime("2026-12-05T13:20:00Z", "2026-12-05T13:20:00Z", line = "C3", headsign = "Vaulx-en-Velin La Soie", cancelled = true, realTime = true),
                stopTime(
                    "2026-12-05T13:25:00Z", null, line = "TER",
                    headsign = "Saint-Étienne Châteaucreux par Givors-Ville, Rive-de-Gier et Saint-Chamond (service partiel)",
                ),
                stopTime("2026-12-05T13:31:00Z", null, line = "T1", headsign = "Debourg", color = "E2001A", textColor = "FFFFFF"),
                stopTime("2026-12-05T13:40:00Z", null, line = "TER", headsign = "Mâcon-Ville"),
            ),
    )

fun stopTime(
    time: String,
    scheduled: String?,
    line: String,
    headsign: String,
    track: String? = null,
    realTime: Boolean = false,
    cancelled: Boolean = false,
    color: String? = null,
    textColor: String? = null,
) = StopTimeDto(
    time = time,
    scheduledTime = scheduled,
    realTime = realTime,
    cancelled = cancelled,
    mode = "REGIONAL_RAIL",
    line = line,
    headsign = headsign,
    routeColor = color,
    routeTextColor = textColor,
    track = track,
    agency = "SNCF",
    tripId = "trip-$time",
    stops = listOf(StopCallDto("Lyon Part-Dieu"), StopCallDto(headsign)),
)

private val AT: Instant = Instant.parse("2026-12-05T13:05:00Z")

class RenderTest {
    private val resvg: Resvg? by lazy { Resvg.load() }

    @Test
    fun `the widths of the texts are read from the font`() {
        val font = Fonts.regular
        assertTrue(font.width("Lyon", 20.0) > 0)
        assertEquals(font.width("ab", 20.0), font.width("a", 20.0) + font.width("b", 20.0), 1e-9)
        assertEquals(2 * font.width("Lyon", 10.0), font.width("Lyon", 20.0), 1e-9)
        assertTrue(Fonts.bold.width("Lyon", 20.0) > font.width("Lyon", 20.0))
        assertTrue(font.covers("Zürich Łódź Αθήνα Москва"))
        assertFalse(font.covers("東京"))
    }

    @Test
    fun `a long text is cut with an ellipsis to fit its width`() {
        val font = Fonts.regular
        assertEquals("Lyon", fit("Lyon", font, 20.0, 1000.0))
        val cut = fit("Saint-Étienne Châteaucreux par Givors-Ville", font, 20.0, 150.0)
        assertTrue(cut.endsWith("…") && cut.length < 40, cut)
        assertTrue(font.width(cut, 20.0) <= 150.0)
    }

    @Test
    fun `the text color of a line is used on its own color only`() {
        val lines =
            SAMPLE_DEPARTURES.copy(
                stopTimes =
                    listOf(
                        stopTime("2026-12-05T13:10:00Z", null, line = "A", headsign = "Ici", color = "FFD700", textColor = "000000"),
                        stopTime("2026-12-05T13:11:00Z", null, line = "B", headsign = "Là", textColor = "000000"),
                    ),
            )
        val svg = DeparturesImage(lines, Layout.FULL, Messages.of("en"), AT, null, null).svg().content
        // A: black on its gold; B: no color of its own, white on the gray badge
        assertTrue(Regex("""fill="#000000" font-weight="700" text-anchor="middle" xml:space="preserve">A<""").containsMatchIn(svg), svg)
        assertTrue(Regex("""fill="#ffffff" font-weight="700" text-anchor="middle" xml:space="preserve">B<""").containsMatchIn(svg), svg)
    }

    @Test
    fun `the generic board of the dark theme has the colors of the dark views, a dark line outlined`() {
        val lines =
            SAMPLE_DEPARTURES.copy(
                stopTimes =
                    listOf(
                        stopTime("2026-12-05T13:10:00Z", null, line = "N", headsign = "Nuit", color = "000000", textColor = "FFFFFF"),
                        stopTime("2026-12-05T13:11:00Z", null, line = "G", headsign = "Or", color = "FFD700"),
                    ),
            )
        val dark = DeparturesImage(lines, Layout.FULL, Messages.of("en"), AT, null, null, theme = Theme.DARK).svg().content
        assertTrue("""fill="#1e1f22"/>""" in dark, dark)
        assertTrue("""fill="#e8e9ec" font-weight="700"""" in dark, dark)
        // the black line outlined, not the gold one
        assertTrue("""fill="#000000" stroke="#45474d" stroke-width="2"/>""" in dark, dark)
        assertTrue("""fill="#ffd700"/>""" in dark.lowercase(), dark)
        val light = DeparturesImage(lines, Layout.FULL, Messages.of("en"), AT, null, null).svg().content
        assertFalse("#1e1f22" in light)
        assertFalse("stroke=\"#45474d\"" in light)
    }

    @Test
    fun `the source of the data is written in the footer in the language of the image`() {
        assertEquals("données Transitous", Messages.of("fr").t("dataSource", "source" to "Transitous"))
        assertEquals("Daten Transitous", Messages.of("de").t("dataSource", "source" to "Transitous"))
        // a language the font cannot write: English
        assertEquals("data motis.example.org", Messages.of("ja").t("dataSource", "source" to "motis.example.org"))
    }

    @Test
    fun `the theme of a URL is light by default, dark when asked, else invalid`() {
        assertEquals(Theme.LIGHT, Theme.of(null))
        assertEquals(Theme.LIGHT, Theme.of(""))
        assertEquals(Theme.DARK, Theme.of("dark"))
        assertNull(Theme.of("blue"))
    }

    @Test
    fun `the times on another day than the board are marked, the delays rounded to the minute as in the view`() {
        val night =
            SAMPLE_DEPARTURES.copy(
                stopTimes =
                    listOf(
                        // 50 s late: +1 min in the view
                        stopTime("2026-12-05T22:10:50Z", "2026-12-05T22:10:00Z", line = "A", headsign = "Ici", realTime = true),
                        // 00:30 the next day in Paris
                        stopTime("2026-12-05T23:30:00Z", null, line = "B", headsign = "Là"),
                        // the day before
                        stopTime("2026-12-04T13:00:00Z", null, line = "C", headsign = "Hier"),
                    ),
            )
        val image = DeparturesImage(night, Layout.FULL, Messages.of("fr"), AT, null, null)
        val lines = image.altText().lines()
        assertEquals("23:10 · A · Ici · retard 1\u00a0min", lines[1])
        assertEquals("00:30 · J+1 · B · Là", lines[2])
        assertEquals("14:00 · J-1 · C · Hier", lines[3])
        assertTrue(">J+1<" in image.svg().content)
        assertNull(image.undrawableText())
    }

    @Test
    fun `the control characters of a bad feed do not refuse the image`() {
        val bad = SAMPLE_DEPARTURES.copy(stopTimes = listOf(stopTime("2026-12-05T13:10:00Z", null, line = "1", headsign = "Gare\u0002 Centrale")))
        assertNull(DeparturesImage(bad, Layout.CARD, Messages.of("en"), AT, null, null).undrawableText())
    }

    @Test
    fun `the station chosen in the view is written under the name of the stop`() {
        val image = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, null, null, via = "Lyon Part-Dieu")
        // last: a long one cut, rather than the time of the data
        assertTrue(image.heading.startsWith("Départs · ") && image.heading.endsWith(" · vers Lyon Part-Dieu"), image.heading)
        assertTrue(image.altText().lines()[0].endsWith(" · vers Lyon Part-Dieu"), image.altText())
        assertTrue("vers Lyon Part-Dieu" in image.svg().content)
        val arrivals = DeparturesImage(SAMPLE_DEPARTURES.copy(arriveBy = true), Layout.CARD, Messages.of("en"), AT, null, null, via = "Lyon Part-Dieu")
        assertTrue(arrivals.heading.endsWith(" · from Lyon Part-Dieu"), arrivals.heading)

        // the fonts cannot draw it: left out, the board drawn all the same
        val arabic = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, null, null, via = "ليون")
        assertFalse("ليون" in arabic.heading, arabic.heading)
        assertNull(arabic.undrawableText())

        // too long for the card: cut at its width
        val long = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, null, null, via = "Aéroport Charles de Gaulle 2 TGV ".repeat(4))
        assertFalse(long.heading in long.svg().content)
    }

    @Test
    fun `an empty board says no departure, or no arrival`() {
        val empty = SAMPLE_DEPARTURES.copy(stopTimes = emptyList())
        assertTrue(DeparturesImage(empty, Layout.CARD, Messages.of("en"), AT, null, null).altText().endsWith("\nNo departure in this period."))
        val arrivals = DeparturesImage(empty.copy(arriveBy = true), Layout.CARD, Messages.of("fr"), AT, null, null)
        assertTrue(arrivals.altText().endsWith("\nAucune arrivée sur cette période."), arrivals.altText())
        assertTrue("Aucune arrivée sur cette période." in arrivals.svg().content)
    }

    @Test
    fun `a text the fonts cannot draw is found before the rendering`() {
        assertNull(DeparturesImage(SAMPLE_DEPARTURES, Layout.FULL, Messages.of("ru"), AT, "Errance", "Transitous").undrawableText())
        val tokyo = SAMPLE_DEPARTURES.copy(stop = SAMPLE_DEPARTURES.stop.copy(name = "東京"))
        assertEquals("東京", DeparturesImage(tokyo, Layout.CARD, Messages.of("en"), AT, null, null).undrawableText())
        val cairo = SAMPLE_DEPARTURES.copy(stopTimes = listOf(stopTime("2026-12-05T13:10:00Z", null, line = "1", headsign = "القاهرة")))
        assertEquals("القاهرة", DeparturesImage(cairo, Layout.CARD, Messages.of("en"), AT, null, null).undrawableText())
    }

    @Test
    fun `the texts of the SVG are escaped, the coordinates short`() {
        assertEquals("a &amp; b &lt;c&gt;", SvgBuilder.escape("a & b <c>\u0001"))
        assertEquals("12", SvgBuilder.n(12.0))
        assertEquals("12.5", SvgBuilder.n(12.5))
        assertEquals("0.33", SvgBuilder.n(1.0 / 3))
        val svg = Svg.build(10, 10, "#fff") { text(1.0, 2.0, "\"R&D\"", TextStyle(5.0, "#000")) }
        assertTrue("\"R&amp;D\"" in svg.content, svg.content)
        assertEquals(svg.content, svg.toString())
    }

    @Test
    fun `the PNG encoder writes the pixels, opaque or not`() {
        // premultiplied: half transparent red is 128, 0, 0, 128
        val pixels = byteArrayOf(-1, 0, 0, -1, 0, -1, 0, -1, 0, 0, -1, -1, -128, 0, 0, -128)
        val image = ImageIO.read(Png.encode(2, 2, pixels).inputStream())
        assertEquals(2, image.width)
        assertEquals(0xFFFF0000.toInt(), image.getRGB(0, 0))
        assertEquals(0xFF00FF00.toInt(), image.getRGB(1, 0))
        assertEquals(0xFF0000FF.toInt(), image.getRGB(0, 1))
        assertEquals(0x80FF0000.toInt(), image.getRGB(1, 1))

        val opaque = ImageIO.read(Png.encode(1, 1, byteArrayOf(10, 20, 30, -1)).inputStream())
        assertFalse(opaque.colorModel.hasAlpha())
        assertEquals(0xFF0A141E.toInt(), opaque.getRGB(0, 0))
    }

    @Test
    fun `the card of a departures board shows its first departures, in the language asked`() {
        val image = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, "Errance", "Transitous")
        val svg = image.svg()
        assertEquals(1200 to 630, svg.width to svg.height)
        val content = svg.content
        assertTrue("Lyon Part-Dieu" in content)
        assertTrue("Départs · sam. 5 déc. · 14:05" in content, "day and time of the data, in the time zone of the stop")
        assertTrue("retard 5\u00a0min" in content)
        assertTrue("supprimé" in content)
        assertTrue("à l'heure" in content)
        assertTrue("#0088CE" in content, "color of the line")
        assertTrue("Saint-Étienne Châteaucreux…" in content || "Saint-Étienne Châteaucreux par…" in content || "…" in content)
        assertTrue("Debourg" in content)
        assertFalse("Mâcon-Ville" in content, "only 5 departures on a card")
        assertTrue("Errance" in content && "Transitous" in content)
    }

    @Test
    fun `the full image shows every departure, its height following them`() {
        val svg = DeparturesImage(SAMPLE_DEPARTURES, Layout.FULL, Messages.of("en"), AT, null, null).svg()
        assertEquals(1280, svg.width)
        assertTrue("Debourg" in svg.content && "Mâcon-Ville" in svg.content)
        val fewer = DeparturesImage(SAMPLE_DEPARTURES.copy(stopTimes = SAMPLE_DEPARTURES.stopTimes.take(2)), Layout.FULL, Messages.of("en"), AT, null, null).svg()
        assertTrue(fewer.height < svg.height)
    }

    @Test
    fun `an empty board says so`() {
        val image = DeparturesImage(SAMPLE_DEPARTURES.copy(stopTimes = emptyList()), Layout.CARD, Messages.of("en"), AT, null, null)
        assertTrue("No departure in this period." in image.svg().content)
        assertEquals("Departures · Lyon Part-Dieu · Sat, Dec 5 · 14:05\nNo departure in this period.", image.altText())
    }

    @Test
    fun `the text alternative lists the departures of the image`() {
        val alt = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, null, null).altText()
        val lines = alt.lines()
        assertEquals("Départs · Lyon Part-Dieu · sam. 5 déc. · 14:05", lines[0])
        assertEquals("14:10 · TGV INOUI · Paris Gare de Lyon · voie 7 · à l'heure", lines[1])
        assertEquals("14:12 · TER · Grenoble · voie 11 · retard 5\u00a0min", lines[2])
        assertEquals("14:20 · C3 · Vaulx-en-Velin La Soie · supprimé", lines[3])
        assertEquals(6, lines.size)
    }

    @Test
    fun `an arrivals board shows the origins`() {
        val arrivals = SAMPLE_DEPARTURES.copy(arriveBy = true)
        val alt = DeparturesImage(arrivals, Layout.CARD, Messages.of("en"), AT, null, null).altText()
        assertTrue(alt.startsWith("Arrivals · Lyon Part-Dieu"))
        assertTrue(alt.lines()[1].contains("Lyon Part-Dieu"), "first stop of the trip")
    }

    @Test
    fun `the language of an image is one the font can write, else English`() {
        assertEquals("fr", Messages.of("fr-CH,fr;q=0.9,en;q=0.8").language)
        assertEquals("pt-PT", Messages.of("pt-PT").language)
        assertEquals("de", Messages.of("ja,de;q=0.5").language)
        assertEquals("en", Messages.of("ja").language)
        assertEquals("en", Messages.of(null).language)
    }

    @Test
    fun `resvg rasterizes the images`() {
        val resvg = resvg
        assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
        val svg = DeparturesImage(SAMPLE_DEPARTURES, Layout.CARD, Messages.of("fr"), AT, "Errance", "Transitous").svg()
        val png = resvg!!.png(svg)
        assertTrue(png.size < 1_000_000, "a link preview under 1 MB: ${png.size}")
        val image = ImageIO.read(png.inputStream())
        assertEquals(1200, image.width)
        assertEquals(630, image.height)
        assertEquals(0xFFFFFFFF.toInt(), image.getRGB(5, 5), "background")
        // text drawn: dark pixels in the title
        assertTrue((48 until 400).any { x -> (60 until 100).any { y -> image.getRGB(x, y) and 0xFF < 0x80 } }, "title drawn")
        // the images of the tests, to look at: core/build/render/
        File("build/render").mkdirs()
        File("build/render/departures-card.png").writeBytes(png)
        File("build/render/departures-full.png").writeBytes(
            resvg.png(DeparturesImage(SAMPLE_DEPARTURES, Layout.FULL, Messages.of("en"), AT, "Errance", "Transitous").svg()),
        )
    }

    @Test
    fun `an SVG resvg cannot parse is a render error`() {
        val resvg = resvg
        assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
        assertFailsWith<RenderException> { resvg!!.render(Svg(10, 10, "<svg")) }
    }
}
