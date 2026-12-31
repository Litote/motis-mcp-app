package org.litote.motis.mcp.dto

import org.litote.motis.client.client.MapClient
import org.litote.motis.client.client.RoutingClient
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.EncodedPolyline
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.LocationType
import org.litote.motis.client.model.Match
import org.litote.motis.client.model.Mode
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.Reachable
import org.litote.motis.client.model.RouteInfo
import org.litote.motis.client.model.RoutePolyline
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.BoundingBox
import org.litote.motis.mcp.KM_PER_DEGREE
import org.litote.motis.mcp.StopTimes
import kotlin.time.Instant

/** Maximum number of stops sent to the views: the most important ones are kept. */
const val MAX_STOPS: Int = 400

/** Maximum number of route polylines sent to the views, and their maximum total size. */
const val MAX_POLYLINES: Int = 1000
const val MAX_POLYLINE_CHARS: Int = 400_000

/** Maximum number of (grouped) routes sent to the views. */
const val MAX_ROUTES: Int = 300

/** Maximum number of reachable places sent to the views, spread over the travel times (see [sampled]). */
const val MAX_REACHABLE: Int = 3000

/** Maximum number of rental stations and vehicles sent to the views (closest to the center of the area first). */
const val MAX_POINTS: Int = 1000

/**
 * A rental "station" with more vehicles than this is an area-wide virtual station (e.g. a free-floating operator
 * reporting all its vehicles of a city in a single station located at one point), not a place to pick a vehicle: the
 * largest docking stations have about a hundred docks.
 */
const val AREA_STATION_MIN_VEHICLES: Int = 200

fun BoundingBox.toDto(): Bbox = Bbox(minLat, minLon, maxLat, maxLon)

/** GTFS colors are hexadecimal without `#`. */
private val HEX_COLOR: Regex = Regex("^#?[0-9A-Fa-f]{6}$")

/** `#rrggbb` color of the feeds, null when missing or invalid (inserted in the style of the views). */
fun color(value: String?): String? =
    value?.trim()?.takeIf { HEX_COLOR.matches(it) }?.let { if (it.startsWith("#")) it else "#$it" }

fun Mode.label(): String = serialName()

fun EncodedPolyline.toDto(): Polyline = Polyline(points, precision.toInt())

/**
 * [train]: a stop of a train, which does not leave before its scheduled time (see [notBefore]), and is named after its
 * station when its feed names it "Gare SNCF" (see [StationNames.stationName]).
 */
fun Place.toDto(train: Boolean = false): PlaceDto =
    PlaceDto(
        // not the coordinates named START and END by MOTIS
        name = if (stopId != null) stopName(train) else name,
        lat = lat,
        lon = lon,
        stopId = stopId,
        modes = modes?.map { it.label() },
        track = track,
        arrival = arrival?.toString(),
        departure = departure.notBefore(scheduledDeparture, train)?.toString(),
        scheduledArrival = scheduledArrival?.toString(),
        scheduledDeparture = scheduledDeparture?.toString(),
        cancelled = cancelled?.takeIf { it },
        tz = tz,
    )

fun Match.toDto(): PlaceMatchDto =
    PlaceMatchDto(
        id = id,
        name = if (type == LocationType.STOP) displayName(name, id) else withoutEmptyParts(name),
        type = type.serialName(),
        lat = lat,
        lon = lon,
        area = areaName()?.let(::withoutEmptyParts),
        modes = modes?.map { it.label() }?.ifEmpty { null },
    )

/** Admin level of the country of a place. */
private const val COUNTRY_LEVEL: Double = 2.0

/** Admin levels of the region of a place: its region, else its county. */
private val REGION_LEVELS: List<Double> = listOf(4.0, 6.0)

/**
 * Area of a match: its areas matched or by default, but the match itself. A city is its own default area ("Amsterdam"),
 * also given beside the region matched by "Versailles, Île-de-France": its country instead (Pays-Bas), telling a foreign
 * city at a glance and two cities of the same name in two countries (Versailles, France and Versailles, États-Unis).
 * None for a stop whose name holds it: "Paris-Est", not "Paris-Est — Paris", like "Paris Gare de Lyon". See
 * [regionalAreaName] for two cities of the same name in the same country.
 */
fun Match.areaName(): String? = areaName(listOf(COUNTRY_LEVEL) + REGION_LEVELS)

