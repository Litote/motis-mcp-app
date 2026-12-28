/**
 * Generates core/src/main/resources/stations/station-codes.tsv: the UIC code of the railway stations of the feeds, to know
 * that "Brussel-Zuid" (OpenOV) and "Bruxelles-Midi" (Eurostar) are one station.
 *
 * Sources:
 *  * the stops of the trains of the map of a MOTIS server (Transitous by default);
 *  * Trainline stations (https://github.com/trainline-eu/stations, ODbL): UIC code, coordinates and local name;
 *  * station-codes-decisions.tsv of this module: the few cases a human settled.
 *
 * Usage: `./gradlew :tools:station-names:stationCodes [-Pcsv=stations.csv] [-Pstops=stops.json] [-Pmotis=https://…]
 * [-Pprevious=station-codes.tsv]`. The names and the positions of the present file are kept for the stations that did not
 * change, so that the file only changes with the stations; -Pprevious gives another file whose ones are kept too.
 * The cases to settle are written in build/station-codes-review.tsv. The result is published under the ODbL, as stations.tsv.
 */
package org.litote.motis.stations

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

private const val METERS_PER_DEGREE: Double = 111_320.0

/** Distance (m) between a stop and the station of the reference it is at. */
private const val AT_STATION_M: Double = 300.0

/** Distance (m) to look for the station of a stop put at the wrong place, by its name. */
private const val AROUND_M: Double = 3_000.0

/** Distance (m) between the stops of a station in one feed: its platforms, of the same name. */
private const val PLATFORMS_M: Double = 700.0

/** Distance (m) under which the server merges the boards of the feeds (STATION_RADIUS). */
private const val MERGED_M: Double = 200.0

/** Distance (m) between a stop and the coordinates of its decision. */
private const val DECIDED_M: Double = 300.0

private const val CELL_DEGREES: Double = 0.05

/** Distance (m) under which a station has not moved since the previous file: another platform, or the next version of its feed. */
private const val UNMOVED_M: Double = 200.0

/** Area of the map asked by default: Europe, where the stations have UIC codes. */
private val AREA: Tile = Tile(35.0, -10.0, 71.0, 32.0)
private const val TILE_DEGREES: Double = 3.0

/** The feeds with names in several languages, and their area: asked again in the [LANGUAGES], as their users do. */
private val TRANSLATED_FEEDS: Map<String, Tile> = mapOf("be-sncb" to Tile(49.4, 2.4, 51.6, 6.4))
private val LANGUAGES: List<String> = listOf("nl", "de", "en")
private const val SMALLEST_TILE: Double = 0.01
private val TRAINS: Set<String> = setOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL")

/** Words that do not tell a station from another one of its city. */
private val COMMON_WORDS: Set<String> =
    setOf(
        "gare", "bahnhof", "hauptbahnhof", "station", "stazione", "estacio", "estacion", "sncf", "hall", "halls", "voie", "voies",
        "quai", "fs", "sbb", "cff", "cfl", "tgv", "ter", "rer", "de", "du", "des", "d", "la", "le", "les", "l", "a", "au", "en", "sur",
        "sous", "ville", "centre", "central", "centrale", "centraal", "routiere", "hb", "fr", "be", "ch", "it", "lu", "es", "1", "2", "3", "4",
    )
private val ABBREVIATIONS: Map<String, String> =
    mapOf("st" to "saint", "ste" to "sainte", "hbf" to "hauptbahnhof", "bf" to "bahnhof", "bhf" to "bahnhof", "s" to "sur")

/** A UIC code in the id of a stop: "be-sncb_S8814001" (its check digit left out), "fr-breizhgo-ter_87481259". */
private val UIC_IN_ID: Regex = Regex("""(?<!\d)([78]\d{6})\d?(?!\d)""")

/** The year or the version ending the name of a feed: "…-Reference-Data-2027", "…-plan-tpg--82497". */
private val FEED_VERSION: Regex = Regex("""(-20\d\d|--\d+)$""")

