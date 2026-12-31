package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KLogger
import kotlin.time.Clock
import org.litote.motis.mcp.cache.DataUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cache.SHARED_CACHE_SCOPE
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cache.SharedTier
import kotlin.time.Duration.Companion.days
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.litote.motis.client.client.Client
import org.litote.motis.client.client.ClientConfiguration
import org.litote.motis.client.client.GeocodeClient
import org.litote.motis.client.client.MapClient
import org.litote.motis.client.client.OperationResponse
import org.litote.motis.client.client.OperationResponseFailure
import org.litote.motis.client.client.OperationResponseSuccess
import org.litote.motis.client.client.OperationResponseUnknownFailure
import org.litote.motis.client.client.RoutingClient
import org.litote.motis.client.client.TimetableClient
import org.litote.motis.client.model.EncodedPolyline
import org.litote.motis.client.model.HealthResponse
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Error as MotisError
import org.litote.motis.client.model.LocationType
import org.litote.motis.client.model.Match
import org.litote.motis.client.model.Mode
import org.litote.motis.client.model.PedestrianProfile
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.Reachable
import org.litote.motis.client.model.RouteInfo
import org.litote.motis.client.model.StopTime
import org.litote.motis.mcp.dto.CityAddress
import org.litote.motis.mcp.dto.CodedStation
import org.litote.motis.mcp.dto.LOOKS_LIKE
import org.litote.motis.mcp.dto.LegGeometry
import org.litote.motis.mcp.dto.LineShape
import org.litote.motis.mcp.dto.PlaceMatchDto
import org.litote.motis.mcp.dto.STATION_LANGUAGES
import org.litote.motis.mcp.dto.STATION_RADIUS
import org.litote.motis.mcp.dto.STATION_WORDS
import org.litote.motis.mcp.dto.ShapeRepair
import org.litote.motis.mcp.dto.StationCodes
import org.litote.motis.mcp.dto.StationLineDto
import org.litote.motis.mcp.dto.StationNames
import org.litote.motis.mcp.dto.TimeZones
import org.litote.motis.mcp.dto.WITH_ALL_WORDS
import org.litote.motis.mcp.dto.areaName
import org.litote.motis.mcp.dto.cityAddress
import org.litote.motis.mcp.dto.countryName
import org.litote.motis.mcp.dto.cityName
import org.litote.motis.mcp.dto.displayName
import org.litote.motis.mcp.dto.distanceKm
import org.litote.motis.mcp.dto.endingAtHeadsigns
import org.litote.motis.mcp.dto.hasEndsNamedAlike
import org.litote.motis.mcp.dto.hasMunicipality
import org.litote.motis.mcp.dto.hasNonLatinLetters
import org.litote.motis.mcp.dto.hasStraightShape
import org.litote.motis.mcp.dto.isIn
import org.litote.motis.mcp.dto.isInDistrictOf
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.latinFallback
import org.litote.motis.mcp.dto.names
import org.litote.motis.mcp.dto.nearestCitiesFirst
import org.litote.motis.mcp.dto.normalizeName
import org.litote.motis.mcp.dto.placeRank
import org.litote.motis.mcp.dto.rankedFor
import org.litote.motis.mcp.dto.regionalAreaName
import org.litote.motis.mcp.dto.romanized
import org.litote.motis.mcp.dto.searchWords
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.dto.untilDestination
import org.litote.motis.mcp.dto.withBorrowedShape
import org.litote.motis.mcp.dto.withCitiesOfEnds
import org.litote.motis.mcp.dto.withRepairedShapes
import org.litote.motis.mcp.dto.withoutDuplicatePlaces
import org.litote.motis.mcp.realtime.AlertSource
import org.litote.motis.mcp.realtime.RealtimeOverlay
import org.litote.motis.mcp.realtime.sncf.SncfTrains
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.round
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/** What a [MotisToolException] is about: the HTTP status of the callers in the process (the images). */
enum class ToolErrorKind {
    /** An argument of the call (400). */
    INVALID,

    /** A place or a stop that does not exist (404). */
    NOT_FOUND,

    /** MOTIS unreachable, overloaded or rate limited: the call may work again soon (503). */
    UNAVAILABLE,

    /** Another error of MOTIS (502). */
    UPSTREAM,
}

/** Error reported by the MOTIS API, or invalid user input: returned to the caller as a tool error. */
open class MotisToolException(message: String, val kind: ToolErrorKind = ToolErrorKind.INVALID) : RuntimeException(message)

/**
 * MOTIS unreachable, overloaded or rate limited ([ToolErrorKind.UNAVAILABLE]): [retryAfterSeconds] when known (the calls
 * paused by [UpstreamGuard]), [server] the name shown to the user (Transitous for its API).
 */
class MotisUnavailableException(message: String, val server: String, val retryAfterSeconds: Long? = null) :
    MotisToolException(message, ToolErrorKind.UNAVAILABLE)

/**
 * A candidate of an [AmbiguousPlaceException]: [text], its name and area, to show; [place], its name at its position
 * (`name@lat,lon`), to give instead of the ambiguous one, the geocoder not always finding it again by its [text]
 * (`Lyon, Auvergne-Rhône-Alpes`: Lyon as the area, the region as the name).
 */
data class PlaceCandidate(val name: String, val area: String?, val text: String, val place: String, val isStop: Boolean = false)

/** The place given in [argument] ([input]) has several [candidates]. */
class AmbiguousPlaceException(message: String, val input: String, val argument: String, val candidates: List<PlaceCandidate>) :
    MotisToolException(message)

/** No place found for [input], the value of [argument]. */
class PlaceNotFoundException(val input: String, val argument: String) : MotisToolException("No place found for \"$input\"", ToolErrorKind.NOT_FOUND)

/** A time before or after the timetables loaded by MOTIS, with its [message], which gives their period. */
class OutsideTimetableException(message: String) : MotisToolException(message, ToolErrorKind.INVALID)

/** Id of an address or point of interest of the geocoder (OpenStreetMap), e.g. `node/26692491`: no lookup in MOTIS. */
private val GEOCODER_ID: Regex = Regex("""(node|way|relation)/\d+""")

/** [stopId] has a known feed prefix but MOTIS does not know the stop (an id made up or out of date). */
class UnknownStopException(val stopId: String) :
    MotisToolException(
        "Unknown stop id \"$stopId\": get a valid one from search_places or explore_area, or give the stop name in 'stop'.",
        ToolErrorKind.NOT_FOUND,
    )

/** Radius of the area around a stop searched for the shapes of its lines, in km. */
private const val NEARBY_SHAPES_RADIUS_KM: Double = 0.3

/**
 * Points of the shapes kept by [MotisGateway] (8 bytes each, see [LineShape]): 64 MB, 15 to 30 large stations on rails
 * (300,000 to 600,000 points each), about 10% of the heap of a Lambda of 1024 MB (lambda/build.gradle.kts).
 */
private const val NEARBY_SHAPES_MAX_POINTS: Long = 8_000_000L

/** Length of a degree of latitude, in km. */
internal const val KM_PER_DEGREE: Double = 111.32

/** Geographic bounding box. MOTIS expects `min` = south-west corner and `max` = north-east corner. */
data class BoundingBox(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double) {
    val min: String get() = latLon(minLat, minLon)
    val max: String get() = latLon(maxLat, maxLon)
    val centerLat: Double get() = (minLat + maxLat) / 2
    val centerLon: Double get() = (minLon + maxLon) / 2

    /** Half of the largest side, in km: the radius of the area. */
    val radiusKm: Double
        get() = maxOf(maxLat - minLat, (maxLon - minLon) * cos(Math.toRadians(centerLat))) * KM_PER_DEGREE / 2

    /** Same center, sides multiplied by [factor]. */
    fun expand(factor: Double): BoundingBox {
        val dLat = (maxLat - minLat) * (factor - 1) / 2
        val dLon = (maxLon - minLon) * (factor - 1) / 2
        return BoundingBox(minLat - dLat, minLon - dLon, maxLat + dLat, maxLon + dLon)
    }

