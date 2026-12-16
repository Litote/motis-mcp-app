package org.litote.motis.mcp.render

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.StopCallDto
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.dto.TrainDto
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

private fun departure(
    scheduled: String,
    delay: Long?,
    mode: String,
    line: String,
    agency: String,
    stops: List<String>,
    trainNumber: String? = null,
    track: String? = null,
    cancelled: Boolean = false,
    routeColor: String? = null,
): StopTimeDto {
    val at = Instant.parse("2026-12-05T${scheduled}:00Z")
    return StopTimeDto(
        time = at.plusSeconds((delay ?: 0) * 60).toString(),
        scheduledTime = at.toString(),
        realTime = delay != null,
        cancelled = cancelled,
        mode = mode,
        line = line,
        headsign = stops.last(),
        track = track,
        agency = agency,
        tripId = "trip-$scheduled-$line",
        trainNumber = trainNumber,
        routeColor = routeColor,
        stops = stops.mapIndexed { i, name -> StopCallDto(name, at.plusSeconds(1200L * (i + 1)).toString()) },
    )
}

private fun station(name: String, country: String, tz: String, vararg departures: StopTimeDto) =
    DeparturesResult(stop = PlaceDto(name = name, lat = 0.0, lon = 0.0, tz = tz, country = country), arriveBy = false, stopTimes = departures.toList()).withTrains()

/** A bus at the station: not on the board of the country. */
private val BUS: StopTimeDto = departure("13:07", null, "BUS", "N10", "Nachtbus", listOf("Busbahnhof Nord"))

private val KOELN: DeparturesResult =
    station(
        "Köln Hbf", "DE", "Europe/Berlin",
        departure("13:20", 0, "HIGHSPEED_RAIL", "ICE", "DB Fernverkehr", listOf("Frankfurt(Main) Flughafen", "Mannheim Hbf", "Basel SBB"), "0546", track = "4"),
        departure("13:10", 7, "REGIONAL_RAIL", "RE1", "DB Regio NRW", listOf("Düsseldorf Hbf", "Duisburg Hbf", "Dortmund Hbf"), "10123", track = "7 D-G"),
        departure("13:14", 0, "SUBURBAN", "S6", "DB Regio NRW", listOf("Köln-Mülheim", "Leverkusen Mitte", "Essen Hbf"), track = "11", routeColor = "c3007a"),
        departure("13:28", null, "REGIONAL_RAIL", "RB25", "DB Regio NRW", listOf("Overath", "Engelskirchen", "Gummersbach"), "11563", track = "2", cancelled = true),
        BUS,
    )

private val ZUERICH: DeparturesResult =
    station(
        "Zürich HB", "CH", "Europe/Zurich",
        departure("13:09", 0, "LONG_DISTANCE", "IC1", "SBB", listOf("Zürich Flughafen", "Winterthur", "St. Gallen"), "721", track = "31"),
        departure("13:12", 4, "SUBURBAN", "S8", "SBB", listOf("Thalwil", "Wädenswil", "Pfäffikon SZ"), track = "21"),
        departure("13:16", null, "REGIONAL_FAST_RAIL", "IR36", "SBB", listOf("Baden", "Brugg AG", "Basel SBB"), "1972", track = "16", cancelled = true),
        departure("13:30", 0, "HIGHSPEED_RAIL", "EC", "SBB", listOf("Zug", "Arth-Goldau", "Lugano", "Milano Centrale"), "15", track = "9"),
        BUS,
    )

private val BRUXELLES: DeparturesResult =
    station(
        "Bruxelles-Midi / Brussel-Zuid", "BE", "Europe/Brussels",
        departure("13:08", 5, "LONG_DISTANCE", "IC", "SNCB/NMBS", listOf("Bruxelles-Central", "Bruxelles-Nord", "Mechelen", "Antwerpen-Centraal"), "1935", track = "17"),
        departure("13:13", 0, "SUBURBAN", "S1", "SNCB/NMBS", listOf("Bruxelles-Central", "Mechelen"), track = "11", routeColor = "e2001a"),
        departure("13:25", 0, "HIGHSPEED_RAIL", "EUROSTAR", "Eurostar", listOf("Lille Europe", "London St Pancras International"), "9114", track = "5"),
        departure("13:40", null, "REGIONAL_RAIL", "L", "SNCB/NMBS", listOf("Halle", "Braine-le-Comte"), "4565", cancelled = true),
    )