/**
 * Area of a match telling it from a place of the same name in the same country: as [areaName], but the region of a city
 * instead of its country (Saint-Denis, Île-de-France and Saint-Denis, La Réunion).
 */
fun Match.regionalAreaName(): String? = areaName(REGION_LEVELS + COUNTRY_LEVEL)

/** Admin level of the municipality of a place: Givors, in the district of Lyon (7). */
private const val MUNICIPALITY_LEVEL: Double = 8.0

/** Whether this match is in the city of [address], by its municipality ("Bruxelles - Brussel" in two languages) or its postcode. */
fun Match.isIn(address: CityAddress): Boolean =
    areas.any { area -> area.adminLevel == MUNICIPALITY_LEVEL && area.name.split(" - ", "/").plus(area.name).any { searchWords(it) == searchWords(address.city) } } ||
        address.postcode != null && address.postcode in zip.orEmpty().split(';')

/** Whether the municipality of this match is known. */
fun Match.hasMunicipality(): Boolean = areas.any { it.adminLevel == MUNICIPALITY_LEVEL }

/** Whether this match is in the district named after the city of [address], but in another municipality. */
fun Match.isInDistrictOf(address: CityAddress): Boolean =
    !isIn(address) && areas.any { it.adminLevel < MUNICIPALITY_LEVEL && it.adminLevel >= MUNICIPALITY_LEVEL - 2 && searchWords(it.name) == searchWords(address.city) }

/** City of a match: its default area, else its municipality, null when the geocoder does not give it. */
fun Match.cityName(): String? = (areas.firstOrNull { it.default == true } ?: areas.firstOrNull { it.adminLevel == MUNICIPALITY_LEVEL })?.name

/** Distance beyond which two stops of the same name are two places, not the two sides of a street or a loop. */
private const val HOMONYM_STOPS_KM: Double = 1.0

/**
 * Whether the vehicle goes from a stop to another one of the same name: the coach 931 of BreizhGo from Brest to Quimper,
 * "Gare Routière SNCF" in both. Not the trains, whose stations are known (see [StationNames.stationName]).
 */
internal fun Itinerary.hasEndsNamedAlike(): Boolean {
    val from = legs.firstOrNull()?.from ?: return false
    val to = legs.last().to
    return legs.none { it.mode in TRAINS } &&
        normalizeName(from.name) == normalizeName(to.name) &&
        distanceKm(from.lat, from.lon, to.lat, to.lon) > HOMONYM_STOPS_KM
}

/** This trip, the names of its ends (and its headsign, when it is the name of its last stop) after their cities [fromCity] and [toCity]. */
internal fun Itinerary.withCitiesOfEnds(fromCity: String, toCity: String): Itinerary {
    val from = legs.first().from
    val to = legs.last().to

    fun Place.named(): Place =
        when (stopId) {
            from.stopId -> copy(name = "$fromCity - ${displayName(name, stopId)}")
            to.stopId -> copy(name = "$toCity - ${displayName(name, stopId)}")
            else -> this
        }
    return copy(
        legs =
            legs.map { leg ->
                leg.copy(
                    from = leg.from.named(),
                    to = leg.to.named(),
                    tripFrom = leg.tripFrom?.named(),
                    tripTo = leg.tripTo?.named(),
                    headsign = if (leg.headsign == to.name) to.named().name else leg.headsign,
                )
            },
    )
}

/** Country of a match, null when the geocoder does not give it. */
fun Match.countryName(): String? = areas.firstOrNull { it.adminLevel == COUNTRY_LEVEL }?.name

private fun Match.areaName(levels: List<Double>): String? {
    val area = ownOrLevelArea(levels) ?: return null
    return area.takeUnless { type == LocationType.STOP && " ${normalizeName(area)} " in " ${normalizeName(name)} " }
}

private fun Match.ownOrLevelArea(levels: List<Double>): String? {
    val own = areas.filter { it.default == true || it.matched }.map { it.name }.distinct()
    val others = own - name
    if (others.isNotEmpty()) return others.joinToString(", ")
    return levels.firstNotNullOfOrNull { level -> areas.firstOrNull { it.adminLevel == level && it.name != name }?.name }
        ?: own.firstOrNull()
}

/** Display order of the modes: trains first, then urban transit. */
private val MODE_ORDER: List<String> =
    listOf(
        "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "RAIL", "SUBURBAN",
        "SUBWAY", "METRO", "TRAM", "BUS", "COACH", "FERRY", "FUNICULAR", "AERIAL_LIFT", "CABLE_CAR",
    )