internal data class Tile(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double) {
    fun quarters(): List<Tile> {
        val lat = (minLat + maxLat) / 2
        val lon = (minLon + maxLon) / 2
        return listOf(Tile(minLat, minLon, lat, lon), Tile(minLat, lon, lat, maxLon), Tile(lat, minLon, maxLat, lon), Tile(lat, lon, maxLat, maxLon))
    }
}

/** A station of the reference. */
internal data class Reference(val uic: String, val name: String, val lat: Double, val lon: Double) {
    val words: Set<String> = properWords(name)
}

/** A stop of the trains of a feed. */
internal data class FeedStop(val id: String, val name: String, val lat: Double, val lon: Double) {
    val feed: String = feedOf(id)
}

/** A station of a feed: its stops of the same name. */
internal data class FeedStation(val feed: String, val name: String, val lat: Double, val lon: Double, val ids: List<String>)

internal enum class Decision {
    /** This station has this UIC code. */
    SAME,

    /** As [SAME], and it is too far from the others for the server to merge its board: the board of another feed is complete. */
    MOVED,

    /** Another station than the one of the reference nearby. */
    DISTINCT,
}

internal data class Decided(val decision: Decision, val feed: String, val name: String, val lat: Double, val lon: Double, val uic: String)

/** A station of a feed with its code. */
internal data class Coded(val station: FeedStation, val uic: String, val moved: Boolean)

/** What a human has to settle: a [station] that may be the [reference]. */
internal data class ToReview(val reason: String, val station: FeedStation, val reference: Reference)

internal fun feedOf(stopId: String): String = stopId.substringBefore('_').replace(FEED_VERSION, "")

/** The words of [name] telling a station from the others of its city: "Paris Gare de l'Est" -> paris, est. */
internal fun properWords(name: String): Set<String> =
    normalize(name).split(' ').map { ABBREVIATIONS[it] ?: it }.filterTo(LinkedHashSet()) { it.isNotEmpty() && it !in COMMON_WORDS }

private fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
    hypot((lat1 - lat2) * METERS_PER_DEGREE, (lon1 - lon2) * METERS_PER_DEGREE * cos(Math.toRadians(lat1)))

/** 3: the same words, 2: the words of one in the other or half of them, 1: a word cut ("Bourg." for "Bourgogne"), else 0. */
internal fun likeness(a: Set<String>, b: Set<String>): Int =
    when {
        a.isEmpty() || b.isEmpty() -> 0
        a == b -> 3
        b.containsAll(a) || a.containsAll(b) || (a intersect b).size * 2 >= (a union b).size -> 2
        a.any { x -> x.length >= 5 && b.any { y -> y.length >= 4 && (y.startsWith(x) || x.startsWith(y)) } } -> 1
        else -> 0
    }

/** The stations of each feed: their stops of the same name, close to each other. */
internal fun stationsOf(stops: List<FeedStop>): List<FeedStation> =
    stops.groupBy { it.feed to normalize(it.name) }.values.flatMap { sameName ->
        val groups = mutableListOf<MutableList<FeedStop>>()
        for (stop in sameName.sortedBy { it.id }) {
            val group = groups.firstOrNull { distance(it.first().lat, it.first().lon, stop.lat, stop.lon) <= PLATFORMS_M }
            if (group != null) group += stop else groups += mutableListOf(stop)
        }
        groups.map { g -> g.first().let { FeedStation(it.feed, it.name.trim(), it.lat, it.lon, g.map(FeedStop::id)) } }
    }

internal class StationCoder(references: List<Reference>, private val decisions: List<Decided>) {
    private val byUic: Map<String, Reference> = references.associateBy { it.uic }
    private val grid: Map<Pair<Int, Int>, List<Reference>> = references.groupBy { cell(it.lat, it.lon) }

    val coded: MutableList<Coded> = mutableListOf()
    val toReview: MutableList<ToReview> = mutableListOf()