private val AMSTERDAM: DeparturesResult =
    station(
        "Amsterdam Centraal", "NL", "Europe/Amsterdam",
        departure("13:11", 3, "LONG_DISTANCE", "Intercity", "NS", listOf("Amsterdam Sloterdijk", "Haarlem", "Leiden Centraal", "Den Haag Centraal"), "2147", track = "5b"),
        departure("13:15", 0, "REGIONAL_RAIL", "Sprinter", "NS", listOf("Amsterdam Muiderpoort", "Weesp", "Hilversum"), "5745", track = "11a"),
        departure("13:34", null, "HIGHSPEED_RAIL", "ICE", "DB Fernverkehr", listOf("Utrecht Centraal", "Arnhem Centraal", "Frankfurt(Main) Hbf"), "123", track = "14", cancelled = true),
    )

private val ROMA: DeparturesResult =
    station(
        "Roma Termini", "IT", "Europe/Rome",
        departure("13:15", 0, "HIGHSPEED_RAIL", "FR", "Trenitalia", listOf("Firenze S. M. Novella", "Bologna Centrale", "Milano Centrale"), "9531", track = "9"),
        departure("13:20", 12, "HIGHSPEED_RAIL", "AV", "Italo", listOf("Napoli Centrale"), "8915", track = "12"),
        departure("13:22", 0, "REGIONAL_RAIL", "RV", "Trenitalia", listOf("Civitavecchia", "Grosseto", "Pisa Centrale"), "2311", track = "21"),
        departure("13:31", null, "REGIONAL_RAIL", "FL1", "Trenitalia", listOf("Roma Tiburtina", "Fiumicino Aeroporto"), cancelled = true),
    )

private val MADRID: DeparturesResult =
    station(
        "Madrid Puerta de Atocha - Almudena Grandes", "ES", "Europe/Madrid",
        departure("13:10", 0, "HIGHSPEED_RAIL", "AVE", "Renfe Viajeros", listOf("Zaragoza Delicias", "Barcelona Sants"), "03063", track = "4"),
        departure("13:15", 9, "HIGHSPEED_RAIL", "OUIGO", "OUIGO España", listOf("Valencia Joaquín Sorolla"), "06231", track = "6"),
        departure("13:20", null, "HIGHSPEED_RAIL", "iryo", "iryo", listOf("Córdoba", "Sevilla Santa Justa"), "06111", track = "2", cancelled = true),
        departure("13:22", 0, "SUBURBAN", "C-5", "Renfe Cercanías", listOf("Fuenlabrada", "Humanes"), track = "14", routeColor = "f2b800"),
    )

private val LONDON: DeparturesResult =
    station(
        "London Kings Cross", "GB", "Europe/London",
        departure("13:08", 0, "LONG_DISTANCE", "LNER", "London North Eastern Railway", listOf("Peterborough", "York", "Newcastle", "Edinburgh"), "1S17", track = "4"),
        departure("13:12", 6, "REGIONAL_RAIL", "GN", "Great Northern", listOf("Finsbury Park", "Stevenage", "Cambridge"), track = "10"),
        departure("13:20", null, "REGIONAL_RAIL", "GN", "Great Northern", listOf("Hitchin", "Letchworth Garden City"), track = "9", cancelled = true),
    )

/** A station of each country, and the name of its board. */
private val STATIONS: List<Pair<DeparturesResult, String>> = listOf(KOELN to "db", ZUERICH to "sbb", BRUXELLES to "sncb", AMSTERDAM to "ns", ROMA to "rfi", MADRID to "adif", LONDON to "nationalRail")

