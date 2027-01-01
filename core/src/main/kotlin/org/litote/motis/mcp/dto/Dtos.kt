package org.litote.motis.mcp.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

// Compact DTOs sent as `structuredContent`: they are read by the views and by the model,
// so they only keep the fields useful to display or reason about the data.
// Every result carries a `kind` used by the views to select the rendering.

@Serializable
data class Coordinates(val lat: Double, val lon: Double)

/**
 * Service alert (disruption, works, closed elevator...) active during a leg or at a stop time, as plain text. [effect]
 * and [cause] are the GTFS-RT values (e.g. `NO_SERVICE`, `STRIKE`), null when unknown; [end] is the end of its impact,
 * null when open or unknown. [linkText]: the text of its [url] ending its description in the feed ("veuillez cliquer
 * sur :" then "panne de train"), cut from the description; null for a link to tell as "more information".
 */
@Serializable
data class AlertDto(
    val header: String,
    val description: String? = null,
    val url: String? = null,
    val effect: String? = null,
    val cause: String? = null,
    val end: String? = null,
    val linkText: String? = null,
)

@Serializable
data class Bbox(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double)

/** Encoded polyline (Google format) with its [precision] (5 or 6 decimals). */
@Serializable
data class Polyline(val points: String, val precision: Int = 6) {
    /** The polyline without the points closer than [toleranceMeters] to the simplified line. */
    fun simplified(toleranceMeters: Double = PolylineCodec.MAP_TOLERANCE_METERS): Polyline =
        if (points.isEmpty()) {
            this
        } else {
            copy(points = PolylineCodec.encode(PolylineCodec.simplify(PolylineCodec.decode(points, precision), toleranceMeters), precision))
        }
}

@Serializable
data class PlaceDto(
    val name: String,
    val lat: Double,
    val lon: Double,
    val stopId: String? = null,
    val modes: List<String>? = null,
    val track: String? = null,
    val arrival: String? = null,
    val departure: String? = null,
    val scheduledArrival: String? = null,
    val scheduledDeparture: String? = null,
    val cancelled: Boolean? = null,
    val tz: String? = null,
    /** City or region of a place asked by name (ends of a journey, center of an area). */
    val area: String? = null,
    /**
     * Country of the railway station of a departures board (ISO 3166-1 alpha-2, e.g. "NL"), which chooses its board in
     * the view: the time zone of a stop may be the one of a foreign operator (Amsterdam Centraal in Europe/Brussels).
     */
    val country: String? = null,
)

// --- search_places ---

@Serializable
data class PlaceMatchDto(
    val id: String,
    val name: String,
    val type: String,
    val lat: Double,
    val lon: Double,
    val area: String? = null,
    val modes: List<String>? = null,
)

@Serializable
data class SearchResult(val kind: String = "search", val query: String, val matches: List<PlaceMatchDto>)

// --- server_info ---

@Serializable
data class ServerInfoResult(
    val kind: String = "serverInfo",
    val baseUrl: String,
    val motisVersion: String,
    val realTime: Boolean?,
    val gbfs: Boolean?,
    val hasElevation: Boolean,
    val hasStreetRouting: Boolean,
    val maxOneToAllTravelTimeMinutes: Double,
    val initialView: Coordinates,
    val initialZoom: Double,
)

// --- data_sources ---

/** Where the data of the tools comes from: the sources of the server and, for an [area], its feeds and operators. */
@Serializable
data class DataSourcesResult(
    val kind: String = "dataSources",
    val area: String? = null,
    val sources: List<DataSourceDto>,
    /** Feeds of the stops of the area, the ones with the most stops first. */
    val feeds: List<FeedDto> = emptyList(),
    /** Operators of the departures of a main stop of each feed (a sample, not all the operators of the area). */
    val operators: List<OperatorDto> = emptyList(),
    val rentalProviders: List<SourceProviderDto> = emptyList(),
)

@Serializable
data class DataSourceDto(val name: String, val role: String, val url: String? = null, val license: String? = null)

/** Feed of a MOTIS dataset, named by the prefix of its ids (e.g. `fr-lyon-tcl` on Transitous). */
@Serializable
data class FeedDto(val id: String, val stops: Int, val modes: List<String>)