private fun modeRank(mode: String): Int = MODE_ORDER.indexOf(mode).let { if (it < 0) MODE_ORDER.size else it }

/** Short name made of two UN/LOCODE station codes, e.g. "BEBMI -> FRQBM" (Eurostar): unreadable, unlike its long name. */
private val STATION_CODES_NAME: Regex = Regex("""^[A-Z]{5}\s*(->|→|-|/)\s*[A-Z]{5}$""")

/**
 * Displayed name of a line: the first of [names] neither blank nor made of station codes, else [longName], else the
 * first of [names] not blank (station codes rather than nothing).
 */
fun lineName(names: List<String?>, longName: String?): String? {
    val shown = names.mapNotNull { name -> name?.let(::displayLine)?.ifEmpty { null } }
    return shown.firstOrNull { !STATION_CODES_NAME.matches(it) }
        ?: longName?.let(::displayLine)?.ifEmpty { null }
        ?: shown.firstOrNull()
}

/** Displayed name of a route: its short name, unless blank or made of station codes (see [lineName]). */
fun routeName(shortName: String, longName: String): String = lineName(listOf(shortName), longName) ?: ""

private fun RouteInfo.names(): List<String> =
    transitRoutes.map { routeName(it.shortName, it.longName) }.filter { it.isNotBlank() }.distinct()

/** Trains for MOTIS `RAIL`, which also includes the metros. */
private val RAIL_MODES: Set<Mode> =
    setOf(
        Mode.RAIL, Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL, Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL,
        Mode.SUBURBAN, Mode.SUBWAY, Mode.METRO,
    )

/**
 * Filter of the routes on the transit [modes] (MOTIS semantics: `TRANSIT` for all of them, `RAIL` for the trains and
 * metros), null to keep them all.
 */
fun routeModeFilter(modes: List<Mode>?): ((Mode) -> Boolean)? {
    if (modes.isNullOrEmpty() || Mode.TRANSIT in modes) return null
    val accepted = modes.toSet() + (if (Mode.RAIL in modes) RAIL_MODES else emptySet())
    return { it in accepted }
}

/**
 * Routes grouped by mode, names and color: MOTIS returns one route per stop sequence,
 * hence many variants of the same line.
 */
private fun groupRoutes(routes: List<RouteInfo>): Pair<List<RouteDto>, Map<Long, Long>> {
    val groups = routes.groupBy { Triple(it.mode, it.names(), it.transitRoutes.firstNotNullOfOrNull { t -> t.color }) }
    val representative = mutableMapOf<Long, Long>()
    val dtos =
        groups.values.map { variants ->
            val main = variants.maxBy { it.numStops }
            variants.forEach { representative[it.routeIdx] = main.routeIdx }
            RouteDto(
                routeIdx = main.routeIdx,
                mode = main.mode.label(),
                names = main.names(),
                color = color(main.transitRoutes.firstNotNullOfOrNull { it.color }),
                textColor = color(main.transitRoutes.firstNotNullOfOrNull { it.textColor }),
                numStops = main.numStops,
                variants = variants.size,
            )
        }.sortedWith(compareBy<RouteDto>({ it.names.isEmpty() }, { modeRank(it.mode) }, { it.names.joinToString() }))
    return dtos to representative
}

/**
 * Polylines of the [routes], clipped to [clip] when given (the shapes of long distance routes are huge),
 * without duplicates, within a size budget. The routeIndexes of MOTIS are positions in [routes] (all of them, before
 * [keepMode]): a polyline is dropped when all its routes are filtered out.
 */
private fun polylines(
    polylines: List<RoutePolyline>,
    routes: List<RouteInfo>,
    representative: Map<Long, Long>,
    clip: BoundingBox?,
    keepMode: ((Mode) -> Boolean)?,
): List<RoutePolylineDto> {
    var budget = MAX_POLYLINE_CHARS
    return polylines
        .asSequence()
        .filter { p -> keepMode == null || p.routeIndexes.any { i -> routes.getOrNull(i.toInt())?.mode?.let(keepMode) == true } }
        .flatMap { p ->
            val precision = p.polyline.precision.toInt()
            val parts =
                if (clip == null) {
                    listOf(p.polyline.points)
                } else {
                    PolylineCodec.clip(PolylineCodec.decode(p.polyline.points, precision), clip)
                        .map { PolylineCodec.encode(it, precision) }
                }
            val routeIdx =
                p.routeIndexes
                    .mapNotNull { routes.getOrNull(it.toInt())?.takeIf { r -> keepMode?.invoke(r.mode) ?: true }?.routeIdx }
                    .map { representative[it] ?: it }
                    .distinct()
            parts.map { RoutePolylineDto(Polyline(it, precision), color(p.colors.firstOrNull()), routeIdx) }
        }.distinctBy { it.polyline.points }
        .takeWhile { budget > 0 }
        .onEach { budget -= it.polyline.points.length }
        .take(MAX_POLYLINES)
        .toList()
}