    fun code(stations: List<FeedStation>) {
        val doubtful = mutableListOf<Pair<FeedStation, Reference>>()
        for (station in stations) {
            val decided = decisions.firstOrNull { it.matches(station) }
            if (decided != null) {
                if (decided.decision != Decision.DISTINCT) coded += Coded(station, decided.uic, decided.decision == Decision.MOVED)
                continue
            }
            val sure = sureReference(station)
            if (sure != null) coded += Coded(station, sure.uic, moved = false) else likelyReference(station)?.let { doubtful += station to it }
        }
        // a feed does not have a station twice under two names: the other one is a neighbor ("Lausanne-Flon")
        val known = coded.mapTo(HashSet()) { it.station.feed to it.uic }
        doubtful.filter { [station, reference] -> (station.feed to reference.uic) !in known }
            .mapTo(toReview) { [station, reference] -> ToReview("name", station, reference) }
        reviewFarStations()
    }

    /** The reference of [station]: the code in its ids, else the station of its name where it is, else the only one there. */
    private fun sureReference(station: FeedStation): Reference? {
        val byCode =
            station.ids.asSequence().flatMap { UIC_IN_ID.findAll(it.substringAfter('_')) }.mapNotNull { byUic[it.groupValues[1]] }
                .firstOrNull { distance(station.lat, station.lon, it.lat, it.lon) <= AROUND_M }
        if (byCode != null) return byCode
        val words = properWords(station.name)
        val around = around(station)
        val here = around.filter { it.second <= AT_STATION_M }
        val best = around.maxWithOrNull(compareBy({ likeness(words, it.first.words) }, { -it.second })) ?: return null
        val likeness = likeness(words, best.first.words)
        return when {
            likeness >= 1 && best.second <= AT_STATION_M -> best.first
            // better named after another station a bit further: doubtful, but for the very same name
            likeness == 3 && here.isEmpty() -> best.first
            likeness < 2 -> here.singleOrNull()?.first
            else -> null
        }
    }

    private fun likelyReference(station: FeedStation): Reference? {
        val words = properWords(station.name)
        val around = around(station)
        return around.filter { likeness(words, it.first.words) >= 2 }.minByOrNull { it.second }?.first
            ?: around.filter { it.second <= AT_STATION_M }.minByOrNull { it.second }?.first
    }

    /** The stations of a feed the server does not merge with the ones of the other feeds. */
    private fun reviewFarStations() {
        for ((uic, all) in coded.groupBy { it.uic }) {
            val settled = all.filter { !it.moved }
            for (one in settled) {
                val others = settled.filter { it.station.feed != one.station.feed }
                if (others.isEmpty() || others.any { distance(one.station.lat, one.station.lon, it.station.lat, it.station.lon) <= MERGED_M }) continue
                toReview += ToReview("far", one.station, byUic[uic] ?: continue)
            }
        }
    }

    private fun around(station: FeedStation): List<Pair<Reference, Double>> {
        val [row, column] = cell(station.lat, station.lon)
        return (row - 1..row + 1).flatMap { r -> (column - 1..column + 1).flatMap { c -> grid[r to c].orEmpty() } }
            .map { it to distance(station.lat, station.lon, it.lat, it.lon) }
            .filter { it.second <= AROUND_M }
    }

    private fun cell(lat: Double, lon: Double): Pair<Int, Int> = floor(lat / CELL_DEGREES).toInt() to floor(lon / CELL_DEGREES).toInt()

    private fun Decided.matches(station: FeedStation): Boolean =
        feed == station.feed && normalize(name) == normalize(station.name) && distance(lat, lon, station.lat, station.lon) <= DECIDED_M
}

/**
 * The lines of the generated file: the stations of several feeds with several names, or moved (for the others, the server
 * needs no code). The station of a code whose board the moved ones take comes first: the one with the most feeds around it.
 */