private fun svg(result: DeparturesResult, layout: Layout = Layout.FULL, language: String = "en") =
    DeparturesImage(result, layout, Messages.of(language), AT, "Errance", "Transitous").svg().content

/** The color of the paper of a board: the fill of its first rect, its background. */
private fun paper(svg: String): String? = Regex("""<rect [^>]*fill="([^"]+)"""").find(svg)?.groupValues?.get(1)

class CountryBoardsTest {
    private val resvg: Resvg? by lazy { Resvg.load() }

    @Test
    fun `the railway station of each country gets its board, its trains by scheduled time`() {
        STATIONS.forEach { (station, board) ->
            assertEquals(board, station.board)
            val image = DeparturesImage(station, Layout.FULL, Messages.of("en"), AT, "Errance", "Transitous")
            assertTrue(image.rows.none { it.mode == "BUS" }, board)
            val times = image.rows.map { it.scheduledTime!! }
            assertEquals(times.sorted(), times, board)
            assertNull(image.undrawableText(), board)
            assertFalse(image.svg().content.contains("Busbahnhof"), board)
            val alt = image.altText()
            assertTrue(alt.contains("cancelled"), alt)
        }
    }

    @Test
    fun `the German board is yellow, its long-distance trains red, the destinations with their stops and times`() {
        val svg = svg(KOELN)
        assertTrue(svg.contains("""fill="#ffdc00""""), svg)
        assertTrue(svg.contains(""">ICE 546</text>"""), "category and number, without the leading zero")
        assertTrue(svg.contains(""">RE 1</text>""") && svg.contains(">10123</text>"), "a regional line and its train below")
        assertTrue(svg.contains("""fill="#c50014" font-weight="700" xml:space="preserve">14:20</text>"""), "a long-distance train in red")
        assertTrue(svg.contains(">Frankfurt(Main) Flughafen 14:40 – Mannheim Hbf 15:00</text>"), svg)
        assertTrue(svg.contains(">+7 min</text>"), svg)
        // the S-Bahn in the color of its line
        assertTrue(svg.contains("""fill="#c3007a""""), svg)
        assertEquals("#ffdc00", paper(svg), "yellow for the departures")
        assertEquals("#ffffff", paper(svg(KOELN.copy(arriveBy = true))), "white for the arrivals")
    }

    @Test
    fun `the Swiss board has its trilingual title, its pictograms and its yellow remarks`() {
        val svg = svg(ZUERICH)
        assertTrue(svg.contains(">Départ Abfahrt Partenza</text>"), svg)
        // IC red, S white
        assertTrue(svg.contains("""fill="#eb0000"""") && svg.contains(""">IC1</text>"""), svg)
        assertTrue(svg.contains(""">S8</text>"""), svg)
        assertTrue(svg.contains(">+4'</text>"), svg)
        // the two next stops then the destination
        assertTrue(svg.contains(">Zürich Flughafen Winterthur</text>") && svg.contains(">St. Gallen</text>"), svg)
        assertTrue(svg(ZUERICH.copy(arriveBy = true)).contains(">Arrivée Ankunft Arrivo</text>"))
    }

    @Test
    fun `the Belgian, Dutch and British boards`() {
        val sncb = svg(BRUXELLES, language = "fr")
        assertTrue(sncb.contains(">IC</text>") && sncb.contains(">1935</text>") && sncb.contains(">+5'</text>"), sncb)
        assertTrue(sncb.contains(">supprimé</text>") && sncb.contains("""fill="#e2001a""""), sncb)
        val ns = svg(AMSTERDAM, language = "nl")
        assertTrue(ns.contains("""fill="#ffc917"""") && ns.contains(">5b</text>") && ns.contains(">+3</text>"), ns)
        assertTrue(ns.contains(">Intercity</text>") && ns.contains(">NS</text>"), ns)
        val nr = svg(LONDON)
        assertEquals("#ffffff", paper(nr), "navy on white")
        assertTrue(nr.contains("""fill="#0a7a35" font-weight="700" text-anchor="end" xml:space="preserve">On time</text>"""), "on time in green")
        assertTrue(nr.contains("""fill="#c8102e" font-weight="700" text-anchor="end" xml:space="preserve">Cancelled</text>"""), "cancelled in red")
        assertTrue(nr.contains(">On time</text>") && nr.contains(">13:18</text>") && nr.contains(">Cancelled</text>"), nr)
        assertTrue(nr.contains(">Peterborough, York, Newcastle</text>") && nr.contains(">London North Eastern Railway</text>"), nr)
    }

    @Test
    fun `the Italian and Spanish boards name the brands of the trains`() {
        val rfi = svg(ROMA, language = "it")
        assertTrue(rfi.contains(">Impresa</text>") && rfi.contains(">Binario</text>"), rfi)
        assertTrue(rfi.contains(">Frecciarossa</text>") && rfi.contains(">AV</text>") && rfi.contains(">9531</text>"), rfi)
        assertTrue(rfi.contains(">Italo</text>") && rfi.contains(">12</text>"), rfi)
        assertTrue(rfi.contains(">MILANO CENTRALE</text>"), rfi)
        val adif = svg(MADRID, language = "es")
        assertTrue(adif.contains(">Salidas</text>") && adif.contains(">DEPARTURES</text>") && adif.contains(">Observaciones</text>"), adif)
        assertTrue(adif.contains(">renfe</text>") && adif.contains(">AVE</text>") && adif.contains(">03063</text>"), adif)
        // OUIGO: the operator only
        assertTrue(adif.contains(">ouigo</text>") && !adif.contains(">OUIGO</text>"), adif)
        assertTrue(adif.contains(">BARCELONA SANTS</text>") && adif.contains(">C-5</text>"), adif)
    }

    @Test
    fun `a board without trains, a time without real time on a board with real time`() {
        val empty = KOELN.copy(stopTimes = listOf(BUS))
        assertFalse(svg(empty).contains("#ffdc00"), "the bus on the generic board")
        // the cancelled train has no real time, but is not marked theoretical
        val theoretical = ZUERICH.copy(stopTimes = ZUERICH.stopTimes.map { if (it.line == "EC") it.copy(realTime = false) else it })
        assertTrue(svg(theoretical).contains(">scheduled</text>"))
        assertFalse(svg(ZUERICH).contains(">scheduled</text>"))
    }

    @Test
    fun `a stop of a blank name, the train number in the text alternative, a board not drawn`() {
        // only a blank stop between the station and the destination: no line of stops under the destination
        val blank = LONDON.copy(stopTimes = listOf(departure("13:12", 6, "REGIONAL_RAIL", "GN", "Great Northern", listOf(" ", "Cambridge"), track = "10")))
        assertTrue(svg(blank).contains(">Cambridge</text>"))
        val dutch = AMSTERDAM.copy(stopTimes = listOf(departure("13:15", 0, "REGIONAL_RAIL", "Sprinter", "", listOf(" ", "Hilversum"), "5745", track = "11a")))
        assertFalse(svg(dutch).contains("></text>"), "no empty line of stops nor operator")
        // a time of a stop that is not an ISO instant: left out, the board drawn
        val koeln = KOELN.stopTimes.first()
        val badTime = KOELN.copy(stopTimes = listOf(koeln.copy(stops = koeln.stops!!.mapIndexed { i, stop -> if (i == 0) stop.copy(time = "soon") else stop })))
        assertTrue(svg(badTime).contains(">Frankfurt(Main) Flughafen – Mannheim Hbf 15:00</text>"))
        // the number of the train without its leading zeros, as on the image
        val alt = DeparturesImage(KOELN, Layout.FULL, Messages.of("en"), AT, null, null).altText()
        assertTrue(alt.contains("ICE 546") && !alt.contains("0546"), alt)
        // a board the image cannot draw: the generic board, with all the departures
        val unknown = svg(KOELN.copy(board = "oebb"))
        assertFalse(unknown.contains("#ffdc00"), unknown)
        assertTrue(unknown.contains(">Nachtbus</text>") || unknown.contains(">N10</text>"), unknown)
    }

    @Test
    fun `a last stop of a blank name, the theoretical times among the trains, a category with an umlaut, a time not ISO`() {
        // the destination from the headsign when the last stop has no name
        val ice = departure("13:20", 0, "HIGHSPEED_RAIL", "ICE", "DB Fernverkehr", listOf(" ", " "), "0546", track = "4").copy(headsign = "Basel SBB")
        val headsign = svg(KOELN.copy(stopTimes = listOf(ice)))
        assertTrue(headsign.contains(">Basel SBB</text>"), headsign)
        // without the time of the stop without a name (15:00), which may not be the one of the headsign
        assertFalse(headsign.contains(">15:00</text>"), headsign)
        // an arrival whose stops have no name: no origin, not its headsign (the station itself)
        val nowhere = DeparturesImage(KOELN.copy(arriveBy = true, stopTimes = listOf(ice.copy(headsign = "Köln Hbf"))), Layout.FULL, Messages.of("en"), AT, null, null)
        assertFalse(nowhere.altText().lines()[1].contains("Köln Hbf"), nowhere.altText())
        // a Spanish train without an operator: its product alone, centered in the row as the time
        val ave = departure("13:10", 0, "HIGHSPEED_RAIL", "AVE", "", listOf("Zaragoza Delicias", "Barcelona Sants"), "03063", track = "4")
        val spanish = svg(MADRID.copy(stopTimes = listOf(ave)).withTrains())
        val baseline = { text: String -> Regex("""<text [^>]*y="([\d.]+)"[^>]*>$text</text>""").find(spanish)?.groupValues?.get(1) }
        assertTrue(baseline("AVE") != null && !spanish.contains("\"></text>"), spanish)
        // trains without real time, a bus with it: the image shows no real time, no train marked theoretical
        val scheduled = Messages.of("en").t("departures.theoretical")
        val noRealTime = LONDON.copy(stopTimes = LONDON.stopTimes.map { it.copy(realTime = false, cancelled = false) } + BUS.copy(realTime = true))
        assertFalse(svg(noRealTime).contains(">$scheduled</text>", ignoreCase = true))
        // a category of letters other than ASCII: the category, the number below it, as in the view
        val oebb = departure("13:20", 0, "LONG_DISTANCE", "ÖBB", "ÖBB", listOf("Wien Hbf"), "0123", track = "4").copy(train = TrainDto(brand = "ÖBB", number = "0123"))
        val umlaut = svg(KOELN.copy(stopTimes = listOf(oebb)))
        assertTrue(umlaut.contains(">ÖBB</text>") && umlaut.contains(">123</text>") && !umlaut.contains(">ÖBB 123</text>"), umlaut)
        // a scheduled time that is not an ISO instant: "--:--", the image drawn
        val badTime = KOELN.copy(stopTimes = listOf(ice.copy(scheduledTime = "2026-12-05 13:20", stops = KOELN.stopTimes.first().stops)))
        assertTrue(svg(badTime).contains(">--:--</text>"))
    }

    @Test
    fun `the origin of an arrival, a stop the fonts cannot draw, the theoretical times of a card, the operator of a EuroCity`() {
        // an arrival whose first stop has a blank name: from its first stop with a name, not from its headsign (the station)
        val arrival = departure("13:20", 0, "HIGHSPEED_RAIL", "ICE", "DB Fernverkehr", listOf(" ", "Mannheim Hbf", "Bonn Hbf", "Köln Hbf"), "546", track = "4")
        val arrivals = KOELN.copy(arriveBy = true, stopTimes = listOf(arrival))
        val image = DeparturesImage(arrivals, Layout.FULL, Messages.of("en"), AT, null, null)
        assertTrue(image.svg().content.contains(">Mannheim Hbf</text>"), image.svg().content)
        val row = image.altText().lines()[1]
        assertTrue(row.contains("Mannheim Hbf") && !row.contains("Köln Hbf"), row)
        // a stop the fonts cannot draw left out of the stops: the image is drawn
        val tokyo = departure("13:20", 0, "HIGHSPEED_RAIL", "ICE", "DB Fernverkehr", listOf("Frankfurt(Main) Flughafen", "東京", "Basel SBB"), "546", track = "4")
        val far = DeparturesImage(KOELN.copy(stopTimes = listOf(tokyo)), Layout.FULL, Messages.of("en"), AT, null, null)
        assertNull(far.undrawableText())
        assertTrue(far.svg().content.contains(">Frankfurt(Main) Flughafen 14:40</text>"), far.svg().content)
        // a card of five trains without real time, the seventh with it: not drawn, no row marked theoretical
        val trains = (0..6).map { i -> departure("13:${10 + i}", if (i == 6) 0 else null, "REGIONAL_RAIL", "RE$i", "DB Regio NRW", listOf("Düsseldorf Hbf", "Dortmund Hbf"), "1012$i") }
        val card = DeparturesImage(KOELN.copy(stopTimes = trains), Layout.CARD, Messages.of("en"), AT, null, null)
        assertEquals(5, card.rows.size)
        assertFalse(card.svg().content.contains(">${Messages.of("en").t("departures.theoretical")}</text>"), card.svg().content)
        // the EuroCity of the SBB, not of Trenitalia
        val ec = departure("13:20", 0, "LONG_DISTANCE", "EC 37", "SBB", listOf("Como San Giovanni", "Zürich HB"), "37", track = "14")
        val milano = svg(ROMA.copy(stopTimes = listOf(ec)).withTrains())
        assertTrue(milano.contains(">SBB</text>") && !milano.contains(">Trenitalia</text>"), milano)
    }

    @Test
    fun `an operator the fonts cannot draw left out, the EuroCity without an operator`() {
        // the boards drawing the operator: the image drawn without it
        val far = "東京鉄道"
        listOf(
            LONDON to departure("13:12", 0, "REGIONAL_RAIL", "GN", far, listOf("Finsbury Park", "Cambridge"), track = "10"),
            AMSTERDAM to departure("13:15", 0, "REGIONAL_RAIL", "Sprinter", far, listOf("Weesp", "Hilversum"), "5745", track = "11a"),
            MADRID to departure("13:10", 0, "HIGHSPEED_RAIL", "AVE", far, listOf("Zaragoza Delicias", "Barcelona Sants"), "03063", track = "4"),
            ROMA to departure("13:22", 0, "REGIONAL_RAIL", "S5", far, listOf("Treviglio"), track = "21"),
        ).forEach { (station, train) ->
            val image = DeparturesImage(station.copy(stopTimes = listOf(train)).withTrains(), Layout.FULL, Messages.of("en"), AT, null, null)
            assertNull(image.undrawableText(), station.stop.name)
            assertFalse(image.svg().content.contains(far), station.stop.name)
        }
        // a EuroCity without an operator (a feed without it): Trenitalia, as before
        val ec = departure("13:20", 0, "LONG_DISTANCE", "EC 81", "", listOf("Verona Porta Nuova", "Bolzano"), "81", track = "9")
        assertTrue(svg(ROMA.copy(stopTimes = listOf(ec)).withTrains()).contains(">Trenitalia</text>"))
    }

    @Test
    fun `resvg draws the boards of the countries`() {
        val resvg = resvg
        assumeTrue(resvg != null, "libresvg.so not built (./gradlew :core:buildResvg)")
        File("build/render").mkdirs()
        STATIONS.forEach { (station, board) ->
            val card = resvg!!.png(DeparturesImage(station, Layout.CARD, Messages.of("en"), AT, "errance.litote.org", "Transitous").svg())
            val image = ImageIO.read(card.inputStream())
            assertEquals(1200, image.width)
            assertEquals(630, image.height)
            File("build/render/$board-card.png").writeBytes(card)
            File("build/render/$board-full.png").writeBytes(resvg.png(DeparturesImage(station, Layout.FULL, Messages.of("en"), AT, "errance.litote.org", "Transitous").svg()))
        }
    }
}