/**
 * Display of an area: [clip] clips the route polylines (null: not clipped). [drawnOnly]: only the routes that one of the
 * polylines draws, see [MapClient.RoutesResponseBody.toAreaResult].
 */
private class AreaFrame(
    val kind: String,
    val title: String,
    val bbox: BoundingBox,
    val zoom: Double,
    val clip: BoundingBox?,
    val drawnOnly: Boolean = false,
)

/**
 * [keepMode] filters the stops (one of their modes), the routes and their polylines (their mode), null: all of them.
 * A stop without known modes is filtered out.
 */
private fun areaResult(
    frame: AreaFrame,
    stops: List<Place>,
    routes: List<RouteInfo>,
    polylines: List<RoutePolyline>,
    zoomFiltered: Boolean,
    keepMode: ((Mode) -> Boolean)? = null,
): AreaResult {
    val drawn = if (frame.drawnOnly) polylines.flatMapTo(HashSet()) { it.routeIndexes } else null
    val kept =
        routes.filterIndexed { i, route -> (drawn == null || i.toLong() in drawn) && keepMode?.invoke(route.mode) ?: true }
    val keptStops = if (keepMode == null) stops else stops.filter { it.modes?.any(keepMode) == true }
    val [routeDtos, representative] = groupRoutes(kept)
    return AreaResult(
        kind = frame.kind,
        title = frame.title,
        bbox = frame.bbox.toDto(),
        zoom = frame.zoom,
        stops = keptStops.sortedByDescending { it.importance ?: 0.0 }.take(MAX_STOPS).map { it.toDto() },
        routes = routeDtos.take(MAX_ROUTES),
        polylines = polylines(polylines, routes, representative, frame.clip, keepMode),
        totalStops = keptStops.size,
        totalRoutes = routeDtos.size,
        zoomFiltered = zoomFiltered,
    )
}

fun MapClient.RoutesResponseBody.toAreaResult(
    title: String,
    bbox: BoundingBox,
    zoom: Double,
    stops: List<Place>,
    modes: List<Mode>? = null,
): AreaResult =
    // MOTIS gives the routes whose bounding box meets the area, with the polylines of those that go through it: the RER A,
    // from Cergy to Boissy-Saint-Léger, in Versailles where it does not go, without any polyline there
    areaResult(
        AreaFrame("area", title, bbox, zoom, clip = bbox.expand(1.3), drawnOnly = true),
        stops,
        routes,
        polylines,
        zoomFiltered,
        routeModeFilter(modes),
    )

fun MapClient.RouteDetailsResponseBody.toAreaResult(title: String): AreaResult {
    val lats = stops.map { it.lat }
    val lons = stops.map { it.lon }
    val bbox =
        if (stops.isEmpty()) {
            BoundingBox(0.0, 0.0, 0.0, 0.0)
        } else {
            BoundingBox(lats.min(), lons.min(), lats.max(), lons.max())
        }
    return areaResult(AreaFrame("routeDetails", title, bbox, 0.0, clip = null), stops, routes, polylines, zoomFiltered)
}

/** Trains, without the metros. */
internal val TRAINS: Set<Mode> =
    setOf(Mode.RAIL, Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL, Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL, Mode.SUBURBAN)

/**
 * A real time departure of a train, not before its [scheduled] time: a train does not leave early, the feeds that say so
 * (Trenitalia) give the early arrival at the stop as its departure.
 */
private fun Instant?.notBefore(scheduled: Instant?, rail: Boolean): Instant? =
    if (rail && this != null && scheduled != null && this < scheduled) scheduled else this

/** Name of a stop, of its station for a stop of a [train] named only "Gare SNCF" (see [StationNames.stationName]). */
private fun Place.stopName(train: Boolean): String =
    (if (train && isGenericStationName(name)) StationNames.default.stationName(name, lat, lon) else null) ?: displayName(name, stopId)

