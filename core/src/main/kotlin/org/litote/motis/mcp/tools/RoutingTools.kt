package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import org.litote.motis.mcp.AmbiguousPlaceException
import org.litote.motis.mcp.BikeOption
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.PlaceCandidate
import org.litote.motis.mcp.PlanQuery
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.TransferMargin
import org.litote.motis.mcp.WalkingSpeed
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.cities.CityJourneys
import org.litote.motis.mcp.cities.StationPairsCursor
import org.litote.motis.mcp.dto.withTrains
import org.litote.motis.mcp.dto.LocalizedNames
import org.litote.motis.mcp.dto.Coordinates
import org.litote.motis.mcp.dto.distanceKm
import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.fromMainLineStations
import org.litote.motis.mcp.dto.hasMainLineLegs
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.normalizeName
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.dto.withAlerts
import org.litote.motis.mcp.dto.withEndNames
import org.litote.motis.mcp.dto.withStops
import org.litote.motis.mcp.dto.withoutRushedChanges
import org.litote.motis.mcp.dto.withoutTwinTrains
import org.litote.motis.mcp.dto.withoutWalksInStations
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

fun Server.addRoutingTools(gateway: MotisGateway, cityJourneys: CityJourneys, view: AppView) {
    motisTool(
        name = "plan_journey",
        labels = ToolLabels("Plan a journey", "🧭 Planning journeys…", "🧭 Journeys found"),
        description =
            """
            Use this when the user asks how to get from one place to another by public transport (itineraries, times,
            transfers). Give the places as the user said them: names, addresses, stop ids or 'lat,lon'. Returns
            itineraries with their walking legs, transfers and real-time delays when available, shown as a list and on
            a map. When a name is ambiguous, it fails with the candidates: call it again with the right one.
            Between two city names (e.g. 'Paris' to 'Nantes'), the itineraries go from station to station, without the
            local legs; give an address for door to door. The itineraries may not all leave from or arrive at the same
            station: give the station, local time and track of the departure and of the arrival of each one.
            For the best journey over a period (the fastest of the day, the last train of the evening), give 'time' and
            'until' in ONE call: every itinerary leaving in between, rather than several calls or pages.
            Not for the area reachable within a time (reachability) nor for the departures of a stop (departures).
            $ALERTS_DESCRIPTION
            """.trimIndent(),
        output = OutputSchema(JourneyResult.serializer()),
        view = view,
        schema = {
            // required, though 'position' alone is still accepted: with a constrained decoding of the tool calls, a small
            // model can no longer leave the origin out
            string(
                "from",
                "Origin: place name, stop id or 'lat,lon' (the position of the user when they gave no origin). " +
                    "Never guessed: with neither an origin nor a position of the user, ask the user.",
                required = true,
            )
            string("to", "Destination: place name, stop id or 'lat,lon'. Names are searched near the origin.", required = true)
            string(
                "position",
                "Position of the user, 'lat,lon', only when the user gave or shared it: favors the places near it.",
            )
            string("time", "Departure (or arrival with arriveBy) date-time, ISO-8601: with offset, or in the local time of the origin. Default: now.")
            string(
                "until",
                "Latest departure date-time, ISO-8601 like 'time', at most ${MotisGateway.MAX_SEARCH_WINDOW_HOURS} h after it: " +
                    "every itinerary leaving between 'time' and 'until' (e.g. the whole day, to compare them). Not with arriveBy.",
            )
            boolean("arriveBy", "true: 'time' is the latest arrival time.")
            stringArray("modes", "Allowed transit modes (default: all).", TRANSIT_MODES)
            integer("maxTransfers", "Maximum number of transfers.", minimum = 0, maximum = 10)
            integer(
                "maxWalkMinutes",
                "Maximum walk (or bike ride) to the first stop and from the last stop, in minutes " +
                    "(default ${MotisGateway.DEFAULT_MAX_WALK_MINUTES}): lower for a user who walks little.",
                minimum = 1,
                maximum = 60,
            )
            string("walkingSpeed", "Walking speed (default NORMAL, about 4.3 km/h).", enum = WalkingSpeed.entries.map { it.name })
            boolean("wheelchair", "true: accessible paths for a wheelchair user.")
            string(
                "transferMargin",
                "COMFORTABLE: 5 more minutes reserved for each transfer (default NORMAL).",
                enum = TransferMargin.entries.map { it.name },
            )
            string(
                "bike",
                "Bike of the user: TO_STATION (ridden to the first stop, then left there), " +
                    "ON_BOARD (carried on board, ridden at both ends; only trips allowing bikes). Default NONE.",
                enum = BikeOption.entries.map { it.name },
            )
            integer("count", "Minimum number of itineraries (default 5).", minimum = 1, maximum = 20)
            string("pageCursor", "Cursor returned by a previous call, for earlier or later itineraries.")
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val pageCursor = args.string("pageCursor")
        val walkingSpeed = args.enum<WalkingSpeed>("walkingSpeed") ?: WalkingSpeed.NORMAL
        val wheelchair = args.boolean("wheelchair") ?: false
        val transferMargin = args.enum<TransferMargin>("transferMargin") ?: TransferMargin.NORMAL
        val bike = args.enum<BikeOption>("bike") ?: BikeOption.NONE
        val language = args.stringList("language")
        val position = args.string("position")
        if (position != null && MotisGateway.parseCoordinates(position) == null) {
            throw MotisToolException("Invalid argument: 'position' must be 'lat,lon'")
        }
        // 'from' being required, a model knowing no origin writes one: "here" is the position of the user, if any
        val origin = args.string("from")?.takeUnless { isUnknownOrigin(it) }
        val start =
            origin
                ?: position
                ?: throw MotisToolException(
                    if (args.string("from") == null) "Invalid argument: 'from' or 'position' is required"
                    else "Invalid argument: 'from' is unknown (no position of the user): ask the user where they leave from",
                )
        val destination = args.requireString("to")
        // "je veux aller à Lyon": a model knowing no origin copies the destination
        if (origin != null && normalizeName(origin) == normalizeName(destination)) {
            throw MotisToolException(
                "Invalid argument: 'from' and 'to' are the same place (\"$destination\"): ask the user where they leave " +
                    "from, or where they go.",
            )
        }
        val [from, to] = gateway.journeyEnds(start, origin != null, destination, position, language)
        // MOTIS rides a bike only from/to coordinates, not from/to stops
        val fromPlace = if (bike != BikeOption.NONE) from.coordinates() else from.id
        val toPlace = if (bike == BikeOption.ON_BOARD) to.coordinates() else to.id
        var zone: String? = null
        val zoneOfPlaces: suspend () -> String? = { zone ?: (gateway.timeZone(from) ?: gateway.timeZone(to)).also { zone = it } }
        val time = args.instant("time", zoneOfPlaces)
        val arriveBy = args.boolean("arriveBy") ?: false
        val window = departureWindow(time, args.instant("until", zoneOfPlaces), arriveBy, pageCursor)
        val query =
            PlanQuery(
                from = fromPlace,
                to = toPlace,
                time = window?.start ?: time,
                arriveBy = arriveBy,
                transitModes = args.modes("modes"),
                maxTransfers = args.int("maxTransfers"),
                maxWalkMinutes = args.int("maxWalkMinutes") ?: MotisGateway.DEFAULT_MAX_WALK_MINUTES,
                walkingSpeed = walkingSpeed,
                wheelchair = wheelchair,
                transferMargin = transferMargin,
                bike = bike,
                numItineraries = args.int("count"),
                searchWindowSeconds = window?.let { (it.endInclusive - it.start).inWholeSeconds },
                maxItineraries = window?.let { MotisGateway.MAX_WINDOW_ITINERARIES },
                pageCursor = pageCursor,
                language = language,
            )
        val journeys =
            searchJourneys(gateway, cityJourneys, from, to, query)
                .withoutTwinTrains()
                .withoutRushedChanges()
                // the ends sent as stops, not as coordinates for a bike
                .withoutWalksInStations(fromStop = from.isStop && bike == BikeOption.NONE, toStop = to.isStop && bike != BikeOption.ON_BOARD)
                .leavingBy(window?.endInclusive)
        // the country of the two ends, the same one, tells nothing: Lyon from Paris, Amsterdam (Pays-Bas) from Paris
        val [shownFrom, shownTo] = from.withoutCountryOf(to) to to.withoutCountryOf(from)
        val named = journeys.withEndNames(from.askedName(), to.askedName(), shownFrom.area, shownTo.area).withStops()
        val result = (LocalizedNames.of(language)?.journey(named) ?: named).withAlerts().withTrains().copy(maxWalkMinutes = query.maxWalkMinutes)
        val options =
            listOfNotNull(
                walkingSpeed.takeIf { it != WalkingSpeed.NORMAL }?.let { "walking speed ${it.name}" },
                "wheelchair".takeIf { wheelchair },
                transferMargin.takeIf { it != TransferMargin.NORMAL }?.let { "transfer margin ${it.name}" },
                bike.takeIf { it != BikeOption.NONE }?.let { "bike ${it.name}" },
            )
        ToolOutput.of(
            journeySummary(shownFrom, shownTo, result, options, window?.label(zoneOfPlaces())),
            JourneyResult.serializer(),
            result,
            ToolOutput.legPolylinesMeta(result.legPolylines()),
        )
    }
}

private fun ResolvedPlace.coordinates(): String = latLon(lat, lon)

/**
 * The origin ([start], the position of the user when not [named]) and the [destination] of a journey, resolved; one of
 * them ambiguous told by the other one when it can be (see [candidateTold]).
 */
private suspend fun MotisGateway.journeyEnds(
    start: String,
    named: Boolean,
    destination: String,
    position: String?,
    language: List<String>?,
): Pair<ResolvedPlace, ResolvedPlace> {
    val from =
        try {
            resolvePlace(start, argument = if (named) "from" else "position", near = position, language = language)
        } catch (e: AmbiguousPlaceException) {
            // "brest strasbourg": Brest, France, the only one in the country of the destination
            val other =
                try {
                    resolvePlace(destination, "to", language = language)
                } catch (_: MotisToolException) {
                    throw e
                }
            candidateTold(e, other, language) ?: throw e
        }
    val to =
        try {
            resolvePlace(destination, "to", near = from.coordinates(), language = language)
        } catch (e: AmbiguousPlaceException) {
            candidateTold(e, from, language) ?: throw e
        }
    return from to to
}

/**
 * The candidate of the ambiguous place [e] that [other], the other end of the journey, tells, resolved: the city rather
 * than the stops of its name in the city of [other] (Rennes from Paris, not the station of its metro), else the only one
 * in the country of [other]. Null when none or several are.
 */
private suspend fun MotisGateway.candidateTold(e: AmbiguousPlaceException, other: ResolvedPlace, language: List<String>?): ResolvedPlace? {
    val told = cityRatherThanLocalStops(e.candidates, other) ?: candidateInCountryOf(e.candidates, other)
    return told?.let { resolvePlace(it.place, e.argument, language = language) }
}

/**
 * The only place of [candidates] not a stop, when [other] is a city and the stops are all in it: null else. From a
 * position in Paris, its station Rennes may be the one meant: still ambiguous.
 */
private fun cityRatherThanLocalStops(candidates: List<PlaceCandidate>, other: ResolvedPlace): PlaceCandidate? {
    if (!other.isCity) return null
    val [stops, places] = candidates.partition { it.isStop }
    val local = { candidate: PlaceCandidate ->
        MotisGateway.parseNamedCoordinates(candidate.place)?.second?.let { [lat, lon] -> distanceKm(lat, lon, other.lat, other.lon) <= SAME_CITY_KM } == true
    }
    return places.singleOrNull()?.takeIf { stops.isNotEmpty() && stops.all(local) && !local(it) }
}

/** The stops of a city around its center (Rennes, a station of the metro of Paris: 3 km from its center). */
private const val SAME_CITY_KM: Double = 15.0

/**
 * The candidate of [candidates] in the country of [other], the other end of the journey: null when none or several
 * are, or when a country is unknown.
 */
private suspend fun MotisGateway.candidateInCountryOf(candidates: List<PlaceCandidate>, other: ResolvedPlace): PlaceCandidate? {
    val country = country(other.lat, other.lon) ?: return null
    val inCountry =
        candidates.filter { candidate ->
            val [lat, lon] = MotisGateway.parseNamedCoordinates(candidate.place)?.second ?: return null
            (country(lat, lon) ?: return null) == country
        }
    return inCountry.singleOrNull()
}

/** Journeys of [query] from [from] to [to]: from station to station between two cities (see [CityJourneys]). */
private suspend fun searchJourneys(
    gateway: MotisGateway,
    cityJourneys: CityJourneys,
    from: ResolvedPlace,
    to: ResolvedPlace,
    query: PlanQuery,
): JourneyResult {
    // from station to station (a bike is ridden from the coordinates of the city): between two cities, or a city and a station
    val byStations = (from.isCity || to.isCity) && (from.isCity || from.isStop) && (to.isCity || to.isStop)
    if (byStations && query.bike == BikeOption.NONE) return cityJourneys.plan(from, to, query)
    if (query.pageCursor?.let(StationPairsCursor::isStationPairs) == true) {
        throw MotisToolException(
            "Invalid argument: 'pageCursor' was returned for the journeys between two cities: call again with " +
                "the 'from', 'to' and 'bike' of that call, or without 'pageCursor'",
        )
    }
    return gateway.plan(query).toDto().fromMainLineStations(from.center().takeIf { from.isCity }, to.center().takeIf { to.isCity })
}

/**
 * Departures from [time] (default: now) to [until], null without [until]: checked against [arriveBy] and [pageCursor],
 * and at most [MotisGateway.MAX_SEARCH_WINDOW_HOURS] long.
 */
internal fun departureWindow(time: Instant?, until: Instant?, arriveBy: Boolean, pageCursor: String?, now: Instant = Clock.System.now()): ClosedRange<Instant>? {
    until ?: return null
    if (arriveBy) throw MotisToolException("Invalid argument: 'until' is the latest departure, not with 'arriveBy'")
    if (pageCursor != null) throw MotisToolException("Invalid argument: 'until' already gives every itinerary in between, not with 'pageCursor'")
    val start = time ?: now
    if (until <= start) throw MotisToolException("Invalid argument: 'until' must come after 'time'")
    if (until - start > MotisGateway.MAX_SEARCH_WINDOW_HOURS.hours) {
        throw MotisToolException("Invalid argument: 'until' must be at most ${MotisGateway.MAX_SEARCH_WINDOW_HOURS} h after 'time'")
    }
    return start..until
}

/** The itineraries leaving by [until]: MOTIS widens the window to get enough of them. */
private fun JourneyResult.leavingBy(until: Instant?): JourneyResult =
    if (until == null) this else copy(itineraries = itineraries.filter { Instant.parse(it.startTime) <= until })

/** "06:00 to 22:00": the window in the local time of [tz]. */
private fun ClosedRange<Instant>.label(tz: String?): String = "${hhmm(start.toString(), tz)} to ${hhmm(endInclusive.toString(), tz)}"

/**
 * Text of the journeys [result] from [from] to [to], with the non-default [options] of the search and its departure
 * [window] ("06:00 to 22:00").
 */
private fun journeySummary(from: ResolvedPlace, to: ResolvedPlace, result: JourneyResult, options: List<String>, window: String? = null): String =
    buildString {
        val leaving = window?.let { " leaving from $it" } ?: ""
        appendLine("From ${from.label} to ${to.label}: ${result.itineraries.size} itinerary(ies)$leaving.")
        listOfNotNull(from.label.takeIf { from.isCity }, to.label.takeIf { to.isCity })
            .takeIf { it.isNotEmpty() && result.hasMainLineLegs() }
            ?.let { appendLine("Long-distance trains from/to the stations of ${it.joinToString(" and ")}, without the local legs to/from the city center.") }
        // from/to a city, the model takes the station of the first itinerary for all of them (from/to an address, the
        // stops differ anyway, and the legs say it)
        if (from.isCity) result.itineraries.differingStops("Departure stations") { it.departure?.name }?.let { appendLine(it) }
        if (to.isCity) result.itineraries.differingStops("Arrival stations") { it.arrival?.name }?.let { appendLine(it) }
        options.takeIf { it.isNotEmpty() }?.let { appendLine("Options: ${it.joinToString()}.") }
        result.itineraries.forEachIndexed { i, it -> appendLine("${i + 1}. ${it.describe()}") }
        result.itineraries.best()?.let { appendLine(it) }
        result.direct.firstOrNull()?.let { appendLine("Direct (without transit): ${it.describe()}") }
        appendAlerts(result.alerts)
    }.trimEnd()

/**
 * The numbers of the fastest itineraries, and of those with the fewest transfers when the fastest have more: "Fastest:
 * 5, 11 (126 min). Fewest transfers: 2, 7 (0)." Null for less than two itineraries.
 */
internal fun List<ItineraryDto>.best(): String? {
    if (size < 2) return null
    fun numbers(selector: (ItineraryDto) -> Long): Pair<List<Int>, Long> {
        val min = minOf(selector)
        return withIndex().filter { selector(it.value) == min }.map { it.index + 1 } to min
    }
    val [fastest, duration] = numbers { it.durationSeconds }
    val [fewest, transfers] = numbers { it.transfers }
    val fastestTransfers = fastest.minOf { this[it - 1].transfers }
    val fewestTransfers = if (fastestTransfers == transfers) "" else " Fewest transfers: ${fewest.joinToString()} ($transfers)."
    return "Fastest: ${fastest.joinToString()} (${duration / 60} min).$fewestTransfers"
}

/**
 * Warning listing the stops of the itineraries (with their numbers) when they differ, e.g. "Departure stations differ:
 * Paris Montparnasse (1, 2), Massy TGV (3)": else the model takes the station of the first one for all of them.
 */
private fun List<ItineraryDto>.differingStops(label: String, stop: (ItineraryDto) -> String?): String? {
    val numbers = withIndex().mapNotNull { [i, it] -> stop(it)?.let { name -> name to i + 1 } }.groupBy({ it.first }, { it.second })
    if (numbers.size < 2) return null
    return "$label differ: ${numbers.entries.joinToString { (name, n) -> "$name (${n.joinToString()})" }}: give the station of each itinerary."
}

private fun ResolvedPlace.center(): Coordinates = Coordinates(lat, lon)

/** Name of a place given by name (geocoded), null for coordinates: names the ends of a journey sent as coordinates. */
private fun ResolvedPlace.askedName(): String? = name.takeIf { MotisGateway.parseCoordinates(it) == null }

/**
 * Words a model writes as the origin when it knows none (normalized as by [normalizeName]): the position of the user, not
 * a place to search ("here" would be any stop named so, anywhere).
 */
private val UNKNOWN_ORIGINS: Set<String> =
    setOf(
        // English
        "here", "me", "my location", "current location", "my position", "current position", "my current location",
        "my current position", "user location", "user position", "user s location", "user s position", "users location",
        "your location", "location", "position", "near me", "where i am", "unknown", "lat lon",
        // French
        "ici", "moi", "ma position", "position actuelle", "ma position actuelle", "ma localisation", "localisation actuelle",
        "mon emplacement", "emplacement actuel", "ou je suis", "la ou je suis", "pres de moi", "inconnu",
        // German
        "hier", "mein standort", "aktueller standort", "meine position", "aktuelle position",
        // Spanish
        "aqui", "mi ubicacion", "ubicacion actual", "mi posicion", "posicion actual",
        // Italian
        "qui", "qua", "la mia posizione", "mia posizione", "posizione attuale",
        // Dutch
        "mijn locatie", "huidige locatie",
    )

/** True when [from] is not a place but the position of the user ("here", "ma position"), or blank. */
internal fun isUnknownOrigin(from: String): Boolean = normalizeName(from).let { it.isEmpty() || it in UNKNOWN_ORIGINS }