internal fun usefulCodes(coded: List<Coded>): List<Coded> =
    coded.groupBy { it.uic }.toSortedMap().values.flatMap { all ->
        val names = all.map { normalize(it.station.name) }.distinct()
        // one feed is enough when it has the names of several languages: "Courtrai" and "Kortrijk"
        val severalFeeds = all.map { it.station.feed }.distinct().size > 1 || all.any { it.station.feed in TRANSLATED_FEEDS }
        if (!severalFeeds || names.size < 2 && all.none { it.moved }) return@flatMap emptyList()
        fun feedsAround(c: Coded) =
            all.filter { distance(c.station.lat, c.station.lon, it.station.lat, it.station.lon) <= MERGED_M }.map { it.station.feed }.distinct().size
        all.sortedWith(compareBy({ it.moved }, { -feedsAround(it) }, { it.station.feed }, { it.station.name }))
    }

/** The stations of a generated file, by feed and name. */
internal class PreviousStations(vararg files: String) {
    private val stations: Map<Pair<String, String>, List<FeedStation>> =
        files.flatMap { it.lines() }.filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
            .map { (_, feed, name, lat, lon) -> FeedStation(feed, name, lat.toDouble(), lon.toDouble(), emptyList()) }
            .groupBy { it.feed to normalize(it.name) }

    /** [station] as it was written, when it did not move: the first of its platforms is not the same every day. */
    fun unchanged(station: FeedStation): FeedStation =
        stations[station.feed to normalize(station.name)]?.firstOrNull { distance(it.lat, it.lon, station.lat, station.lon) <= UNMOVED_M }
            ?.copy(ids = station.ids) ?: station
}

internal fun parseDecisions(text: String): List<Decided> =
    text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
        val cells = line.split('\t')
        require(cells.size >= 6) { "decision, feed, name, lat, lon and uic expected: $line" }
        val decision = Decision.valueOf(cells[0].uppercase())
        require((decision == Decision.DISTINCT) == cells[5].isBlank()) { "a UIC code is expected but for a distinct station: $line" }
        Decided(decision, cells[1], cells[2], cells[3].toDouble(), cells[4].toDouble(), cells[5])
    }.toList()

/** The stops of the trains among [stops]: MOTIS only applies its `modes` parameter to grouped stops, and gives those of the buses too. */
internal fun parseStops(stops: JsonArray): List<FeedStop> =
    stops.mapNotNull { stop ->
        val o = stop.jsonObject
        val id = o["stopId"]?.jsonPrimitive?.content ?: return@mapNotNull null
        if (o["modes"]?.jsonArray.orEmpty().none { it.jsonPrimitive.content in TRAINS }) return@mapNotNull null
        FeedStop(id, o.getValue("name").jsonPrimitive.content, o.getValue("lat").jsonPrimitive.content.toDouble(), o.getValue("lon").jsonPrimitive.content.toDouble())
    }

private fun references(csv: String): List<Reference> =
    readCsv(csv, ';').filter { it.getValue("uic").isNotEmpty() && it.getValue("latitude").isNotEmpty() && it["is_airport"] != "t" }
        .map { Reference(it.getValue("uic"), it.getValue("name").trim(), it.getValue("latitude").toDouble(), it.getValue("longitude").toDouble()) }