/**
 * The vehicle ends at this stop, all its next stops cancelled: the TER 895858 Belfort - Lyon Perrache ending at Lyon
 * Part-Dieu, its stop at Perrache cancelled (December 2026). MOTIS gives the departure at Part-Dieu as boarding, not
 * cancelled: it is shown cancelled on the departures (the vehicle does not leave), it stays on the arrivals.
 */
private fun StopTime.endsHere(): Boolean = nextStops?.let { stops -> stops.isNotEmpty() && stops.all { it.cancelled == true } } == true

/** The time of this stop time, a minute at least from its scheduled one, is an expected one. */
private fun StopTime.isExpected(arriveBy: Boolean): Boolean {
    val expected = (if (arriveBy) place.arrival else place.departure) ?: return false
    val scheduled = (if (arriveBy) place.scheduledArrival else place.scheduledDeparture) ?: return false
    return !cancelled && !tripCancelled && (expected - scheduled).inWholeMinutes != 0L
}

/**
 * The number of a trip shown to the riders, from its trip short name: not an internal reference of the feed, e.g.
 * "REF~250426~181226~Itinéraire nominal complet" of the metro B of the TCL (Lyon), with a `~`, several `_`
 * ("BOUCLE_DE_LYS" of the N153 bus, not "RE_2 - 2229") or longer than [MAX_TRIP_NUMBER] characters. The numbers are short:
 * "6607", "POIN", "147238-147239", "RB51 (15540)".
 */
private fun tripNumber(tripShortName: String?): String? =
    tripShortName?.trim()?.takeIf { it.isNotEmpty() && '~' !in it && it.count { c -> c == '_' } < 2 && it.length <= MAX_TRIP_NUMBER }

private const val MAX_TRIP_NUMBER: Int = 20

/** [realTimeSource]: source of the real time when it is not MOTIS, see [org.litote.motis.mcp.realtime.RealtimeOverlay]. */
fun StopTime.toDto(arriveBy: Boolean, realTimeSource: String? = null): StopTimeDto {
    // the SNCF regional trains of some feeds have their number as headsign ("847459" for the train "C17")
    val numberAsHeadsign = tripShortName.isBlank() && headsign.isNotEmpty() && headsign.all(Char::isDigit)
    val rail = mode in TRAINS
    return StopTimeDto(
        time = (if (arriveBy) place.arrival else place.departure.notBefore(place.scheduledDeparture, rail))?.toString(),
        scheduledTime = (if (arriveBy) place.scheduledArrival else place.scheduledDeparture)?.toString(),
        // a time expected by a feed which does not say that it is in real time: the scheduled one would be shown
        realTime = realTime || isExpected(arriveBy),
        realTimeSource = realTimeSource,
        cancelled = cancelled || tripCancelled || (!arriveBy && endsHere()),
        mode = mode.label(),
        line = lineName(listOf(displayName, routeShortName), routeLongName) ?: "",
        headsign = displayHeadsign(if (numberAsHeadsign || isStopCode(headsign, agencyName)) tripTo.name else headsign.ifBlank { tripTo.name }, tripTo.name, tripTo.stopId),
        routeColor = color(routeColor),
        routeTextColor = color(routeTextColor),
        track = place.track ?: place.scheduledTrack,
        agency = displayAgency(agencyName),
        tripId = tripId,
        trainNumber = if (numberAsHeadsign) headsign else tripNumber(tripShortName),
        stops =
            if (arriveBy) {
                previousStops?.map {
                    val time = it.departure.notBefore(it.scheduledDeparture, rail) ?: it.scheduledDeparture
                    StopCallDto(it.stopName(rail), time?.toString(), it.scheduledDeparture?.toString())
                }
            } else {
                // a train ends at its announced destination (see untilHeadsign)
                nextStops
                    ?.let { stops -> if (rail) stops.untilHeadsign(headsign.ifBlank { tripTo.name }) { it.name } else stops }
                    ?.map { StopCallDto(it.stopName(rail), (it.arrival ?: it.scheduledArrival)?.toString(), it.scheduledArrival?.toString()) }
            },
        pendingAlerts =
            (if (arriveBy) place.arrival ?: place.scheduledArrival else place.departure ?: place.scheduledDeparture)
                ?.let { place.alerts.activeAlerts(it) }
                .orEmpty(),
    )
}

fun StopTimes.toDto(arriveBy: Boolean): DeparturesResult = body.toDto(arriveBy, realTimeSources)