@Serializable
data class OperatorDto(val name: String, val url: String? = null, val feed: String? = null)

@Serializable
data class SourceProviderDto(val name: String, val operator: String? = null, val url: String? = null)

// --- explore_area / route_details ---

@Serializable
data class RouteDto(
    val routeIdx: Long,
    val mode: String,
    val names: List<String>,
    val color: String? = null,
    val textColor: String? = null,
    val numStops: Long,
    /** Number of MOTIS routes (stop sequences) grouped in this line. */
    val variants: Int = 1,
    /** Brand or pictogram of the line (see [withTrains]). */
    val train: TrainDto? = null,
)

@Serializable
data class RoutePolylineDto(val polyline: Polyline, val color: String? = null, val routeIdx: List<Long>)

@Serializable
data class AreaResult(
    val kind: String,
    val title: String,
    val bbox: Bbox,
    val zoom: Double,
    val stops: List<PlaceDto>,
    val routes: List<RouteDto>,
    val polylines: List<RoutePolylineDto>,
    val totalStops: Int,
    val totalRoutes: Int,
    val zoomFiltered: Boolean = false,
)

// --- reachability ---

@Serializable
data class ReachablePlaceDto(
    val name: String,
    val lat: Double,
    val lon: Double,
    val stopId: String? = null,
    val durationMinutes: Long? = null,
    val transfers: Long? = null,
)

@Serializable
data class ReachabilityResult(
    val kind: String = "reachability",
    val origin: PlaceDto,
    val maxTravelTimeMinutes: Int,
    val places: List<ReachablePlaceDto>,
    val totalPlaces: Int,
)

// --- departures / trip_details ---

@Serializable
data class StopTimeDto(
    val time: String?,
    val scheduledTime: String?,
    val realTime: Boolean,
    val cancelled: Boolean,
    val mode: String,
    val line: String,
    val headsign: String,
    /** Source of the real time when it is not MOTIS (feed without real time in MOTIS), e.g. "SNCF GTFS-RT". */
    val realTimeSource: String? = null,
    val routeColor: String? = null,
    val routeTextColor: String? = null,
    val track: String? = null,
    val agency: String,
    val tripId: String,
    /** Train number or mission code (GTFS trip_short_name). */
    val trainNumber: String? = null,
    /** Trip of the same train in another feed that gives its real time (see [distinctTrains]), for trip_details. */
    val realTimeTripId: String? = null,
    /** Next stops of the trip for a departure, previous stops for an arrival (in the order of the trip). */
    val stops: List<StopCallDto>? = null,
    /** Indexes of the alerts of the stop time in the alerts of the result (see [DeparturesResult.withAlerts]). */
    val alerts: List<Int>? = null,
    /** Alerts of the stop time, until they are put in the table of the result. */
    @Transient val pendingAlerts: List<AlertDto> = emptyList(),
    /** Brand, number, logo, pictogram and mission code of the train (see [withTrains]). */
    val train: TrainDto? = null,
)

/** Stop of a trip on a departures board: its name and the time the trip passes there. */
@Serializable
data class StopCallDto(
    val name: String,
    val time: String? = null,
    /** Scheduled time, to match the stop with the same stop of the train in another feed (see [distinctTrains]). */
    @Transient val scheduledTime: String? = null,
)

@Serializable
data class DeparturesResult(
    val kind: String = "departures",
    val stop: PlaceDto,
    val arriveBy: Boolean,
    val stopTimes: List<StopTimeDto>,
    val nextPageCursor: String? = null,
    val previousPageCursor: String? = null,
    /** Lines of the station of the stop (stops within [STATION_RADIUS]), on the first page of a railway station. */
    val stationLines: List<StationLineDto>? = null,
    /** Alerts of the stop times, referenced by their index. */
    val alerts: List<AlertDto>? = null,
    /**
     * Board of the station like the ones of its country (sncf, db, rfi, adif, sncb, nationalRail, sbb, ns), for a
     * railway station of one of them (see [withTrains]).
     */
    val board: String? = null,
    /**
     * Destinations (origins of arrivals) and lines of the stop times read when none matched the requested lines or
     * 'via': what the request could have asked instead (a name misspelled, a line of another stop).
     */
    val unmatched: UnmatchedDto? = null,
    /** The board of the first tab of a railway station, which its view opens on: for the views only ([DEPARTURES_VIEW_FIELDS]). */
    val firstTab: TabBoard? = null,
)