private fun get(url: String): HttpResponse<String> =
    http.send(
        HttpRequest.newBuilder(URI(url)).header("User-Agent", USER_AGENT).timeout(Duration.ofSeconds(120)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

/** The stops of the trains in Europe, those of the [TRANSLATED_FEEDS] once in each language. */
private fun stopsOfServer(motis: String): List<FeedStop> =
    stopsOfMap(motis, AREA) +
        TRANSLATED_FEEDS.flatMap { (feed, area) ->
            LANGUAGES.flatMap { language -> stopsOfMap(motis, area, language).filter { it.feed == feed } }
        }

/**
 * The stops of the trains in [area] on the map of the server [motis], the tiles with too many stops cut in four. Their
 * names in [language], else as written by the feeds.
 */
private fun stopsOfMap(motis: String, area: Tile, language: String? = null): List<FeedStop> {
    val tiles = ArrayDeque<Tile>()
    generateSequence(area.minLat) { it + TILE_DEGREES }.takeWhile { it < area.maxLat }.forEach { lat ->
        generateSequence(area.minLon) { it + TILE_DEGREES }.takeWhile { it < area.maxLon }.forEach { lon ->
            tiles += Tile(lat, lon, lat + TILE_DEGREES, lon + TILE_DEGREES)
        }
    }
    val found = LinkedHashMap<String, FeedStop>()
    var failures = 0
    while (tiles.isNotEmpty()) {
        val tile = tiles.removeFirst()
        val response = get("$motis/api/v6/map/stops?min=${tile.minLat},${tile.minLon}&max=${tile.maxLat},${tile.maxLon}&modes=${TRAINS.joinToString(",")}" + language?.let { "&language=$it" }.orEmpty())
        val body = response.body()
        when {
            response.statusCode() == 200 -> parseStops(Json.parseToJsonElement(body).jsonArray).forEach { found[it.id] = it }
            "too many" in body && tile.maxLat - tile.minLat > SMALLEST_TILE -> tiles += tile.quarters()
            else -> {
                check(++failures <= 10) { "HTTP ${response.statusCode()} for $tile: ${body.take(200)}" }
                Thread.sleep(5_000L * failures)
                tiles += tile
            }
        }
        // a public server
        Thread.sleep(500)
    }
    return found.values.toList()
}

private fun FeedStation.cells(): List<String> = listOf(feed, name.replace('\t', ' '), fiveDecimals(lat.toString()), fiveDecimals(lon.toString()))

/** Arguments: the generated file, the decisions, the file of the cases to review, then --csv=, --stops= and --motis=. */
fun main(args: Array<String>) {
    val (out, decisions, review) = args.take(3).map(::File)
    fun option(name: String): String? = args.firstOrNull { it.startsWith("--$name=") }?.substringAfter('=')
    val previous = PreviousStations(*listOfNotNull(out, option("previous")?.let(::File)).filter(File::exists).map(File::readText).toTypedArray())
    val references = references(option("csv")?.let { File(it).readText() } ?: get(CSV_URL).body())
    val stops =
        option("stops")?.let { parseStops(Json.parseToJsonElement(File(it).readText()).jsonArray) }
            ?: stopsOfServer(option("motis") ?: "https://api.transitous.org")
    val stations = stationsOf(stops).map(previous::unchanged)
    val coder = StationCoder(references, parseDecisions(decisions.readText())).apply { code(stations) }
    val lines = usefulCodes(coder.coded)
    out.bufferedWriter().use { f ->
        f.write("# Generated by the tools/station-names module from Trainline stations (ODbL) and the stops of the feeds. Do not edit.\n")
        f.write("# uic\tfeed\tname\tlat\tlon\tmoved\n")
        lines.forEach { f.write((listOf(it.uic) + it.station.cells() + if (it.moved) "1" else "").joinToString("\t") + "\n") }
    }
    review.absoluteFile.parentFile.mkdirs()
    review.bufferedWriter().use { f ->
        f.write("# reason\tfeed\tname\tlat\tlon\tuic\treference\tdistance (m)\n")
        coder.toReview.sortedWith(compareBy({ it.reason }, { it.station.feed }, { it.station.name })).forEach { r ->
            val away = distance(r.station.lat, r.station.lon, r.reference.lat, r.reference.lon).toInt()
            f.write((listOf(r.reason) + r.station.cells() + listOf(r.reference.uic, r.reference.name, "$away")).joinToString("\t") + "\n")
        }
    }
    System.err.println("${stops.size} stops, ${stations.size} stations, ${coder.coded.size} with a code, ${lines.size} written to $out")
    System.err.println("${coder.toReview.size} to review in $review")
}