fun TimetableClient.StoptimesResponseBody.toDto(arriveBy: Boolean, realTimeSources: Map<String, String> = emptyMap()): DeparturesResult =
    DeparturesResult(
        // a parent station may come without time zone (Bruxelles-Midi of the SNCB): the one of its stops
        stop = place.toDto().let { it.copy(tz = it.tz ?: stopTimes.firstNotNullOfOrNull { st -> st.place.tz }) },
        arriveBy = arriveBy,
        stopTimes = stopTimes.map { it.toDto(arriveBy, realTimeSources[it.tripId]) },
        nextPageCursor = nextPageCursor.ifBlank { null },
        previousPageCursor = previousPageCursor.ifBlank { null },
    )

fun Leg.toDto(): LegDto {
    val train = mode in TRAINS
    // the SNCF regional trains of some feeds have their number as headsign (see StopTime.toDto)
    val numberAsHeadsign = tripShortName.isNullOrBlank() && headsign.orEmpty().let { it.isNotEmpty() && it.all(Char::isDigit) }
    val coded = isStopCode(headsign.orEmpty(), agencyName.orEmpty())
    val start = if (train && startTime < scheduledStartTime) scheduledStartTime else startTime
    val headsign = ((if (numberAsHeadsign || coded) null else headsign?.ifBlank { null }) ?: tripTo?.name.takeIf { tripId != null })
        ?.let { displayHeadsign(it, tripTo?.name, tripTo?.stopId) }
    return LegDto(
        mode = mode.label(),
        from = from.toDto(train),
        to = to.toDto(train),
        startTime = start.toString(),
        endTime = endTime.toString(),
        scheduledStartTime = scheduledStartTime.toString(),
        scheduledEndTime = scheduledEndTime.toString(),
        durationSeconds = if (start == startTime) duration else (endTime - start).inWholeSeconds,
        realTime = realTime,
        distanceMeters = distance,
        line = lineName(listOf(displayName, routeShortName), routeLongName),
        headsign = headsign,
        terminus = tripTo?.name?.takeIf { tripId != null }?.let(::displayName)?.takeIf { it != headsign },
        routeColor = color(routeColor),
        routeTextColor = color(routeTextColor),
        agency = agencyName?.let(::displayAgency),
        tripId = tripId,
        trainNumber = if (numberAsHeadsign) this.headsign else tripNumber(tripShortName),
        intermediateStops = intermediateStops?.map { it.toDto(train) },
        polyline = legGeometry.toDto(),
        // the alerts of the line or trip, and of the stops where the vehicle is boarded and left
        pendingAlerts = (alerts.orEmpty() + from.alerts.orEmpty() + to.alerts.orEmpty()).activeAlerts(startTime, endTime),
    )
}

fun Itinerary.toDto(): ItineraryDto =
    ItineraryDto(
        startTime = startTime.toString(),
        endTime = endTime.toString(),
        durationSeconds = duration,
        transfers = transfers,
        legs = legs.map { it.toDto() },
    )

fun RoutingClient.PlanResponseBody.toDto(): JourneyResult =
    JourneyResult(
        from = from.toDto(),
        to = to.toDto(),
        // by departure: MOTIS gives a journey starting by a bus to a train after the one starting by this train
        itineraries = itineraries.sortedBy { it.startTime }.map { it.toDto() },
        direct = direct.map { it.toDto() },
        nextPageCursor = nextPageCursor.ifBlank { null },
        previousPageCursor = previousPageCursor.ifBlank { null },
    )

/**
 * Names the ends of the journey sent as coordinates (MOTIS names them `START` and `END`): [fromName] and [toName] are
 * the names of the places asked, null to keep the MOTIS names. [fromArea] and [toArea] are the areas of the places
 * asked, given to the ends of the journey.
 */
fun JourneyResult.withEndNames(
    fromName: String?,
    toName: String?,
    fromArea: String? = null,
    toArea: String? = null,
): JourneyResult {
    fun PlaceDto.named(name: String?) = if (name != null && stopId == null) copy(name = name) else this
    fun ItineraryDto.named() =
        copy(
            legs =
                legs.mapIndexed { i, leg ->
                    leg.copy(
                        from = if (i == 0) leg.from.named(fromName) else leg.from,
                        to = if (i == legs.lastIndex) leg.to.named(toName) else leg.to,
                    )
                },
        )
    return copy(
        from = from.named(fromName).copy(area = fromArea),
        to = to.named(toName).copy(area = toArea),
        itineraries = itineraries.map { it.named() },
        direct = direct.map { it.named() },
    )
}