/** Fields of a [DeparturesResult] for the views only, not given to the model. */
val DEPARTURES_VIEW_FIELDS: Set<String> = setOf("firstTab")

/**
 * The [board] of a tab of a railway station, as given by the departures tool called with its [modes] and [lines] (and
 * station true): the view shows it without calling the tool.
 */
@Serializable
data class TabBoard(
    val modes: List<String>,
    val lines: List<String>? = null,
    /** When it was loaded: a host shows again the result of an old conversation, whose view asks the board of now. */
    val loadedAt: String,
    val board: DeparturesResult,
)

/** Destinations (origins of arrivals) and lines of the stop times read, when none matched the request. */
@Serializable
data class UnmatchedDto(val directions: List<String>, val lines: List<String>)

/** Line with departures at a station: train brand ("TGV INOUI") for the long-distance trains. */
@Serializable
data class StationLineDto(
    val mode: String,
    val line: String,
    val agency: String,
    val routeColor: String? = null,
    val routeTextColor: String? = null,
    /** Pictogram of the line (see [withTrains]). */
    val train: TrainDto? = null,
)

@Serializable
data class LegDto(
    val mode: String,
    val from: PlaceDto,
    val to: PlaceDto,
    val startTime: String,
    val endTime: String,
    val scheduledStartTime: String,
    val scheduledEndTime: String,
    val durationSeconds: Long,
    val realTime: Boolean,
    val distanceMeters: Double? = null,
    val line: String? = null,
    val headsign: String? = null,
    /**
     * Last stop of the trip, when the [headsign] is not its name: the mission code of an Île-de-France RER or Transilien
     * train ("JUJU"), shown by the views in place of the train number, the train going to this stop.
     */
    val terminus: String? = null,
    val routeColor: String? = null,
    val routeTextColor: String? = null,
    val agency: String? = null,
    val tripId: String? = null,
    /** Train number or mission code (GTFS trip_short_name). */
    val trainNumber: String? = null,
    val intermediateStops: List<PlaceDto>? = null,
    /**
     * Path of the leg: not in the structured content (the hosts may give it to the model, where it would take most of
     * the room), sent to the views in the `_meta` of the result instead (see [LegPolylines]).
     */
    @Transient val polyline: Polyline = Polyline(""),
    /** Indexes of the alerts of the leg (its line or trip, its ends) in the alerts of the result. */
    val alerts: List<Int>? = null,
    /** Alerts of the leg, until they are put in the table of the result. */
    @Transient val pendingAlerts: List<AlertDto> = emptyList(),
    /** Brand, number, logo, pictogram and mission code of the train (see [withTrains]). */
    val train: TrainDto? = null,
)

@Serializable
data class ItineraryDto(
    val startTime: String,
    val endTime: String,
    val durationSeconds: Long,
    val transfers: Long,
    val legs: List<LegDto>,
    /**
     * Stop where the first vehicle is boarded, [arrival] where the last one is left, [transferStops] where the vehicles
     * are changed (see [withStops]): the itineraries between two cities do not all leave from the same station. Null
     * without transit.
     */
    val departure: ItineraryStop? = null,
    val arrival: ItineraryStop? = null,
    val transferStops: List<String>? = null,
)

/**
 * Stop where an itinerary boards its first vehicle, or leaves its last one, at [time] (real time when known, UTC) and
 * [localTime] (the same, ISO-8601 with the offset of the stop, e.g. `2026-11-09T06:32:00+01:00`; null without time zone).
 */
@Serializable
data class ItineraryStop(
    val name: String,
    val stopId: String? = null,
    val time: String,
    val localTime: String? = null,
    val track: String? = null,
)