    companion object {
        fun around(lat: Double, lon: Double, radiusKm: Double): BoundingBox {
            val dLat = radiusKm / KM_PER_DEGREE
            val dLon = radiusKm / (KM_PER_DEGREE * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
            return BoundingBox(lat - dLat, lon - dLon, lat + dLat, lon + dLon)
        }

        /** Approximate web map zoom level showing a [radiusKm] radius. */
        fun zoomFor(radiusKm: Double): Double = (14 - log2(radiusKm.coerceAtLeast(0.1))).coerceIn(4.0, 18.0)
    }
}

/**
 * A place resolved from user input.
 *
 * @property id value accepted by MOTIS routing parameters: a stop id or `lat,lon`
 * @property area city, country or region of a geocoded place, null when unknown
 * @property country country of a geocoded place, null when unknown
 * @property tz time zone of the place, null when unknown (coordinates): see [MotisGateway.timeZone]
 */
data class ResolvedPlace(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val isStop: Boolean,
    val area: String? = null,
    val country: String? = null,
    val tz: String? = null,
    /** A city, town or village asked by its name: its journeys start or end at its long-distance stations. */
    val isCity: Boolean = false,
) {
    /** Name with its area when the name does not tell it, e.g. `Saint Michel (Bordeaux)`. */
    val label: String get() = name + (area?.takeUnless { name.contains(it, ignoreCase = true) }?.let { " ($it)" } ?: "")

    /** This place without its area when it is only its country, the one of [other] too: Lyon from Paris, not Lyon (France). */
    fun withoutCountryOf(other: ResolvedPlace): ResolvedPlace =
        if (country != null && area == country && other.country == country) copy(area = null) else this
}

/**
 * Wraps the MOTIS clients: unwraps the sealed responses and resolves free text places.
 *
 * The responses that do not depend on real time (geocoding, server state, route details) are cached in memory, see
 * [TtlCache]: one gateway is shared by the requests of a process or of a Lambda instance.
 *
 * The [overlays] add the real time of other sources to the stop times of the feeds without real time in MOTIS, and
 * the [alertSources] the service alerts of other sources to the stop times, trips and journeys.
 *
 * With [repairShapes], the detours of the shapes of the transit legs of the journeys and trips are replaced by straight
 * lines between their stops, see [org.litote.motis.mcp.dto.LegGeometry]: each part repaired is logged by [logShapeRepair]
 * (a warning by default), once a day per line and stops. The legs drawn straight (trips without shapes) follow the
 * shape of another line serving their stops instead, when there is one, see [org.litote.motis.mcp.dto.withBorrowedShape].
 */
class MotisGateway(
    configuration: ClientConfiguration,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val overlays: List<RealtimeOverlay> = emptyList(),
    private val alertSources: List<AlertSource> = emptyList(),
    private val repairShapes: Boolean = true,
    private val logShapeRepair: (String) -> Unit = { message -> logger.warn { message } },
    /** Second level of the caches of the static responses, shared by the processes (see [ServerStores.sharedCache]). */
    private val sharedCache: SharedCache = NoSharedCache,
    /** The daily switch of the MOTIS server to newly imported data, until which the geocodings are kept; null: unknown. */
    dataUpdate: DataUpdate? = null,
    clock: Clock = Clock.System,
) {
    private val client: Client = Client(configuration)
    private val geocodeClient: GeocodeClient = GeocodeClient(configuration)
    private val mapClient: MapClient = MapClient(configuration)
    private val timetableClient: TimetableClient = TimetableClient(configuration)
    private val routingClient: RoutingClient = RoutingClient(configuration)

    /**
     * The routing requests (`plan`, `one-to-all`) sent at once by the process: Transitous accepts 3 connections at once
     * to them by address and User-Agent, then answers 429 (nginx `limit_conn`), and 20 a minute by address (bursts of
     * 20). One left for another process on the same address.
     */
    private val routingPermits: Semaphore = Semaphore(ROUTING_AT_ONCE)

    /** The name of the MOTIS server in the messages: Transitous for its API, run by volunteers. */
    private val serverName: String = if (MotisMcpConfig.isTransitous(configuration.baseUrl)) "Transitous" else "MOTIS"

    private data class GeocodeKey(
        val text: String,
        val types: List<LocationType>?,
        val near: String?,
        val numResults: Int?,
        val language: List<String>?,
    )

    /**
     * Geocodings, shared until the next switch of the server to the data it imported in the night (`dataUpdate`: the ids
     * of the stops may change then, MOTIS giving no version of its data to put in the key), 6 hours when unknown: only
     * those of public places, never a query near a position (that of a
     * user), with a number (a house number, before or after the street) or finding an address (that of a user), nor one
     * finding nothing (a stop added since).
     */
    private val geocodeCache: TtlCache<MotisGateway.GeocodeKey, List<Match>> =
        TtlCache<GeocodeKey, List<Match>>(
            maxSize = 1000,
            ttl = 1.hours,
            timeSource,
            name = "geocode",
            shared =
                SharedTier(
                    sharedCache,
                    ttl = { dataUpdate?.untilNext(clock.now()) ?: 6.hours },
                    ListSerializer(Match.serializer()),
                    key = { key ->
                        key.takeIf { it.near == null && it.text.none(Char::isDigit) }?.let {
                            // in JSON: a part can hold any character, a separator too
                            "geocode:v2:" +
                                Json.encodeToString(
                                    listOf(it.text, it.types?.joinToString(","), it.numResults?.toString(), it.language?.joinToString(",")),
                                )
                        }
                    },
                    share = { matches -> matches.isNotEmpty() && matches.none { it.type == LocationType.ADDRESS } },
                ),
        )
    private val healthCache: TtlCache<Unit, HealthResponse> = TtlCache(maxSize = 1, ttl = 1.minutes, timeSource, name = "health")
    private val initialCache: TtlCache<Unit, MapClient.InitialResponseBody> = TtlCache(maxSize = 1, ttl = 1.hours, timeSource, name = "initial")

    // parts of shapes repaired already logged, by line and stops
    private val shapeRepairsLogged: TtlCache<Triple<String?, String, String>, Unit> = TtlCache(maxSize = 1000, ttl = 24.hours, timeSource)

    /**
     * Starts opening the connection of the [sharedCache] in the background, without waiting for it: called when a server
     * or a Lambda instance starts, its first tool calls do not miss the shared cache while connecting to it. Builds the
     * tables of the stations too, which the native image of the Lambda already holds.
     */
    fun warmUp() {
        SHARED_CACHE_SCOPE.launch {
            StationNames.default
            StationCodes.default
        }
        if (sharedCache !== NoSharedCache) SHARED_CACHE_SCOPE.launch { sharedCache.warmUp() }
    }

    /**
     * Shapes of the lines passing near a point (rounded coordinates) on some tracks (see [LegGeometry.tracks]), lent to
     * the legs drawn straight: 3 to 6 MB from MOTIS around a large station (December 2026: 700,000 points at Paris
     * Montparnasse, 1.2 million at Lyon Part-Dieu, half of them of coaches and buses), kept decoded, at most
     * [NEARBY_SHAPES_MAX_POINTS] points in total. Kept 6 hours: the shapes change only when MOTIS reloads its timetable,
     * and a miss downloads megabytes from MOTIS. Not cached when empty (a transient MOTIS failure).
     */
    private val nearbyShapesCache: TtlCache<MotisGateway.NearbyShapesKey, List<LineShape>> =
        TtlCache<NearbyShapesKey, List<LineShape>>(
            maxSize = 100,
            ttl = 6.hours,
            timeSource,
            name = "nearbyShapes",
            keep = { it.isNotEmpty() },
            maxWeight = NEARBY_SHAPES_MAX_POINTS,
            weight = { shapes -> shapes.sumOf { it.size.toLong() } },
        )

    // route indexes are those of the timetable loaded by MOTIS: kept a short time, as they change when it is reloaded
    private val routeDetailsCache: TtlCache<Pair<Long, List<String>?>, MapClient.RouteDetailsResponseBody> =
        TtlCache<Pair<Long, List<String>?>, MapClient.RouteDetailsResponseBody>(maxSize = 200, ttl = 5.minutes, timeSource, name = "routeDetails")

    /**
     * Lines of the railway stations by stop id and language, found by the departures tool from the next departures
     * (several MOTIS calls). Not cached when empty: a quiet period or a transient MOTIS answer would hide the tabs.
     */
    internal val stationLines: TtlCache<Pair<String, List<String>?>, List<StationLineDto>> =
        TtlCache<Pair<String, List<String>?>, List<StationLineDto>>(maxSize = 500, ttl = 1.hours, timeSource, name = "stationLines", keep = { it.isNotEmpty() })

    /** The trip ids given recently, for a trip id copied with another start time (see [RecentTrips]). */
    private val recentTrips: RecentTrips = RecentTrips()

    /**
     * Countries of the railway stations by coordinates (the same station in two feeds); not cached when unknown (a
     * transient MOTIS failure).
     */
    private val countryCache: TtlCache<Pair<Double, Double>, String> =
        TtlCache<Pair<Double, Double>, String>(
            maxSize = 1000,
            ttl = 24.hours,
            timeSource,
            name = "country",
            keep = { it.isNotEmpty() },
            // shared 30 days: the coordinates of stations
            shared = SharedTier(sharedCache, ttl = { 30.days }, String.serializer(), key = { [lat, lon] -> "country:v1:$lat,$lon" }),
        )

    /**
     * Country (ISO 3166-1 alpha-2) of the place at [lat], [lon], from the geocoding of its coordinates: null when unknown,
     * or when MOTIS fails (the board of a station is then chosen by its time zone).
     */
    suspend fun country(lat: Double, lon: Double): String? =
        countryCache
            .getOrPut(lat to lon) {
                try {
                    reverseGeocode(lat, lon, numResults = 1).firstOrNull()?.country.orEmpty()
                } catch (e: MotisToolException) {
                    logger.debug { "No country at $lat,$lon: ${e.message}" }
                    ""
                }
            }.ifEmpty { null }

    suspend fun geocode(
        text: String,
        types: List<LocationType>? = null,
        near: String? = null,
        numResults: Int? = null,
        language: List<String>? = null,
    ): List<Match> =
        geocodeCache.getOrPut(GeocodeKey(text, types, near, numResults, language)) {
            fetchGeocode(text, types, near, numResults, language)
        }

    /**
     * Stops matching [text], the railway stations of the city of that name first (see [cityStations]): "Lyon" gives
     * Lyon Part-Dieu and Lyon Perrache, not the bus stops named Lyon of other cities, which the geocoder ranks first.
     */
    suspend fun geocodeStops(
        text: String,
        near: String? = null,
        numResults: Int? = null,
        language: List<String>? = null,
    ): List<Match> {
        // a station of two feeds listed once ("Paris Nord" and "Paris Nord (FR)" of the SNCB)
        val found = geocode(text, listOf(LocationType.STOP), near, numResults, language).withoutDuplicateStops()
        // near a position, the order of the geocoder: the closest stops first
        if (near != null) return found
        val ranked = found.ranked(text)
        val cities = cityStations(text, near, language)
        // the main station of the city, missed or after the stops of other cities ("Cuenca", "Valence" in French)
        val missed = missedStations(text, cities.flatMap { it.main }.ifEmpty { ranked.take(1) }, ranked, language)
        val stops = missed + ranked.filter { stop -> missed.none { it.id == stop.id || isSameStation(it, stop, "") } }
        if (cities.isEmpty()) {
            // a city in the language of the user ("Varsovie"): the stops of this name are those of streets, elsewhere
            StationNames.default.localCity(text)?.let { return geocodeStops(it, near, numResults, language) }
            val station = knownStation(text, stops.firstOrNull(), language) ?: return stops
            return listOf(station) + stops.filter { it.id != station.id && !isSameStation(station, it, "") }
        }
        val stations = cities.flatMap { it.stations }
        val ids = (missed + stations).mapTo(HashSet()) { it.id }
        // without the stations already listed, nor their copies of other feeds
        return missed + stations + stops.filter { stop -> stop.id !in ids && cities.none { it.isCopy(stop) } }
    }

    /**
     * Matches of [text] for a list of suggestions: more of them are asked than shown ([limit]), those with the words of the
     * text first (see [placeRank]), the cities of the countries of the [language] before their homonyms.
     */
    suspend fun search(text: String, types: List<LocationType>?, near: String?, limit: Int, language: List<String>?): List<Match> {
        val address = cityAddress(text)?.takeIf { types == null || LocationType.ADDRESS in types }
        if (address != null) return searchAddress(address, types, near, maxOf(limit, SUGGESTION_CANDIDATES), language).let { it.inCity + it.others }
        return geocode(text, types, near, suggested(limit, near), language).ranked(text).citiesOfLanguageFirst(text, language)
    }

    /** The matches of an address: those of its street [inCity], the best first, and the [others]. */
    private class AddressMatches(val inCity: List<Match>, val others: List<Match>)

    /**
     * The matches of [address], those in its city first, with the number or not: the street of the city is closer to the
     * address than the same number in another city. When none is, the street is searched around the city, unless another
     * match has all the words ("10 Downing Street, London", in the City of Westminster).
     */
    private suspend fun searchAddress(address: CityAddress, types: List<LocationType>?, near: String?, numResults: Int, language: List<String>?): AddressMatches {
        val matches = geocode(address.text, types, near, numResults, language).ranked(address.text)
        val inCity =
            matches.inCityOf(address).ifEmpty {
                val found = matches.any { placeRank(address.text, it.name, it.areaName()) <= WITH_ALL_WORDS && !it.isInDistrictOf(address) }
                if (found) emptyList() else searchAroundCity(address, types, language)
            }
        return AddressMatches(inCity, matches - inCity.toSet())
    }

    /** These matches that are the street of [address] in its city, with its number first, else without any. */
    private fun List<Match>.inCityOf(address: CityAddress): List<Match> {
        fun Match.rank() = placeRank(address.street, name, null)
        return filter { it.type == LocationType.ADDRESS && it.isIn(address) && it.rank() < LOOKS_LIKE }.sortedBy { it.rank() }
    }

    /**
     * The matches of the street of [address] in its city, searched around it, with then without the number; else those with
     * the number near the city: the geocoder does not give the municipality of all the addresses (Washington).
     */
    private suspend fun searchAroundCity(address: CityAddress, types: List<LocationType>?, language: List<String>?): List<Match> =
        try {
            val city =
                geocode(address.city, listOf(LocationType.PLACE), numResults = RESOLUTION_CANDIDATES, language = language)
                    .firstOrNull { searchWords(it.name) == searchWords(address.city) }
            suspend fun around(street: String) = city?.let { geocode(street, types, latLon(it.lat, it.lon), RESOLUTION_CANDIDATES, language) }.orEmpty()
            val numbered = around(address.street)
            numbered.inCityOf(address)
                .ifEmpty { around("${address.streetWithoutNumber}, ${address.city}").inCityOf(address) }
                .ifEmpty {
                    numbered.filter {
                        !it.hasMunicipality() &&
                            placeRank(address.street, it.name, null) <= WITH_ALL_WORDS &&
                            city != null &&
                            distanceKm(it.lat, it.lon, city.lat, city.lon) <= CITY_KM
                    }
                }
        } catch (e: MotisToolException) {
            logger.warn { "No address searched around ${address.city}: ${e.message}" }
            emptyList()
        }

    /** The [matches] of [text], only those with its words when the first one merely looks like it ("Latores" for "Lahore"). */
    private fun bestFirst(text: String, matches: List<Match>): List<Match> {
        fun Match.looksLikeIt() = placeRank(text, name, areaName()) == LOOKS_LIKE
        val best = matches.firstOrNull() ?: return matches
        if (!best.looksLikeIt()) {
            // the station of this very name before a shop or a hotel named after it ("Scandic Göteborg Central")
            val station = matches.firstOrNull { it.railRank() != null && placeRank(text, it.name, it.areaName()) == 0 }
            return if (station == null || placeRank(text, best.name, best.areaName()) == 0) matches else listOf(station) + (matches - station)
        }
        return matches.filterNot { it.looksLikeIt() }.ranked(text).ifEmpty { matches }
    }

    /** Stops matching [text] for a list of suggestions, as [search] (see [geocodeStops]). */
    suspend fun searchStops(text: String, near: String?, limit: Int, language: List<String>?): List<Match> =
        geocodeStops(text, near, suggested(limit, near), language)

    /** Near a position, the closest matches: only those shown. */
    private fun suggested(limit: Int, near: String?): Int = if (near == null) maxOf(limit, SUGGESTION_CANDIDATES) else limit

    private fun List<Match>.ranked(text: String): List<Match> = rankedFor(text, Match::name) { it.areaName() }

    private fun List<Match>.citiesOfLanguageFirst(text: String, language: List<String>?): List<Match> =
        nearestCitiesFirst(text, language?.firstOrNull(), { it.isCity() }, Match::name, Match::country)

    /**
     * The main stations of the cities whose own name is [text] (see [StationNames.ofCity]) that are not among those [found]:
     * the geocoder gives only a homonym (Valencia is "Valence" in French), or the station of the high-speed trains, out of
     * the city (Belfort). A city without main station is only one near a station of the [matches]: not any village. None is
     * asked to the map when all are found.
     */
    private suspend fun missedStations(text: String, found: List<Match>, matches: List<Match>, language: List<String>?): List<Match> =
        StationNames.default.ofCity(text)
            .filter { known -> known.main || (found + matches).any { it.railRank() != null && distanceKm(it.lat, it.lon, known.lat, known.lon) <= HOMONYM_KM } }
            .filter { known -> found.none { it.railRank() != null && distanceKm(it.lat, it.lon, known.lat, known.lon) <= SAME_STATION_KM } }
            .mapNotNull { trainStops(it.lat, it.lon, language).firstOrNull() }

    /**
     * The railway station named [text] ("Dijon-Ville", "Aix-en-Provence Centre", "Gare de Melun"), from its position in
     * [StationNames]: the geocoder misses some, or gives first the bus station or the tram stop in front of it. Null when the
     * [best] match is this station already, when the name is not the one of a station, or when no train stops there.
     */
    private suspend fun knownStation(text: String, best: Match?, language: List<String>?): Match? {
        val station = StationNames.default.station(text) ?: return null
        if (best?.railRank() != null && distanceKm(best.lat, best.lon, station.lat, station.lon) <= SAME_STATION_KM) return null
        return trainStops(station.lat, station.lon, language).firstOrNull()
    }

    /** The stops of trains of the map within [KNOWN_STATION_KM] of [lat], [lon], the best served first; none when MOTIS fails. */
    private suspend fun trainStops(lat: Double, lon: Double, language: List<String>?): List<Match> {
        val bbox = BoundingBox.around(lat, lon, KNOWN_STATION_KM)
        val stops =
            try {
                mapClient.stops(min = bbox.min, max = bbox.max, grouped = true, modes = CITY_STATION_MODES, language = language).bodyOrFail()
            } catch (e: MotisToolException) {
                logger.warn { "No stations on the map around $lat,$lon: ${e.message}" }
                return emptyList()
            }
        return stops
            .mapNotNull { it.toMatch() }
            .filter { it.railRank() != null && distanceKm(it.lat, it.lon, lat, lon) <= KNOWN_STATION_KM }
            .sortedWith(compareBy({ it.railRank() }, { -(it.importance ?: 0.0) }))
    }

    /** A stop of the map as a match of the geocoder, null without id. */
    private fun Place.toMatch(): Match? =
        stopId?.let { id ->
            Match(
                areas = emptyList(),
                id = id,
                importance = importance,
                lat = lat,
                lon = lon,
                modes = modes,
                name = name,
                score = 0.0,
                tokens = emptyList(),
                type = LocationType.STOP,
                tz = tz,
            )
        }

    /** The railway [stations] of a city named [city] (normalized), the main ones first. */
    private class CityStations(val city: String, val stations: List<Match>) {
        /** Whether [stop] is a copy of one of the [stations] in another feed (see [isSameStation]). */
        fun isCopy(stop: Match): Boolean = stop.railRank() != null && stations.any { isSameStation(it, stop, city) }

        /** The main stations of the city, of the best rank. */
        val main: List<Match> get() = stations.filter { it.railRank() == stations.first().railRank() }
    }

    /**
     * Railway stations of the cities named [text], by city: the best match of [text] when it is a city, then the
     * other cities of that name almost as likely (Lille, France and Lille, Belgium), those with stations only (the
     * village of Lille, Belgium has none: Lille is Lille, France). Empty when the best match is not a city, with a
     * [near] position, whose stops come first, or when MOTIS fails: the stops found by name are then used. See [stationsOf].
     */
    private suspend fun cityStations(text: String, near: String?, language: List<String>?): List<CityStations> {
        if (near != null) return emptyList()
        return try {
            val matches = geocode(text, numResults = RESOLUTION_CANDIDATES, language = language).take(RESOLUTION_CANDIDATES)
            val city = matches.firstOrNull()?.takeIf { it.isCity() } ?: return emptyList()
            val rivals = matches.drop(1).filter { it.isCity() && it.isRivalOf(city) }
            (listOf(city) + rivals).map { stationsOf(it, text, language) }.filter { it.stations.isNotEmpty() }
        } catch (e: MotisToolException) {
            // an improvement of the stops found by name: without it (a transient failure, the rate limit), these stops
            logger.warn { "No stations of the city \"$text\": ${e.message}" }
            emptyList()
        }
    }

    /**
     * Railway stations of [city], named [text], the main ones first (see [RAIL_RANKS]), each one once: a station of
     * two feeds (Marseille St Charles and Marseille-Saint-Charles) is kept once. The stops are searched again near the
     * city: the geocoder ranks the stops named exactly [text] first, anywhere, its stations after them or not at all,
     * and misses some (Paris Gare de Lyon, Lille Flandres): the stations of the map around the city named after it
     * complete them (see [mapStationsOf]).
     */
    private suspend fun stationsOf(city: Match, text: String, language: List<String>?): CityStations =
        coroutineScope {
            val name = normalizeName(city.name)
            val byName = async { geocode(text, listOf(LocationType.STOP), latLon(city.lat, city.lon), CITY_STOP_CANDIDATES, language) }
            val onMap = async { mapStationsOf(city, name, language) }
            val stations =
                (byName.await() + onMap.await())
                    .filter { it.railRank() != null && distanceKm(it.lat, it.lon, city.lat, city.lon) <= DISTINCT_PLACES_KM }
                    .sortedBy { it.railRank() }
                    .withoutDuplicateStations(name)
            CityStations(name, stations)
        }

    /**
     * Railway stations of the map around [city], named [name] (normalized), whose name holds the name of the city
     * ("Paris Gare de Lyon", not "Saint-Denis"), as matches of the geocoder: those of the trains (see
     * [CITY_STATION_MODES]). Empty when MOTIS fails: the stations found by name are then used.
     */
    private suspend fun mapStationsOf(city: Match, name: String, language: List<String>?): List<Match> {
        val bbox = BoundingBox.around(city.lat, city.lon, DISTINCT_PLACES_KM)
        // grouped: the stations, not each of their platforms and stops (megabytes in Paris)
        val stops =
            try {
                mapClient.stops(min = bbox.min, max = bbox.max, grouped = true, modes = CITY_STATION_MODES, language = language).bodyOrFail()
            } catch (e: MotisToolException) {
                logger.warn { "No stations on the map around \"${city.name}\": ${e.message}" }
                return emptyList()
            }
        return stops.mapNotNull { stop ->
            // the name of the feed ("London Paddington" in English) or written in French ("Gare de Lyon" of Paris)
            val names = listOf(stop.name, StationNames.default.localize(stop.name, stop.lat, stop.lon, STATION_LANGUAGES.first()))
            if (names.none { " $name " in " ${normalizeName(it)} " }) return@mapNotNull null
            stop.toMatch()
        }
    }

    private suspend fun fetchGeocode(
        text: String,
        types: List<LocationType>?,
        near: String?,
        numResults: Int?,
        language: List<String>?,
    ): List<Match> =
        geocodeClient
            .geocode(
                text = text,
                type = types,
                place = near,
                numResults = asked(numResults),
                language = language,
            ).bodyOrFail()
            .withoutDuplicatePlaces()

    suspend fun reverseGeocode(lat: Double, lon: Double, numResults: Int? = null): List<Match> =
        geocodeClient
            .reverseGeocode(place = latLon(lat, lon), numResults = asked(numResults))
            .bodyOrFail()
            .withoutDuplicatePlaces()

    /**
     * Matches asked to MOTIS for [numResults]: twice as many, the duplicate places dropped (the ticket machines of a
     * station, see withoutDuplicatePlaces) leaving enough of the others. The callers keep the first [numResults] of them.
     */
    private fun asked(numResults: Int?): Long? = numResults?.let { if (it > 1) it * 2L else it.toLong() }

    /**
     * Resolves [input], the value of the tool argument [argument] ([stopArgument]: the argument taking a stop id
     * instead, to retry with a candidate stop): `lat,lon` coordinates are used as is, `name@lat,lon` is the place of
     * that name at these coordinates (the value given to retry with an ambiguous candidate other than a stop), other
     * text is geocoded (stops only when [stopsOnly] is true, favoring places near the `lat,lon` [near] position) and the best
     * match is returned. Fails listing the candidates when another place, far from the best match, matches almost as
     * well; with [near], the candidates much farther from it than the closest one are not considered.
     */
    suspend fun resolvePlace(
        input: String,
        argument: String,
        stopArgument: String = argument,
        stopsOnly: Boolean = false,
        near: String? = null,
        language: List<String>? = null,
    ): ResolvedPlace {
        parseCoordinates(input)?.let { [lat, lon] -> return ResolvedPlace(latLon(lat, lon), input, lat, lon, isStop = false) }
        parseNamedCoordinates(input)?.let { [name, coordinates] -> return resolvePlaceAt(name, coordinates, stopsOnly, language) }
        if (GEOCODER_ID.matches(input)) {
            throw MotisToolException(
                "\"$input\" ('$argument') is the id of an address or point of interest, unknown to this tool: " +
                    "give its 'lat,lon' (given by search_places) or its name instead.",
            )
        }
        // the id of a stop, given by another tool: not a name, the geocoder would find a place that looks like it
        if (STOP_ID.matches(input)) stop(input)?.let { return it }
        val address = if (stopsOnly) null else cityAddress(input)?.let { searchAddress(it, null, near, SUGGESTION_CANDIDATES, language) }
        address?.inCity?.firstOrNull()?.let { return resolved(it, listOf(it)) }
        val matches =
            bestFirst(
                input,
                geocode(
                    input,
                    types = if (stopsOnly) listOf(LocationType.STOP) else null,
                    near = near,
                    numResults = RESOLUTION_CANDIDATES,
                    language = language,
                ).take(RESOLUTION_CANDIDATES),
            )
        stationNamed(input, argument, stopArgument, stopsOnly, matches, near, language)?.let { return it }
        // not a name: a stop id maybe (the geocoder does not search ids)
        val best = matches.firstOrNull() ?: return stop(input) ?: throw PlaceNotFoundException(input, argument)
        // a mere stop of that name (La Rochelle, a stop of Juilly) is not the intended place when the best match is a city
        val bestIsCity = best.isCityIn(matches)
        val likely = listOf(best) + matches.drop(1).filter { it.isRivalOf(best) && (!bestIsCity || it.isCityIn(matches)) }
        val candidates = (homonymStations(input, best, likely, stopsOnly, language) + likely).closeTo(near).distinguishable()
        if (candidates.size > 1) throw ambiguous(input, argument, stopArgument, candidates)
        cityInsteadOf(best, input, near, language)?.let { throw ambiguous(input, argument, stopArgument, listOf(it, best)) }
        return resolved(wellPlaced(candidates.single(), matches, language), matches)
    }

    /**
     * The railway station meant by [input] whatever the [matches] of the geocoder: the main one of a city for a stop (several of
     * them, or of several cities, being as likely: ambiguous), the one of this full name ("Reims Ville") else; null when none is.
     */
    private suspend fun stationNamed(
        input: String,
        argument: String,
        stopArgument: String,
        stopsOnly: Boolean,
        matches: List<Match>,
        near: String?,
        language: List<String>?,
    ): ResolvedPlace? {
        // a stop id is not searched by the geocoder
        if (STOP_ID.matches(input)) return null
        if (!stopsOnly) {
            // not the name of a city: the city is meant
            if (StationNames.default.station(input)?.namedAfterCity != false) return null
            return knownStation(input, matches.firstOrNull(), language)?.let { resolved(it, listOf(it)) }
        }
        val cities = cityStations(input, near, language)
        val found = cities.flatMap { it.main }
        val missed = if (near == null) missedStations(input, found.ifEmpty { matches.take(1) }, matches, language) else emptyList()
        // the only match is the station out of the city, or a stop of another one: the stations of the city beside it
        val best = if (found.isEmpty() && missed.isNotEmpty()) matches.take(1).filter { it.railRank() != null } else emptyList()
        val main = (missed + found + best).take(RESOLUTION_CANDIDATES).distinguishable()
        if (main.size > 1) throw ambiguous(input, argument, stopArgument, main)
        main.singleOrNull()?.let { station ->
            val stations = cities.flatMap { city -> city.stations }.ifEmpty { listOf(station) }
            return resolved(wellPlaced(station, stations, language), stations)
        }
        if (cities.isNotEmpty()) return null
        StationNames.default.localCity(input)?.let { return resolvePlace(it, argument, stopArgument, stopsOnly = true, near, language) }
        return knownStation(input, matches.firstOrNull(), language)?.let { resolved(it, listOf(it)) }
    }

    /**
     * The main stations of the cities whose own name is [input], far from all the [likely] places: from Lyon, "Valence" is not
     * Valencia, nor "Guadalajara" the one of Mexico from Madrid. Only for a name of city: nothing else is so ambiguous.
     */
    private suspend fun homonymStations(input: String, best: Match, likely: List<Match>, stopsOnly: Boolean, language: List<String>?): List<Match> {
        if (stopsOnly || placeRank(input, best.name, null) != 0) return emptyList()
        return StationNames.default.ofCity(input)
            .filter { known -> known.main && likely.none { distanceKm(it.lat, it.lon, known.lat, known.lon) <= HOMONYM_KM } }
            .mapNotNull { trainStops(it.lat, it.lon, language).firstOrNull() }
    }

    /**
     * The city named [input] when the [best] match near the position [near] is a mere stop of this name: from Paris, "Rennes"
     * and "Rome" are stations of its metro, and cities. Null otherwise.
     */
    private suspend fun cityInsteadOf(best: Match, input: String, near: String?, language: List<String>?): Match? {
        if (near == null || best.type != LocationType.STOP || best.railRank() != null || searchWords(best.name) != searchWords(input)) return null
        return try {
            geocode(input, numResults = RESOLUTION_CANDIDATES, language = language)
                .firstOrNull { it.isCity() && searchWords(it.name) == searchWords(input) && distanceKm(it.lat, it.lon, best.lat, best.lon) > DISTINCT_PLACES_KM }
        } catch (e: MotisToolException) {
            logger.warn { "No city \"$input\": ${e.message}" }
            null
        }
    }

    /**
     * These places without those of the same name and area as another one, that cannot be told apart: the first one. Without
     * area, those far from each other are kept, told apart by their position.
     */
    private fun List<Match>.distinguishable(): List<Match> {
        val dtos = toDistinctDtos()
        fun same(i: Int, j: Int): Boolean =
            dtos[i].name == dtos[j].name && dtos[i].area == dtos[j].area &&
                (dtos[i].area != null || distanceKm(this[i].lat, this[i].lon, this[j].lat, this[j].lon) <= DISTINCT_PLACES_KM)
        return filterIndexed { i, _ -> (0 until i).none { same(it, i) } }
    }

    /** [input], the value of [argument], matches the [candidates] equally well: the retry of each one in the message. */
    private fun ambiguous(input: String, argument: String, stopArgument: String, candidates: List<Match>): AmbiguousPlaceException {
        val dtos = candidates.toDistinctDtos()
        return AmbiguousPlaceException(
            candidates.zip(dtos).joinToString(
                "\n",
                "\"$input\" ('$argument') is ambiguous, candidates:\n",
                "\nCall this tool again with the argument of the intended candidate (no other tool is needed), or " +
                    "ask the user which one they mean when the conversation does not tell.",
            ) { [m, dto] ->
                // a place other than a stop keeps its name: a city is still a city (journeys from/to its stations)
                val retry = if (m.type == LocationType.STOP) "$stopArgument=\"${m.id}\"" else "$argument=\"${m.name}@${latLon(m.lat, m.lon)}\""
                "- ${dto.name}${dto.area?.let { " — $it" } ?: ""} (${latLon(m.lat, m.lon)}): $retry"
            },
            input,
            argument,
            candidates.zip(dtos).map { [m, dto] ->
                PlaceCandidate(
                    dto.name,
                    dto.area,
                    listOfNotNull(dto.name, dto.area?.takeIf { it != dto.name }).joinToString(", "),
                    "${m.name}@${latLon(m.lat, m.lon)}",
                    isStop = m.type == LocationType.STOP,
                )
            },
        )
    }

    /**
     * The place named [name] at [coordinates], from the geocoder: the closest match, if close enough. Else the
     * coordinates, with that name.
     */
    private suspend fun resolvePlaceAt(
        name: String,
        coordinates: Pair<Double, Double>,
        stopsOnly: Boolean,
        language: List<String>?,
    ): ResolvedPlace {
        val [lat, lon] = coordinates
        val matches =
            geocode(
                name,
                types = if (stopsOnly) listOf(LocationType.STOP) else null,
                near = latLon(lat, lon),
                numResults = RESOLUTION_CANDIDATES,
                language = language,
            ).take(RESOLUTION_CANDIDATES)
        val station = StationNames.default.station(name)?.takeIf { distanceKm(it.lat, it.lon, lat, lon) <= SAME_STATION_KM }
        if (station != null && matches.none { it.railRank() != null && distanceKm(it.lat, it.lon, lat, lon) <= SAME_STATION_KM }) {
            // a station chosen among the suggestions, that the geocoder does not find by its name (Reims Ville)
            trainStops(station.lat, station.lon, language).firstOrNull()?.let { return resolved(it, listOf(it)) }
        }
        val match =
            matches
                .minByOrNull { distanceKm(it.lat, it.lon, lat, lon) }
                ?.takeIf { distanceKm(it.lat, it.lon, lat, lon) <= DISTINCT_PLACES_KM }
                ?: return ResolvedPlace(latLon(lat, lon), name, lat, lon, isStop = false)
        return resolved(wellPlaced(match, matches, language), matches)
    }

    /**
     * The places of [this], each with its area ([areaName]), or its region ([regionalAreaName]) when another one has the
     * same name and the same area: two cities of the same name in the same country.
     */
    private fun List<Match>.toDistinctDtos(): List<PlaceMatchDto> {
        val dtos = map { it.toDto() }
        return zip(dtos).map { [m, dto] ->
            val homonym = dtos.count { it.name == dto.name && it.area == dto.area } > 1
            if (homonym) dto.copy(area = m.regionalAreaName()) else dto
        }
    }

    /**
     * The station to use for [candidate], one of the [matches] of the geocoder: itself, or the same station of the other
     * feeds when its feed puts it too far for their trains to be on its board (the Moûtiers of OpenOV, a kilometer away
     * from the station, with one train a week). See [StationCodes.instead].
     */
    private suspend fun wellPlaced(candidate: Match, matches: List<Match>, language: List<String>?): Match {
        val station = candidate.coded()?.let(StationCodes.default::instead) ?: return candidate
        fun List<Match>.there() =
            filter { it.railRank() != null && distanceKm(it.lat, it.lon, station.lat, station.lon) <= MERGED_BOARDS_KM }.minByOrNull { it.railRank()!! }
        matches.there()?.let { return it }
        return try {
            geocode(station.name, listOf(LocationType.STOP), latLon(station.lat, station.lon), RESOLUTION_CANDIDATES, language).there() ?: candidate
        } catch (e: MotisToolException) {
            // an improvement of the stop found: without it, this stop
            logger.warn { "No station instead of ${candidate.id}: ${e.message}" }
            candidate
        }
    }

    /** The place of [candidate], one of the [matches] of the geocoder. */
    private fun resolved(candidate: Match, matches: List<Match>): ResolvedPlace {
        // the station of a city named after it (Strasbourg): the city, for the journeys from/to all its stations
        val match = matches.firstOrNull { it.isCityOfStop(candidate) } ?: candidate
        val isStop = match.type == LocationType.STOP
        val dto = match.toDto()
        return ResolvedPlace(
            id = if (isStop) match.id else latLon(match.lat, match.lon),
            name = dto.name,
            lat = match.lat,
            lon = match.lon,
            isStop = isStop,
            area = dto.area,
            country = match.countryName(),
            tz = match.tz,
            isCity = match.isCity(),
        )
    }

    /**
     * The stop of id [stopId], null when MOTIS does not know it (an error body: unknown feed or stop). The failures of
     * the server (network, rate limit, unavailability) are reported, not taken for an unknown stop.
     */
    suspend fun stop(stopId: String): ResolvedPlace? {
        val body = timetableClient.stoptimes(stopId = stopId, n = 1).bodyOr { return null }
        val place = body.place
        // a parent station may come without time zone (Bruxelles-Midi of the SNCB): the one of its stops
        val tz = place.tz ?: body.stopTimes.firstNotNullOfOrNull { it.place.tz }
        return ResolvedPlace(stopId, displayName(place.name, stopId), place.lat, place.lon, isStop = true, tz = tz)
    }

    /**
     * Time zone of [place]: the one of its geocoding, else of its stop, else of the nearest place (coordinates), else of its
     * country and position (see [TimeZones]). Only asked for a date-time without offset, given in the local time of the place.
     */
    suspend fun timeZone(place: ResolvedPlace): String? {
        place.tz?.let { return it }
        if (place.isStop) {
            val stop = stop(place.id) ?: return null
            return stop.tz ?: TimeZones.default.at(stop.lat, stop.lon, country(stop.lat, stop.lon))
        }
        val nearest =
            try {
                reverseGeocode(place.lat, place.lon, numResults = 1).firstOrNull()
            } catch (e: MotisToolException) {
                logger.debug { "No place at ${place.lat},${place.lon}: ${e.message}" }
                null
            }
        return nearest?.tz ?: TimeZones.default.at(place.lat, place.lon, nearest?.country)
    }

    suspend fun health(): HealthResponse =
        healthCache.getOrPut(Unit) {
            when (val r = client.health()) {
                is Client.HealthResponseSuccess -> r.body
                // unhealthy server: the body still describes the state
                is Client.HealthResponseFailure -> r.body
                is Client.HealthResponseUnknownFailure -> failStatus(r.statusCode)
            }
        }

    suspend fun initial(): MapClient.InitialResponseBody =
        initialCache.getOrPut(Unit) {
            mapClient.initial().bodyOrFail()
        }

    suspend fun stops(bbox: BoundingBox, modes: List<Mode>? = null, language: List<String>? = null): List<Place> =
        withLatinNames(language, { stops -> stops.asSequence().map(Place::name) }) {
            mapClient.stops(min = bbox.min, max = bbox.max, modes = modes, language = it).bodyOrFail()
        }

    suspend fun routes(bbox: BoundingBox, zoom: Double, language: List<String>? = null): MapClient.RoutesResponseBody =
        mapClient.routes(zoom = zoom, min = bbox.min, max = bbox.max, language = language).bodyOrFail()

    /** Stops and routes of an area, fetched concurrently. */
    suspend fun area(
        bbox: BoundingBox,
        zoom: Double,
        modes: List<Mode>? = null,
        language: List<String>? = null,
    ): Pair<List<Place>, MapClient.RoutesResponseBody> =
        coroutineScope {
            val stops = async { stops(bbox, modes, language) }
            val routes = async { routes(bbox, zoom, language) }
            stops.await() to routes.await()
        }

    suspend fun routeDetails(routeIdx: Long, language: List<String>? = null): MapClient.RouteDetailsResponseBody =
        routeDetailsCache.getOrPut(routeIdx to language) {
            withLatinNames(
                language,
                { details -> details.stops.asSequence().map(Place::name) },
                { details -> details.copy(routes = details.routes.map(RouteInfo::romanized)) },
            ) {
                mapClient.routeDetails(routeIdx = routeIdx, language = it).bodyOrFail()
            }
        }

    suspend fun stopTimes(query: StopTimesQuery): StopTimes {
        val stopTimes = withOverlays(fetchStopTimes(query))
        recentTrips.remember(stopTimes.body.stopTimes.asSequence().map { it.tripId })
        if (alertSources.isEmpty()) return stopTimes
        val withAlerts = alertSources.fold(stopTimes.body.stopTimes) { acc, source -> source.addToStopTimes(acc, query.language) }
        return stopTimes.copy(body = stopTimes.body.copy(stopTimes = withAlerts))
    }

    /** [itineraries] with the alerts of the [alertSources], in their order. */
    private suspend fun withAlerts(itineraries: List<Itinerary>, language: List<String>?): List<Itinerary> =
        alertSources.fold(itineraries) { acc, source -> source.addToItineraries(acc, language) }

    /** [body] patched by the overlays, in their order: an overlay does not patch a stop time with real time. */
    private suspend fun withOverlays(body: TimetableClient.StoptimesResponseBody): StopTimes {
        if (overlays.isEmpty()) return StopTimes(body)
        val stopTimes = body.stopTimes.toMutableList()
        val sources = mutableMapOf<String, String>()
        overlays.forEach { overlay ->
            overlay.patch(stopTimes).forEach { (i, stopTime) ->
                // the source of the times: an overlay may only give a track
                if (stopTime.realTime && !stopTimes[i].realTime) sources[stopTime.tripId] = overlay.source
                stopTimes[i] = stopTime
            }
        }
        return StopTimes(body.copy(stopTimes = stopTimes), sources)
    }

    /** [trip] with its transit legs patched by the overlays, in their order, as its departures are. */
    private suspend fun withOverlays(trip: Itinerary): Itinerary {
        if (overlays.isEmpty()) return trip
        val legs = trip.legs.map { leg -> overlays.fold(leg) { acc, overlay -> overlay.patch(acc) ?: acc } }
        if (legs == trip.legs) return trip
        val start = legs.first().startTime
        val end = legs.last().endTime
        return trip.copy(legs = legs, startTime = start, endTime = end, duration = (end - start).inWholeSeconds)
    }

    private suspend fun fetchStopTimes(query: StopTimesQuery): TimetableClient.StoptimesResponseBody =
        withLatinNames(
            query.language,
            { body -> sequenceOf(body.place.name) + body.stopTimes.asSequence().flatMap(StopTime::names) },
            { body -> body.copy(stopTimes = body.stopTimes.map(StopTime::romanized)) },
        ) {
            fetchStopTimes(query, it)
        }

    private suspend fun fetchStopTimes(query: StopTimesQuery, language: List<String>?): TimetableClient.StoptimesResponseBody =
        timetableClient
            .stoptimes(
                stopId = query.stopId,
                time = query.time,
                arriveBy = query.arriveBy,
                // the stop times from the time on: MOTIS reads the arrivals before it by default (ignored with a cursor)
                direction = TimetableClient.Direction.LATER,
                window = query.window,
                n = query.n.toLong(),
                mode = query.modes,
                radius = query.radius,
                // next (previous) stops of each trip, shown on the departures (arrivals) board
                fetchStops = query.fetchStops,
                pageCursor = query.pageCursor,
                language = language,
            ).bodyOr {
                // MOTIS falls back to a search around 'center' when the stop is not found, hence this message
                if (it.error.contains("stop_found=false")) throw UnknownStopException(query.stopId) else fail(it.error)
            }

    /** [body] with its shapes repaired by [repair] when enabled, logging the parts repaired not logged yet. */
    private suspend fun <T> repairShapes(body: T, repair: T.((ShapeRepair) -> Unit) -> T): T {
        if (!repairShapes) return body
        val repairs = mutableListOf<ShapeRepair>()
        val repaired = body.repair { repairs += it }
        repairs.forEach { r ->
            shapeRepairsLogged.getOrPut(Triple(r.routeId ?: r.line, r.from, r.to)) {
                logShapeRepair(
                    "Shape repaired: ${r.line} (${r.routeId}) ${r.from} -> ${r.to}: " +
                        "%.1f km drawn for %.1f km".format(Locale.ROOT, r.drawnKm, r.directKm) +
                        (if (r.offStop) ", off a stop" else ""),
                )
            }
        }
        return repaired
    }

    /**
     * [itineraries] with their transit legs drawn straight following the shape of another line serving their stops,
     * when enabled (see [repairShapes]): the shapes of the lines passing near the first stop of these legs, fetched
     * concurrently. A leg is kept straight when MOTIS fails.
     */
    private suspend fun borrowShapes(itineraries: List<Itinerary>): List<Itinerary> {
        if (!repairShapes) return itineraries
        val straight = itineraries.flatMap { it.legs }.filter { it.hasStraightShape() }
        if (straight.isEmpty()) return itineraries
        val shapes =
            coroutineScope {
                straight
                    .map { shapesKey(it) }
                    .distinct()
                    .map { key -> async { key to nearbyShapes(key) } }
                    .awaitAll()
                    .toMap()
            }
        return itineraries.map { itinerary ->
            itinerary.copy(
                legs =
                    itinerary.legs.map { leg ->
                        if (leg.hasStraightShape()) leg.withBorrowedShape(shapes[shapesKey(leg)].orEmpty()) else leg
                    },
            )
        }
    }

    /** Point of the cache of the shapes near the first stop of a leg, on its tracks (see [nearbyShapesCache]). */
    private data class NearbyShapesKey(val lat: Double, val lon: Double, val tracks: Set<Mode>)

    // coordinates rounded to about 100 m: the same station in several feeds or journeys shares its shapes
    private fun shapesKey(leg: Leg) =
        NearbyShapesKey(round(leg.from.lat * 1000) / 1000, round(leg.from.lon * 1000) / 1000, LegGeometry.tracks(leg.mode))

    /**
     * Shapes of the lines passing within about 300 m of the point of [key], on its tracks, with more than 2 points (the
     * others are straight), and the modes of their trips: whole, not cut to the area. Empty when MOTIS fails.
     */
    private suspend fun nearbyShapes(key: NearbyShapesKey): List<LineShape> =
        try {
            var loaded = false
            nearbyShapesCache.getOrPut(key) {
                loaded = true
                // zoomed in enough for MOTIS to keep all the lines of the area
                val body = routes(BoundingBox.around(key.lat, key.lon, NEARBY_SHAPES_RADIUS_KM), zoom = 15.0)
                body.polylines
                    .mapNotNull { line ->
                        // the route indexes are positions in the routes of the response
                        val modes = line.routeIndexes.mapNotNull { body.routes.getOrNull(it.toInt())?.mode }.toSet()
                        // the other lines are not decoded: a train does not follow a coach on the road
                        if (modes.none { it in key.tracks }) return@mapNotNull null
                        LineShape.decode(line.polyline.points, line.polyline.precision.toInt(), modes)
                    }.filter { it.size > 2 }
            }.also { shapes ->
                // to size the cache (NEARBY_SHAPES_MAX_POINTS) on the real usage
                if (loaded) {
                    logger.info {
                        "Shapes near ${key.lat},${key.lon} (${key.tracks.sorted().joinToString()}): ${shapes.size} lines, " +
                            "${shapes.sumOf { it.size }} points; cache: ${nearbyShapesCache.weightKept} points"
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Shapes of the lines near ${key.lat},${key.lon} not fetched" }
            emptyList()
        }

    /**
     * The trip [tripId] alone: not joined with the trips of the same vehicle before or after it (in-seat transfers of
     * MOTIS), e.g. the Trenitalia trains Paris → Lyon and Lyon → Paris of the same train set, shown as one round trip under
     * the number of the first one.
     */
    suspend fun trip(tripId: String, language: List<String>? = null): Itinerary =
        try {
            fetchTrip(tripId, language)
        } catch (e: MotisToolException) {
            // a trip id copied with another start time (see RecentTrips): the trip given recently. Not after another
            // failure (MOTIS overloaded): the trip asked may exist
            val given = (if (e.kind == ToolErrorKind.NOT_FOUND) recentTrips.resolve(tripId) else null) ?: throw e
            logger.info { "Trip $tripId not found: $given instead" }
            fetchTrip(given, language)
        }

    /**
     * The timetables of the SNCF trips followed (see [trackedTrip]), without the paths of their legs, until the next switch
     * of the server to newly imported data: only those without real time in MOTIS, which the overlays give.
     */
    private val sncfTimetables: TtlCache<String, Itinerary> =
        TtlCache(
            maxSize = 200,
            ttl = 6.hours,
            timeSource,
            name = "trackedTrip",
            keep = { trip -> trip.legs.none { it.realTime } },
            shared =
                SharedTier(
                    sharedCache,
                    ttl = { dataUpdate?.untilNext(clock.now()) ?: 6.hours },
                    Itinerary.serializer(),
                    key = { tripId: String -> "trackedTrip:v1:$tripId" },
                ),
        )

    /**
     * The trip [tripId] as it runs now, asked again every few minutes for the accounts following it (its stops and times:
     * not its alerts, nor its path repaired). MOTIS has no real time for the SNCF trains: their timetable is asked once,
     * and each call applies the real time of the overlays to it, without a request to MOTIS (Transitous, a shared service).
     */
    suspend fun trackedTrip(tripId: String): Itinerary {
        val timetable =
            if (overlays.isNotEmpty() && SncfTrains.isSncfTrip(tripId)) {
                sncfTimetables.getOrPut(tripId) { fetchTimetable(tripId) }
            } else {
                fetchTimetable(tripId)
            }
        return withOverlays(timetable).endingAtHeadsigns()
    }

    /** The trip [tripId] as MOTIS gives it, without the paths of its legs. */
    private suspend fun fetchTimetable(tripId: String): Itinerary {
        val trip = timetableClient.trip(tripId = tripId, joinInterlinedLegs = false).bodyOr { throw tripFailure(it) }.onlyTrip(tripId)
        return trip.copy(legs = trip.legs.map { it.copy(legGeometry = EncodedPolyline(length = 0, points = "", precision = it.legGeometry.precision)) })
    }

    /** The failure of a request of a trip, a trip not found known by its message: the client does not give the status (404) of the errors MOTIS declares. */
    private fun tripFailure(error: MotisError): MotisToolException =
        failure(error.error, if (error.error.startsWith("trip not found")) ToolErrorKind.NOT_FOUND else ToolErrorKind.UPSTREAM)

    private suspend fun fetchTrip(tripId: String, language: List<String>?): Itinerary {
        val body =
            withLatinNames(language, Itinerary::names, Itinerary::romanized) {
                timetableClient.trip(tripId = tripId, joinInterlinedLegs = false, language = it).bodyOr { error -> throw tripFailure(error) }
            }
        // a train ends at its announced destination, its path cut before the repair of its shape
        val own = withOverlays(body.onlyTrip(tripId))
        val trip = borrowShapes(listOf(repairShapes(own.endingAtHeadsigns()) { withRepairedShapes(it) })).single()
        return withCitiesOfEnds(withAlerts(listOf(trip), language).single())
    }

    /**
     * This [trip] with the cities of its ends when they have the same name (see [hasEndsNamedAlike]): its feed does not give
     * them, the geocoder does. As is when it does not know them, or in the same city.
     */
    private suspend fun withCitiesOfEnds(trip: Itinerary): Itinerary {
        if (!trip.hasEndsNamedAlike()) return trip
        val ends = listOf(trip.legs.first().from, trip.legs.last().to)
        val [from, to] = coroutineScope { ends.map { async { cityAt(it.lat, it.lon) } }.awaitAll() }
        return if (from == null || to == null || from == to) trip else trip.withCitiesOfEnds(from, to)
    }

    /** The city at this position, in Latin letters, null when the geocoder does not give it or fails. */
    private suspend fun cityAt(lat: Double, lon: Double): String? =
        try {
            reverseGeocode(lat, lon, numResults = 1).firstOrNull()?.cityName()?.takeUnless { it.hasNonLatinLetters() }
        } catch (e: MotisToolException) {
            logger.debug { "No city at $lat,$lon: ${e.message}" }
            null
        }

    /**
     * Journeys of the last minute, by query (its time to the minute): the image of a journey, its text alternative and
     * its page ask the same within seconds, and a journey between two cities asks 4 of them; MOTIS (Transitous) limits
     * the rate of its `plan` requests. A minute of real time at most, as the pages and images in front of CloudFront.
     */
    private val planCache: TtlCache<PlanQuery, RoutingClient.PlanResponseBody> =
        TtlCache<PlanQuery, RoutingClient.PlanResponseBody>(maxSize = PLAN_CACHE_SIZE, ttl = 1.minutes, timeSource, name = "plan")

    suspend fun plan(query: PlanQuery): RoutingClient.PlanResponseBody =
        planCache.getOrPut(query.copy(time = query.time?.let { Instant.fromEpochSeconds(it.epochSeconds / 60 * 60) })) { planned(query) }

    private suspend fun planned(query: PlanQuery): RoutingClient.PlanResponseBody {
        val body =
            withLatinNames(
                query.language,
                { body -> (body.itineraries + body.direct).asSequence().flatMap(Itinerary::names) },
                { body -> body.copy(itineraries = body.itineraries.map(Itinerary::romanized), direct = body.direct.map(Itinerary::romanized)) },
            ) { language ->
                routingPermits.withPermit {
                    routingClient
                        .plan(
                            fromPlace = query.from,
                            toPlace = query.to,
                            time = query.time,
                            arriveBy = query.arriveBy,
                            transitModes = query.transitModes,
                            maxTransfers = query.maxTransfers?.toLong(),
                            pedestrianSpeed = query.walkingSpeed.metersPerSecond,
                            pedestrianProfile = if (query.wheelchair) PedestrianProfile.WHEELCHAIR else null,
                            additionalTransferTime = query.transferMargin.additionalMinutes,
                            // pre/post transit modes only apply to coordinates, not to stops (see PlanQuery.bike)
                            preTransitModes = query.bike.preTransitModes,
                            postTransitModes = query.bike.postTransitModes,
                            directModes = query.bike.directModes,
                            requireBikeTransport = query.bike == BikeOption.ON_BOARD,
                            // walk to the first stop and from the last stop (MOTIS default: 15 min)
                            maxPreTransitTime = query.maxWalkMinutes * 60L,
                            maxPostTransitTime = query.maxWalkMinutes * 60L,
                            // transfers of the timetable, not routed on the streets: the server caps the routed ones (about
                            // 15 min), which drops walks between nearby stations (e.g. Paris Gare de Lyon -> Austerlitz)
                            useRoutedTransfers = false,
                            // not sent: the 25 m default of the client leaves stops far from a street (e.g. inside a station)
                            // without walking legs, the server default does not
                            maxMatchingDistance = null,
                            numItineraries = query.numItineraries?.toLong(),
                            maxItineraries = query.maxItineraries?.toLong(),
                            searchWindow = query.searchWindowSeconds ?: DEFAULT_SEARCH_WINDOW_SECONDS,
                            pageCursor = query.pageCursor,
                            language = language,
                        ).bodyOrFail()
                }
            }.let { repairShapes(it) { withRepairedShapes(it) } }
        recentTrips.remember(body.itineraries.asSequence().flatMap { it.legs }.mapNotNull { it.tripId })
        return body.copy(itineraries = withAlerts(borrowShapes(body.itineraries), query.language), direct = withAlerts(body.direct, query.language))
    }

    /**
     * The answer of [fetch] for [language], asked again with English as a fallback (see [latinFallback]) when some of its
     * [names] are in another script than the Latin one: the stations of the Japanese feed, translated in English only. The
     * answer in English is [romanized].
     */
    private suspend fun <T> withLatinNames(
        language: List<String>?,
        names: (T) -> Sequence<String>,
        romanized: (T) -> T = { it },
        fetch: suspend (List<String>?) -> T,
    ): T {
        val first = fetch(language)
        val fallback = latinFallback(language) ?: return first
        if (names(first).none { it.hasNonLatinLetters() }) return first
        logger.debug { "Names in another script than the Latin one: asked again in $fallback" }
        // the names of the lines are not translated: the known ones are written in Latin letters
        return romanized(fetch(fallback))
    }

    suspend fun oneToAll(
        one: String,
        maxTravelTimeMinutes: Int,
        time: Instant? = null,
        arriveBy: Boolean = false,
        maxTransfers: Int? = null,
        transitModes: List<Mode>? = null,
    ): Reachable =
        routingPermits.withPermit {
            routingClient
                .oneToAll(
                    one = one,
                    maxTravelTime = maxTravelTimeMinutes.toLong(),
                    time = time,
                    arriveBy = arriveBy,
                    maxTransfers = maxTransfers?.toLong(),
                    transitModes = transitModes,
                ).bodyOrFail()
        }

    /**
     * Fails when [time] is outside of the timetables loaded by MOTIS, called with a [place] (an id or 'lat,lon') where
     * nothing runs then: `stoptimes` and `one-to-all` do not tell it, they answer without any vehicle. Only `plan` checks
     * the time, before its search: a journey from the place to itself is asked, as short as possible. Its other failures
     * are ignored: the answer without vehicles is right as far as known.
     */
    suspend fun checkTimetable(place: String, time: Instant) {
        try {
            routingPermits.withPermit {
                routingClient.plan(fromPlace = place, toPlace = place, time = time, maxTravelTime = 1, numItineraries = 1, searchWindow = 60).bodyOrFail()
            }
        } catch (e: OutsideTimetableException) {
            throw e
        } catch (e: MotisToolException) {
            logger.debug { "Period of the timetables not checked: ${e.message}" }
        }
    }

    suspend fun rentals(
        bbox: BoundingBox? = null,
        providers: List<String>? = null,
        withStations: Boolean = true,
        withVehicles: Boolean = true,
    ): MapClient.RentalsResponseBody =
        mapClient
            .rentals(
                min = bbox?.min,
                max = bbox?.max,
                providers = providers,
                withProviders = true,
                withStations = withStations,
                withVehicles = withVehicles,
                withZones = false,
            ).bodyOrFail()

    /**
     * Body of a successful response. Else [onFailure] of the error of MOTIS for a failure its API declares, a
     * failure of the status otherwise (see [statusFailure]).
     */
    private suspend inline fun <T> OperationResponse<T>.bodyOr(onFailure: (MotisError) -> T): T =
        when (this) {
            is OperationResponseSuccess -> body
            is OperationResponseUnknownFailure -> failStatus(statusCode)
            // the failures of the clients used, but health, have an Error body
            else -> onFailure((this as OperationResponseFailure<*>).body as MotisError)
        }

    /** Body of a successful response, else a failure with the error of MOTIS or the status. */
    private suspend fun <T> OperationResponse<T>.bodyOrFail(): T = bodyOr { fail(it.error) }

    private fun fail(message: String): Nothing = throw failure(message)

    /** The error of MOTIS, thrown where it is met (see [statusFailure]). */
    private fun failure(message: String, kind: ToolErrorKind = ToolErrorKind.UPSTREAM): MotisToolException =
        "MOTIS error: $message".let {
            if ("outside of loaded timetable window" in message) OutsideTimetableException(it) else MotisToolException(it, kind)
        }

    private suspend fun failStatus(statusCode: Int): Nothing = throw statusFailure(statusCode, upstreamPauseMet())

    /**
     * Transient failures tell the model to retry, the others are reported as is: [pausedSeconds], the pause of the
     * calls met by the tool call ([UpstreamGuard]). Thrown where they are met, not by
     * a function: JaCoCo does not count as covered a line whose call throws.
     */
    private fun statusFailure(statusCode: Int, pausedSeconds: Long?): MotisToolException =
        when {
            // a request not sent is reported as a 500 too
            statusCode == 500 && pausedSeconds != null ->
                MotisUnavailableException("$serverName servers overloaded, they asked to slow down: retry in $pausedSeconds s", serverName, pausedSeconds)
            // not an HTTP status: the client reports its own exceptions (network error, timeout, unreadable response) as
            // a 500 status, MOTIS answers its 500 errors with an error body
            statusCode == 500 -> MotisUnavailableException("$serverName servers unreachable or invalid response: retry in a moment", serverName)
            statusCode == 429 -> MotisUnavailableException("$serverName servers overloaded (rate limit reached): retry in a moment", serverName)
            statusCode in 502..504 ->
                MotisUnavailableException("$serverName servers temporarily unavailable (HTTP status $statusCode): retry in a moment", serverName)
            else -> MotisToolException("MOTIS API call failed (HTTP status $statusCode)", ToolErrorKind.UPSTREAM)
        }

    companion object {
        /** Routing requests sent to MOTIS at once by the process (see [routingPermits]). */
        private const val ROUTING_AT_ONCE: Int = 2

        /** Journeys kept by the cache of [plan]: up to a few hundred KB each with their shapes. */
        private const val PLAN_CACHE_SIZE: Int = 50

        const val DEFAULT_STOP_TIMES: Int = 20

        /** Walk to the first stop and from the last stop of a journey, in minutes. */
        const val DEFAULT_MAX_WALK_MINUTES: Int = 25

        /** Departures searched after the time of a journey, in seconds (the default of MOTIS), widened to get enough. */
        const val DEFAULT_SEARCH_WINDOW_SECONDS: Long = 900L

        /** Longest departure window of a journey ('until'): a whole day. */
        const val MAX_SEARCH_WINDOW_HOURS: Int = 24

        /** Itineraries at most of a journey over a departure window: all the trains of a busy line in a day. */
        const val MAX_WINDOW_ITINERARIES: Int = 40

        /** Matches asked at least for a list of suggestions: the ones with the words typed are not always the first ones. */
        private const val SUGGESTION_CANDIDATES: Int = 20

        /** Distance from the center of a city within which an address is in it, when its municipality is not known. */
        private const val CITY_KM: Double = 10.0

        /** Distance beyond which a city is another one of the same name. */
        private const val HOMONYM_KM: Double = 50.0

        /** Distance from a station of [StationNames] of its stops. */
        private const val KNOWN_STATION_KM: Double = 0.5

        /** Geocoding matches compared to detect an ambiguous place. */
        private const val RESOLUTION_CANDIDATES: Int = 5

        /**
         * Score difference under which two matches are equally likely. MOTIS scores are negative, the best (lowest)
         * first: calibrated on Transitous, where clear matches lead by more than 1 (Avignon, Orléans by 1.2 to 1.4) and
         * homonyms by less than 0.8 (Brest, Belarus before Brest, France by 0.75 in French).
         */
        private const val AMBIGUOUS_SCORE_GAP: Double = 1.0

        /** Stops searched near a city for its railway stations: those named after it, among the other stops of that name. */
        private const val CITY_STOP_CANDIDATES: Int = 30

        /**
         * Rank of the railway modes of a station, the main ones first: high speed before the other long distance
         * trains, Marseille-Saint-Charles before Marseille-Blancarde, where a few Intercités stop.
         */
        private val RAIL_RANKS: Map<Mode, Int> =
            mapOf(
                Mode.HIGHSPEED_RAIL to 0,
                Mode.LONG_DISTANCE to 1,
                Mode.NIGHT_RAIL to 1,
                Mode.REGIONAL_FAST_RAIL to 2,
                Mode.REGIONAL_RAIL to 2,
                Mode.SUBURBAN to 3,
            )

        /** Rank of this stop as a railway station (see [RAIL_RANKS]), null when no train stops there. */
        private fun Match.railRank(): Int? = modes?.mapNotNull { RAIL_RANKS[it] }?.minOrNull()

        /**
         * Distance under which two stations of the same name are one station of two feeds: Lille Flandres of the SNCF
         * and of the SNCB are 430 m apart. Two stations that close keep their names apart: Paris Nord and Paris-Est
         * (520 m), Lille Flandres and Lille Europe (500 m).
         */
        private const val SAME_STATION_KM: Double = 1.0

        /** Abbreviations of the names of the stations, normalized, by their word. */
        private val STATION_ABBREVIATIONS: Map<String, String> = mapOf("st" to "saint", "ste" to "sainte", "hbf" to "hauptbahnhof", "bf" to "bahnhof")

        /**
         * A stop id given as a stop name: a feed and its id, without space ("fr-horaires-sncf_FR::LMU:…", "be-sncb_S8814001"),
         * never the name of a city.
         */
        private val STOP_ID: Regex = Regex("""[^\s]*[_:][^\s]*""")

        /** A country or a feed after the name of a station: "Lille Flandres (FR)" of the SNCB. */
        private val TRAILING_PARENTHESIS: Regex = Regex("""\s*\([^)]*\)\s*$""")

        /** The halls after the name of a station, normalized: "Paris Gare de Lyon Hall 1 - 2" is Paris Gare de Lyon. */
        private val STATION_HALL: Regex = Regex("""( hall( \d+)*)+$""")

        /** "Gare de" before the name of a station, normalized: "Gare du Nord" is Paris Nord. */
        private val STATION_PREFIX: Regex = Regex("^gare (de |du |des |d )?")

        /**
         * Name of [station], of the city [city] (normalized), compared to the others: first the name of the station
         * whatever the feed ([StationNames.localize]: "NIMES" of the high-speed feed is "Nîmes Centre", "München Hbf"
         * is "München Hauptbahnhof"), then without the city, the "Gare de", a parenthesis and the halls, abbreviations
         * written out ("Marseille St Charles" and "Marseille-Saint-Charles": "saint charles"). A station named after its
         * city only, or followed by a word for station ("Strasbourg Bahnhof"), has the name of the city.
         */
        private fun stationKey(station: Match, city: String): String {
            val name = StationNames.default.localize(station.name, station.lat, station.lon, STATION_LANGUAGES.first())
            val key = normalizeName(name.replace(TRAILING_PARENTHESIS, "")).split(' ').joinToString(" ") { STATION_ABBREVIATIONS[it] ?: it }
            val place = key.removePrefix("$city ")
            if (place != key && place in STATION_WORDS) return city
            return place.replace(STATION_PREFIX, "").replace(STATION_HALL, "").ifEmpty { place }
        }

        /** Distance under which the boards of the stations are merged ([STATION_RADIUS]). */
        private const val MERGED_BOARDS_KM: Double = STATION_RADIUS / 1000.0

        private fun Match.coded(): CodedStation? = StationCodes.default.station(id, name, lat, lon)

        /**
         * Whether the stations [a] and [b] of the city [city] (normalized) are one station: close and of the same name, or of
         * the same code with one board (merged, or one shown instead of the other).
         */
        private fun isSameStation(a: Match, b: Match, city: String): Boolean {
            val distance = distanceKm(a.lat, a.lon, b.lat, b.lon)
            if (distance <= SAME_STATION_KM && stationKey(a, city) == stationKey(b, city)) return true
            val codeA = a.coded() ?: return false
            val codeB = b.coded() ?: return false
            return codeA.uic == codeB.uic && (distance <= MERGED_BOARDS_KM || codeA.moved || codeB.moved)
        }

        /** Adds [station] to these ones, unless one of them [isSame]: the well placed one of both is then kept. */
        private fun MutableList<Match>.addOnce(station: Match, isSame: (Match) -> Boolean) {
            val index = indexOfFirst(isSame)
            when {
                index < 0 -> add(station)
                this[index].coded()?.moved == true && station.coded()?.moved != true -> this[index] = station
            }
        }

        /**
         * These stations of the city [city] (normalized), each one once: the first one of those close and of the same
         * name (see [stationKey]), only these, a mere neighbor being another station.
         */
        private fun List<Match>.withoutDuplicateStations(city: String): List<Match> =
            fold(mutableListOf()) { kept, station ->
                kept.apply { addOnce(station) { isSameStation(it, station, city) } }
            }

        /**
         * Stops of these modes on the map, for the stations of a city: those of the trains.
         */
        private val CITY_STATION_MODES: List<Mode> =
            listOf(Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL, Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL, Mode.SUBURBAN)

        /**
         * These stops found by name, a station of two feeds once (see [isSameStation], without city): "Paris Nord" of
         * Eurostar and "Paris Nord (FR)" of the SNCF. The other stops of the same name, on each side of a street, are
         * kept.
         */
        private fun List<Match>.withoutDuplicateStops(): List<Match> =
            fold(mutableListOf()) { kept, stop ->
                kept.apply { addOnce(stop) { stop.railRank() != null && it.railRank() != null && isSameStation(it, stop, "") } }
            }

        /** Distance beyond which two matches are different places (closer: entrances or platforms of one place). */
        private const val DISTINCT_PLACES_KM: Double = 10.0

        private fun Match.isRivalOf(best: Match): Boolean =
            abs(score - best.score) < AMBIGUOUS_SCORE_GAP && distanceKm(lat, lon, best.lat, best.lon) > DISTINCT_PLACES_KM

        /** True when this match is a city, or the station of a city of the same name among the [matches]. */
        private fun Match.isCityIn(matches: List<Match>): Boolean =
            isCity() || matches.any { it.isCityOfStop(this) }

        private fun Match.isCity(): Boolean = type == LocationType.PLACE && category?.matches(CITY_CATEGORY) == true

        /**
         * True when this match is the city of the same name as the [stop], nearby and as likely: "Strasbourg" is the
         * city, not its station, that the geocoder may put first.
         */
        private fun Match.isCityOfStop(stop: Match): Boolean =
            stop.type == LocationType.STOP &&
                isCity() &&
                normalizeName(name) == normalizeName(stop.name) &&
                abs(score - stop.score) < AMBIGUOUS_SCORE_GAP &&
                distanceKm(lat, lon, stop.lat, stop.lon) <= DISTINCT_PLACES_KM

        /**
         * Distance from a candidate to the `near` position beyond which, compared to the closest candidate, it is not
         * the intended place (e.g. Versailles, Kentucky for a journey from Paris): [NEAR_FACTOR] times the distance of
         * the closest candidate, at least [NEAR_MIN_KM].
         */
        private const val NEAR_FACTOR: Double = 5.0
        private const val NEAR_MIN_KM: Double = 50.0

        /** The candidates not much farther from [near] than the closest one, all of them without [near]. */
        private fun List<Match>.closeTo(near: String?): List<Match> {
            val [lat, lon] = near?.let { parseCoordinates(it) } ?: return this
            val distances = associateWith { distanceKm(it.lat, it.lon, lat, lon) }
            val limit = NEAR_FACTOR * maxOf(distances.values.min(), NEAR_MIN_KM)
            return filter { distances.getValue(it) <= limit }
        }

        /**
         * Geocoding categories of the cities, towns and villages (Transitous: `place_6`, `place_capital_8`, `town`,
         * `village`), not of the points of interest (e.g. `museum_16`, `place_of_worship_16`) nor the hamlets.
         */
        private val CITY_CATEGORY: Regex = Regex("""place_(capital_)?\d+|city|town|village""")

        private val COORDINATES: Regex = Regex("""^\s*(-?\d{1,2}(?:\.\d+)?)\s*,\s*(-?\d{1,3}(?:\.\d+)?)\s*$""")

        private val NAMED_COORDINATES: Regex = Regex("""^(.*\S)\s*@(.+)$""")

        /** The name and the coordinates of a `name@lat,lon` place, null for other text. */
        fun parseNamedCoordinates(input: String): Pair<String, Pair<Double, Double>>? =
            NAMED_COORDINATES.matchEntire(input)?.let { m -> parseCoordinates(m.groupValues[2])?.let { m.groupValues[1].trim() to it } }

        fun parseCoordinates(input: String): Pair<Double, Double>? =
            COORDINATES.matchEntire(input)?.let { m ->
                val lat = m.groupValues[1].toDouble()
                val lon = m.groupValues[2].toDouble()
                (lat to lon).takeIf { lat in -90.0..90.0 && lon in -180.0..180.0 }
            }

    }
}

/** Walking speed of the journeys: [metersPerSecond] null for the MOTIS default (about 1.2 m/s). */
enum class WalkingSpeed(val metersPerSecond: Double?) {
    SLOW(0.8),
    NORMAL(null),
    FAST(1.6),
}

/** Time reserved for each transfer, in addition to the minimum transfer time of the timetable. */
enum class TransferMargin(val additionalMinutes: Long) {
    NORMAL(0),
    COMFORTABLE(5),
}

/** Bike of the traveller: ridden to the first stop ([TO_STATION]), or carried on board and ridden at both ends. */
enum class BikeOption(val preTransitModes: List<Mode>?, val postTransitModes: List<Mode>?, val directModes: List<Mode>?) {
    NONE(null, null, null),
    TO_STATION(listOf(Mode.BIKE), listOf(Mode.WALK), listOf(Mode.WALK, Mode.BIKE)),
    ON_BOARD(listOf(Mode.BIKE), listOf(Mode.BIKE), listOf(Mode.BIKE)),
}

/** Stop times of MOTIS, with the source of the real time of the trips patched by an overlay, by trip id. */
data class StopTimes(val body: TimetableClient.StoptimesResponseBody, val realTimeSources: Map<String, String> = emptyMap())

/** Stop times query of [MotisGateway.stopTimes]: [radius] in meters around the stop, for all the stops of a station. */
data class StopTimesQuery(
    val stopId: String,
    val time: Instant? = null,
    val arriveBy: Boolean = false,
    val n: Int = MotisGateway.DEFAULT_STOP_TIMES,
    val modes: List<Mode>? = null,
    val pageCursor: String? = null,
    val language: List<String>? = null,
    val radius: Long? = null,
    val fetchStops: Boolean = true,
    /** Seconds after [time] whose stop times are all read, beyond [n] (see the `window` of MOTIS). */
    val window: Long? = null,
)

/**
 * Journey query of [MotisGateway.plan]: [from] and [to] are stop ids or `lat,lon` coordinates. With a [bike], the ends
 * ridden by bike must be coordinates: MOTIS only applies the pre/post transit modes to coordinates.
 */
data class PlanQuery(
    val from: String,
    val to: String,
    val time: Instant? = null,
    val arriveBy: Boolean = false,
    val transitModes: List<Mode>? = null,
    val maxTransfers: Int? = null,
    val maxWalkMinutes: Int = MotisGateway.DEFAULT_MAX_WALK_MINUTES,
    val walkingSpeed: WalkingSpeed = WalkingSpeed.NORMAL,
    val wheelchair: Boolean = false,
    val transferMargin: TransferMargin = TransferMargin.NORMAL,
    val bike: BikeOption = BikeOption.NONE,
    val numItineraries: Int? = null,
    /** Every itinerary leaving within this window after [time] (default [MotisGateway.DEFAULT_SEARCH_WINDOW_SECONDS]). */
    val searchWindowSeconds: Long? = null,
    /** Itineraries at most, with a [searchWindowSeconds]. */
    val maxItineraries: Int? = null,
    val pageCursor: String? = null,
    val language: List<String>? = null,
)

/** The legs of the trip [tripId] of this itinerary of MOTIS (all of them if none is, e.g. a trip id of another form). */
internal fun Itinerary.onlyTrip(tripId: String): Itinerary {
    val trip = legs.filter { it.tripId == tripId }
    if (trip.isEmpty() || trip.size == legs.size) return this
    // the train goes on to its destination under another trip: the S-Bahn 2 of Salzburg to Linz, another one after Straßwalchen
    val following = legs.drop(legs.indexOf(trip.last()) + 1).takeWhile { it.interlineWithPreviousLeg == true }
    val own = trip + trip.last().untilDestination(following)
    val start = own.first().startTime
    val end = own.last().endTime
    return copy(legs = own, startTime = start, endTime = end, duration = (end - start).inWholeSeconds, transfers = 0)
}