fun Reachable.toDto(origin: PlaceDto, maxTravelTimeMinutes: Int): ReachabilityResult {
    val reachable = all.orEmpty().filter { it.place != null }.sortedBy { it.duration ?: Long.MAX_VALUE }
    return ReachabilityResult(
        origin = one?.toDto() ?: origin,
        maxTravelTimeMinutes = maxTravelTimeMinutes,
        places =
            reachable.sampled(MAX_REACHABLE).map {
                val place = requireNotNull(it.place)
                ReachablePlaceDto(place.stopId?.let { displayName(place.name, it) } ?: place.name, place.lat, place.lon, place.stopId, it.duration, it.k?.let { k -> k - 1 })
            },
        totalPlaces = reachable.size,
    )
}

/** Approximate distance in km (equirectangular): ranks the points of an area. */
fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val x = (lon2 - lon1) * kotlin.math.cos(Math.toRadians((lat1 + lat2) / 2))
    val y = lat2 - lat1
    return kotlin.math.sqrt(x * x + y * y) * KM_PER_DEGREE
}

/** Distance within which two places of the same name and category are one (the ticket machines of a station). */
private const val SAME_PLACE_KM: Double = 0.1

/**
 * The matches without the places (not the stops) repeating a better one: same name, type and category, within
 * [SAME_PLACE_KM] — OpenStreetMap maps each ticket machine or guidepost "Gare de Grenoble" of a station on its own.
 */
fun List<Match>.withoutDuplicatePlaces(): List<Match> =
    fold(mutableListOf()) { kept, match ->
        val duplicate =
            match.type != LocationType.STOP &&
                kept.any {
                    it.type == match.type && it.category == match.category && it.name == match.name &&
                        distanceKm(it.lat, it.lon, match.lat, match.lon) <= SAME_PLACE_KM
                }
        if (!duplicate) kept += match
        kept
    }

/** "lat,lon" of a place in the texts, to 7 decimals (1 cm): the doubles of MOTIS print as 48.880959999999995. */
fun latLon(lat: Double, lon: Double): String = "${decimal(lat)},${decimal(lon)}"