@Serializable
data class TripResult(
    val kind: String = "trip",
    val tripId: String,
    val itinerary: ItineraryDto,
    /** Alerts of the legs, referenced by their index. */
    val alerts: List<AlertDto>? = null,
    /** The trip asked by its train number at a stop: the other trains of this number there (see [OtherTrainDto]). */
    val otherTrains: List<OtherTrainDto>? = null,
    /**
     * The trip asked by its train number at a stop: the index of this stop among the stops of its legs (their first,
     * intermediate and last stops, in order).
     */
    val atStop: Int? = null,
    /** The trip asked by its train number at a stop: the same train in another data source, which gives its real time. */
    val realTimeTripId: String? = null,
) {
    fun legPolylines(): LegPolylines = LegPolylines(itinerary = itinerary.legPolylines())
}

/**
 * A train of the same number as the trip asked by its number at a stop, but another one (another operator or
 * destination): its trip, its scheduled [time] at the stop, its line, headsign and agency.
 */
@Serializable
data class OtherTrainDto(val tripId: String, val time: String?, val line: String, val headsign: String, val agency: String)

/**
 * Paths of the legs of a result, sent in its `_meta` ([LEG_POLYLINES_META]) for the views only: the views put them back
 * in the legs of the structured content. Same shape as the result: [itineraries] and [direct] by itinerary then leg,
 * [itinerary] by leg (trip_details). Simplified to what a map shows (see [PolylineCodec.simplify]).
 */
@Serializable
data class LegPolylines(
    val itineraries: List<List<Polyline>>? = null,
    val direct: List<List<Polyline>>? = null,
    val itinerary: List<Polyline>? = null,
)

/** Key of the [LegPolylines] in the `_meta` of a result. */
const val LEG_POLYLINES_META: String = "legPolylines"

private fun ItineraryDto.legPolylines(): List<Polyline> = legs.map { it.polyline.simplified() }

// --- plan_journey ---

@Serializable
data class JourneyResult(
    val kind: String = "journey",
    val from: PlaceDto,
    val to: PlaceDto,
    val itineraries: List<ItineraryDto>,
    val direct: List<ItineraryDto>,
    val nextPageCursor: String? = null,
    val previousPageCursor: String? = null,
    /** Alerts of the legs, referenced by their index. */
    val alerts: List<AlertDto>? = null,
    /** Maximum walk (or bike ride) to the first stop and from the last one used by the search, in minutes. */
    val maxWalkMinutes: Int? = null,
) {
    fun legPolylines(): LegPolylines =
        LegPolylines(itineraries = itineraries.map { it.legPolylines() }, direct = direct.map { it.legPolylines() })
}

// --- rentals ---

@Serializable
data class RentalProviderDto(
    val id: String,
    val name: String,
    val groupId: String,
    val operator: String? = null,
    val url: String? = null,
    val color: String? = null,
    val formFactors: List<String>,
    /** Stations in the area: docking stations, or parking spots of free-floating operators. */
    val stations: Int,
    /** Free-floating vehicles in the area. */
    val vehicles: Int,
    /** Vehicles available at the stations of the area (all of them, not only the closest returned). */
    val stationVehicles: Long = 0,
    /** Vehicles reported by area-wide virtual stations, not located (see AREA_STATION_MIN_VEHICLES). */
    val areaVehicles: Long = 0,
)

@Serializable
data class RentalStationDto(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val providerId: String,
    /** Address of the station, when the provider reports one. */
    val address: String? = null,
    /** The name is an internal id or note of the provider ("id_47388", "updated", "Audit Feb 26"), not to be shown. */
    val unnamed: Boolean = false,
    val vehiclesAvailable: Long,
    /** Free docks, when the provider reports them. */
    val docksAvailable: Long? = null,
    val formFactors: List<String>,
    val isRenting: Boolean,
    /** Distance to the center of the area, in km. */
    val distanceKm: Double? = null,
)

@Serializable
data class RentalVehicleDto(
    val id: String,
    val lat: Double,
    val lon: Double,
    val providerId: String,
    val formFactor: String,
    val propulsion: String,
    val available: Boolean,
)

@Serializable
data class RentalsResult(
    val kind: String = "rentals",
    val title: String,
    val bbox: Bbox?,
    val providers: List<RentalProviderDto>,
    val stations: List<RentalStationDto>,
    val vehicles: List<RentalVehicleDto>,
    val totalStations: Int,
    val totalVehicles: Int,
)
