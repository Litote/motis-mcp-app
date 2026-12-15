package org.litote.motis.mcp.dto

import kotlinx.serialization.Serializable

/**
 * What the views (and the images) show of a train or of an Île-de-France line, as at the stations: the brand and the
 * number of the train ("TGV INOUI" 6633, "TER" 891001), the logo of its brand, the pictogram of its line, the mission code
 * of a RER train. Computed once by the server for every view (see [withTrains]).
 *
 * [logo] and [pictogram] name the pictograms of ui/src/shared/sncf (`<logo>.svg`, `line-<pictogram>.svg`), drawn by the
 * views and the images.
 */
@Serializable
data class TrainDto(
    /** Brand or category of the train: "TGV INOUI", "TER", "ICE", the line when it is not followed by a number ("RE2"). */
    val brand: String? = null,
    val number: String? = null,
    /** Logo of the brand: inoui, ouigo, lyria, thalys, eurostar, frecciarossa, intercites. */
    val logo: String? = null,
    /** Pictogram of a RER, Transilien or tram line of Île-de-France: A, B… T3a… */
    val pictogram: String? = null,
    /** Mission code (four letters, e.g. JUJU) of a RER or Transilien train, shown in place of its number. */
    val mission: String? = null,
)

/** Modes of the trains (RAIL also includes the metros for MOTIS, not here: the labels of the DTOs). */
internal val RAIL_MODE_LABELS: Set<String> =
    setOf("RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")

/** Lines of Île-de-France with a pictogram (ui/src/shared/sncf/line-<line>.svg). */
internal val IDF_LINE_PICTOGRAMS: Set<String> =
    setOf(
        "A", "B", "C", "D", "E", "H", "J", "K", "L", "N", "P", "R", "U", "V",
        "T1", "T2", "T3a", "T3b", "T4", "T5", "T6", "T7", "T8", "T9", "T10", "T11",
    )

/** Agencies of the RER, Transilien and tram lines of Île-de-France: other networks have lines named "A" or "T1". */
private val IDF_AGENCIES: Regex = Regex("""\b(RER|Transilien|SNCF|RATP)\b""", RegexOption.IGNORE_CASE)

/**
 * Logos of the brands, by the start of the line name ("TGV INOUI 6633") or the agency; [lineAgency]: agency required with
 * [line] (IC is also the Intercity of other countries).
 */
private class Brand(val logo: String, val line: Regex? = null, val lineAgency: Regex? = null, val agency: Regex? = null)

private val BRANDS: List<Brand> =
    listOf(
        Brand("inoui", line = Regex("""^TGV\s*INOUI\b""", RegexOption.IGNORE_CASE)),
        Brand("ouigo", line = Regex("^OUIGO", RegexOption.IGNORE_CASE)),
        Brand("lyria", line = Regex("""^(TGV\s*)?LYRIA\b""", RegexOption.IGNORE_CASE)),
        Brand("thalys", line = Regex("""^THALYS\b""", RegexOption.IGNORE_CASE)),
        Brand("eurostar", line = Regex("""^(EST|EUROSTAR)\b""", RegexOption.IGNORE_CASE), agency = Regex("^Eurostar$", RegexOption.IGNORE_CASE)),
        Brand("frecciarossa", line = Regex("^(FR|FRECCIAROSSA)$", RegexOption.IGNORE_CASE)),
        Brand("intercites", line = Regex("^(IC|INTERCIT[EÉ]S)$", RegexOption.IGNORE_CASE), lineAgency = Regex("""^(SNCF\b.*)?$""", RegexOption.IGNORE_CASE)),
    )

/** Line code of the SNCF regional trains of some feeds ("C17", "K14": lines of TER Hauts-de-France), shown as TER. */
private val TER_LINE_CODE: Regex = Regex("^[A-Z]{1,2}\\d{1,3}$")
private val REGIONAL_MODES: Set<String> = setOf("REGIONAL_FAST_RAIL", "REGIONAL_RAIL")
private val LINE_AND_NUMBER: Regex = Regex("""^(.*\S)\s+(\d+)$""")
private val MISSION_CODE: Regex = Regex("""^\p{L}{4}$""")
private val TER_AGENCY: Regex = Regex("""^TER\b""", RegexOption.IGNORE_CASE)
private val SNCF_AGENCY: Regex = Regex("""^SNCF\b""", RegexOption.IGNORE_CASE)

/**
 * A TER train: a line code of the SNCF ([TER_LINE_CODE]), or any regional train of a TER agency ("TER BreizhGo"), whose
 * line name is the route ("Nantes - Clisson") rather than a brand.
 */
private fun isTerLine(mode: String, line: String, agency: String?): Boolean =
    mode in REGIONAL_MODES &&
        (TER_AGENCY.containsMatchIn(agency.orEmpty()) || (SNCF_AGENCY.containsMatchIn(agency.orEmpty()) && TER_LINE_CODE.matches(line)))

/** Digits at the end of [value], if any ("2229" of "RE_2 - 2229", "546" of "ICE 546"). */
private fun trailingDigits(value: String?): String? = value?.trimEnd()?.takeLastWhile(Char::isDigit)?.ifEmpty { null }

/**
 * Brand, logo and number of a train, from its line name ("TGV INOUI 6633" or "TER" with number 891001); null for the
 * other modes. The number of some feeds has the category or the line ("ICE 546", "RE_2 - 2229"): its digits. Without
 * its [agency] (null: the lines of an area), no logo of a brand that needs it ([Brand.lineAgency]): an IC may be the
 * Intercity of another country.
 */