private fun decimal(value: Double): String =
    java.math.BigDecimal.valueOf(value).setScale(7, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/**
 * Station names that are internal ids or notes of the provider, not names: the parking spots of Dott ("id_47388") and
 * of Lime ("updated", "Audit Feb 26", "August 1.9k missing pins", "feb' 4 routific 2", "name 12"...) in Paris.
 */
private val RAW_STATION_NAMES: List<Regex> =
    listOf("^id_", "^updated$", "^(new |add )?name \\d+$", "^pp[ _]", "^like scooters").map { Regex(it, RegexOption.IGNORE_CASE) }

/** Words of the internal notes of Lime used as station names, anywhere in the name. */
private val RAW_STATION_NAME_WORDS: List<String> =
    listOf("audit", "routific", "automated report", "missing pins", "merged lat", "settings update", "emilia", "suggested adds")

/** The station name [name] is an internal id or note of the provider (see [RAW_STATION_NAMES]). */
internal fun isRawStationName(name: String): Boolean =
    RAW_STATION_NAMES.any { it.containsMatchIn(name) } || RAW_STATION_NAME_WORDS.any { name.contains(it, ignoreCase = true) }

/** Tag of the internal category of a parking spot before its address, in the names of Lime: "*MAIRIE* - 4 RUE BALARD". */
private val STATION_NAME_TAG: Regex = Regex("^\\*[^*]+\\*\\s*-\\s*")

/**
 * With [dropEmptyProviders], the providers without station nor vehicle in the area are dropped: MOTIS returns some
 * whose declared service area is wrong (e.g. a provider of Konstanz in Paris).
 */
fun MapClient.RentalsResponseBody.toDto(title: String, bbox: BoundingBox?, dropEmptyProviders: Boolean = false): RentalsResult {
    val [areaStations, stations] = stations.partition { it.numVehiclesAvailable > AREA_STATION_MIN_VEHICLES }
    val byDistance: (Double, Double) -> Double = { lat, lon -> bbox?.let { distanceKm(it.centerLat, it.centerLon, lat, lon) } ?: 0.0 }
    // the vehicles in the street: those at a station shown are counted there (not those of an area-wide virtual station)
    val stationIds = stations.map { it.providerId to it.id }.toSet()
    val docked =
        atStations(
            vehicles.map { RentalPoint(it.providerId, it.lat, it.lon) },
            stations.map { RentalPoint(it.providerId, it.lat, it.lon, it.numVehiclesAvailable.toInt()) },
        )
    val vehicles =
        vehicles
            .filterIndexed { i, vehicle -> !docked[i] && (vehicle.providerId to vehicle.stationId) !in stationIds }
            .sortedBy { byDistance(it.lat, it.lon) }
    return RentalsResult(
        title = title,
        bbox = bbox?.toDto(),
        providers =
            providers.map { p ->
                RentalProviderDto(
                    id = p.id,
                    // some feeds end it with a space ("Citiz En Autopartage Métropole de Lyon ")
                    name = p.name.trim(),
                    groupId = p.groupId,
                    operator = p.`operator`?.trim()?.ifBlank { null },
                    url = p.url?.ifBlank { null },
                    color = color(p.color),
                    formFactors = p.formFactors.map { it.serialName() },
                    stations = stations.count { it.providerId == p.id },
                    vehicles = vehicles.count { it.providerId == p.id },
                    stationVehicles = stations.filter { it.providerId == p.id }.sumOf { it.numVehiclesAvailable },
                    areaVehicles = areaStations.filter { it.providerId == p.id }.sumOf { it.numVehiclesAvailable },
                )
            }.filter { !dropEmptyProviders || it.stations > 0 || it.vehicles > 0 || it.areaVehicles > 0 },
        stations =
            stations.sortedBy { byDistance(it.lat, it.lon) }.take(MAX_POINTS).map { s ->
                RentalStationDto(
                    id = s.id,
                    name = s.name.replace(STATION_NAME_TAG, "").trim(),
                    lat = s.lat,
                    lon = s.lon,
                    providerId = s.providerId,
                    address = s.address?.trim()?.ifBlank { null },
                    unnamed = isRawStationName(s.name.trim()),
                    vehiclesAvailable = s.numVehiclesAvailable,
                    docksAvailable = s.vehicleDocksAvailable.values.takeIf { it.isNotEmpty() }?.sum(),
                    distanceKm = bbox?.let { distanceKm(it.centerLat, it.centerLon, s.lat, s.lon) },
                    formFactors = s.formFactors.map { it.serialName() },
                    isRenting = s.isRenting,
                )
            },
        vehicles =
            vehicles.take(MAX_POINTS).map { v ->
                RentalVehicleDto(
                    id = v.id,
                    lat = v.lat,
                    lon = v.lon,
                    providerId = v.providerId,
                    formFactor = v.formFactor.serialName(),
                    propulsion = v.propulsionType.serialName(),
                    available = !v.isDisabled && !v.isReserved,
                )
            },
        totalStations = stations.size,
        totalVehicles = vehicles.size,
    )
}

/** Legs in a vehicle (with a trip), not walked or ridden. */
fun ItineraryDto.transitLegs(): List<LegDto> = legs.filter { it.tripId != null }

/** Fills the stops of the itinerary from its legs: boarding, transfers, alighting (null without transit). */
fun ItineraryDto.withStops(): ItineraryDto {
    val transit = transitLegs()
    if (transit.isEmpty()) return copy(departure = null, arrival = null, transferStops = null)
    val first = transit.first()
    val last = transit.last()
    return copy(
        departure = ItineraryStop(first.from.name, first.from.stopId, first.startTime, localTime(first.startTime, first.from.tz), first.from.track),
        arrival = ItineraryStop(last.to.name, last.to.stopId, last.endTime, localTime(last.endTime, last.to.tz), last.to.track),
        transferStops = transit.dropLast(1).map { it.to.name }.ifEmpty { null },
    )
}

/** Fills the stops of the itineraries (see [ItineraryDto.withStops]). */
fun JourneyResult.withStops(): JourneyResult = copy(itineraries = itineraries.map { it.withStops() }, direct = direct.map { it.withStops() })

/** The ISO instant [iso] in the time zone [tz], ISO-8601 with its offset; null when [tz] is unknown or invalid. */
fun localTime(iso: String, tz: String?): String? =
    tz?.let {
        runCatching {
            java.time.Instant.parse(iso).atZone(java.time.ZoneId.of(it)).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }.getOrNull()
    }