private fun trainBrand(mode: String, line: String?, agency: String?, trainNumber: String?): TrainDto? {
    if (mode !in RAIL_MODE_LABELS || line.isNullOrBlank()) return null
    val number = trailingDigits(trainNumber) ?: trainNumber?.trim()?.ifEmpty { null }
    val match = LINE_AND_NUMBER.find(line.trim())
    val lineBrand = if (match != null && (number == null || match.groupValues[2] == number)) match.groupValues[1] else line.trim()
    val brand = if (isTerLine(mode, lineBrand, agency)) "TER" else lineBrand
    val logo =
        BRANDS.firstOrNull { b ->
            (b.line?.containsMatchIn(brand) == true && (b.lineAgency == null || (agency != null && b.lineAgency.containsMatchIn(agency)))) ||
                (!agency.isNullOrEmpty() && b.agency?.containsMatchIn(agency) == true)
        }?.logo
    return TrainDto(brand = brand, number = number ?: match?.groupValues?.get(2), logo = logo)
}

/** Pictogram of a RER, Transilien or tram line of Île-de-France, or null. */
private fun linePictogram(mode: String, line: String?, agency: String?): String? {
    val name = line?.trim()?.takeIf { it in IDF_LINE_PICTOGRAMS } ?: return null
    if (agency.isNullOrEmpty() || !IDF_AGENCIES.containsMatchIn(agency)) return null
    val modeMatches = if (name.startsWith("T")) mode == "TRAM" else mode in RAIL_MODE_LABELS
    return name.takeIf { modeMatches }
}

/**
 * The train of a departure or of a leg ([mode], [line], [agency], [trainNumber]), going to [end]; [headsign] is the
 * mission code of an Île-de-France RER or Transilien train, given as its headsign by Île-de-France Mobilités. Null for
 * a vehicle without brand nor pictogram (a bus, a metro).
 */
fun trainOf(mode: String, line: String?, agency: String?, trainNumber: String?, headsign: String? = null, end: String? = null): TrainDto? {
    val pictogram = linePictogram(mode, line, agency)
    val brand = trainBrand(mode, line, agency, trainNumber)
    val code = headsign?.trim()
    val mission =
        code?.takeIf { pictogram != null && !pictogram.startsWith("T") && MISSION_CODE.matches(it) && it != end?.trim() }?.uppercase()
    if (brand == null && pictogram == null) return null
    return (brand ?: TrainDto()).copy(pictogram = pictogram, mission = mission)
}

/** Boards of the railway stations of some countries, like the ones at their stations (ui/src/boards). */
private val COUNTRY_BOARDS: List<Triple<String, String, String>> =
    listOf(
        Triple("sncf", "FR", "Europe/Paris"),
        Triple("db", "DE", "Europe/Berlin"),
        Triple("rfi", "IT", "Europe/Rome"),
        Triple("adif", "ES", "Europe/Madrid"),
        Triple("sncb", "BE", "Europe/Brussels"),
        Triple("nationalRail", "GB", "Europe/London"),
        Triple("sbb", "CH", "Europe/Zurich"),
        Triple("ns", "NL", "Europe/Amsterdam"),
    )

/**
 * Board of the station of the departures like the ones of its country, if any: a station with trains (not a bus or
 * metro stop) in one of [COUNTRY_BOARDS]. Without its country (a geocoding failure), its time zone tells it: not always,
 * the time zone of a stop may be the one of a foreign operator (Amsterdam Centraal in Europe/Brussels).
 */
private fun DeparturesResult.countryBoard(): String? {
    if (stopTimes.none { it.mode in RAIL_MODE_LABELS }) return null
    return COUNTRY_BOARDS.firstOrNull { (_, country, tz) -> if (stop.country != null) stop.country == country else stop.tz == tz }?.first
}

/**
 * The trains of the departures (and of the lines of the station), and the board of the station: once the names are
 * final (translated, merged), the mission code being told from the end of the trip.
 */
fun DeparturesResult.withTrains(): DeparturesResult =
    copy(
        stopTimes =
            stopTimes.map { st ->
                // the end of the trip (its origin for an arrival): the big label of a board
                val end = (if (arriveBy) st.stops?.firstOrNull() else st.stops?.lastOrNull())?.name ?: st.headsign
                st.copy(train = trainOf(st.mode, st.line, st.agency, st.trainNumber, st.headsign, end))
            },
        // their tabs: the pictogram of an Île-de-France line only
        stationLines = stationLines?.map { line -> line.copy(train = trainOf(line.mode, line.line, line.agency, null)?.pictogram?.let { TrainDto(pictogram = it) }) },
    ).let { it.copy(board = it.countryBoard()) }

/** The trains of the legs, going to their terminus (the end of the leg for a server without it). */
fun ItineraryDto.withTrains(): ItineraryDto =
    copy(
        legs =
            legs.map { leg ->
                // a leg without agency in the feed: an agency known to be empty, as on a departures board
                leg.copy(train = trainOf(leg.mode, leg.line, leg.agency.orEmpty(), leg.trainNumber, leg.headsign, leg.terminus ?: leg.to.name))
            },
    )

fun JourneyResult.withTrains(): JourneyResult = copy(itineraries = itineraries.map { it.withTrains() }, direct = direct.map { it.withTrains() })

fun TripResult.withTrains(): TripResult = copy(itinerary = itinerary.withTrains())

/**
 * The brands of the lines of an area, named by their names: without their agency (not given by MOTIS), neither the
 * brands that need it nor the pictograms of the Île-de-France lines.
 */
fun AreaResult.withTrains(): AreaResult = copy(routes = routes.map { it.copy(train = trainOf(it.mode, it.names.joinToString(" / "), null, null)) })
