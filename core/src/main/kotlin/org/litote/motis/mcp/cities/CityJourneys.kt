package org.litote.motis.mcp.cities

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.PlanQuery
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.dto.Coordinates
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.cityStations
import org.litote.motis.mcp.dto.fromMainLineStations
import org.litote.motis.mcp.dto.merged
import org.litote.motis.mcp.dto.toDto
import java.security.SecureRandom
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Journeys between two cities asked by name (e.g. Paris to Nantes), from station to station; also between a station and a
 * city (Bordeaux Saint-Jean to Strasbourg), the station being then the only one of its end.
 *
 * The stations of a pair of cities are found once from the journeys between the city centers ([discover]: the first
 * station of each long-distance itinerary in the city of departure, the last one in the city of arrival), then kept in
 * the [store] and searched again after [refreshAfter]. The next journeys are searched from each station of departure
 * to each station of arrival (at most [MAX_STATION_PAIRS] pairs), and merged: the time asked is the departure from the
 * station, not from the center, and each station has its own best trains.
 *
 * A discovery at one time of day only sees the stations of its trains, so the stations found are added to the known
 * ones, never replacing them: the stations gone sink in the list, as only the first ones are used. [rediscover] tells
 * the journeys of known cities which also search between the centers, to add stations sooner ([addStations]).
 *
 * The journeys between the centers only tell the stations: those answered are always searched from station to station, the
 * first time too. Between the centers, the trains leaving before the end of the walk to the station are missing, and those
 * arriving just before the latest arrival asked, though this walk is then left out of the journeys.
 *
 * The cursor of the merged journeys gathers the cursors of every pair of stations ([StationPairsCursor]).
 */
class CityJourneys(
    private val gateway: MotisGateway,
    private val store: CityStationsStore,
    private val refreshAfter: Duration = 7.days,
    private val now: () -> Instant = Clock.System::now,
    private val rediscover: () -> Boolean = ONE_IN_100,
) {
    /** Journeys of [query] (between the centers of [from] and [to]) from station to station. */
    suspend fun plan(from: ResolvedPlace, to: ResolvedPlace, query: PlanQuery): JourneyResult {
        val fromCity = from.cityCenter()
        val toCity = to.cityCenter()
        val cursor = query.pageCursor
        if (cursor != null) {
            // a cursor of the journeys between the centers (discovery), else of the pairs of stations
            val pairs = StationPairsCursor.decode(cursor) ?: return gateway.plan(query).toDto().fromMainLineStations(fromCity, toCity)
            return planPairs(from, to, query, pairs.pairs)
        }
        val key = "${from.id}>${to.id}"
        val known = load(key)
        if (known == null || now() - known.discoveredAt >= refreshAfter) {
            return discover(key, known, from, to, query)
        }
        if (!rediscover()) return planPairs(from, to, query, known.pairs())
        // awaited: a Lambda is frozen once it has answered
        return coroutineScope {
            launch { addStations(key, known, from, to, query) }
            planPairs(from, to, query, known.pairs())
        }
    }

    private fun CityStations.pairs(): List<StationPair> = stationPairs(from, to).map { [f, t] -> StationPair(f, t) }

    /**
     * Journeys from the stations found by the journeys between the centers, added to the [known] ones for the next journeys.
     * Without station (no long-distance train at this time, e.g. only coaches at night), the journeys between the centers:
     * nothing is kept, it does not tell there are none.
     */
    private suspend fun discover(
        key: String,
        known: CityStations?,
        from: ResolvedPlace,
        to: ResolvedPlace,
        query: PlanQuery,
    ): JourneyResult {
        val journeys = centerJourneys(from, to, query)
        val [fromStations, toStations] = journeys.stations(from, to)
        if (fromStations.isEmpty() || toStations.isEmpty()) {
            // the transfers asked were left out of the discovery (see centerJourneys)
            return if (query.maxTransfers == null) journeys else gateway.plan(query).toDto().fromMainLineStations(from.cityCenter(), to.cityCenter())
        }
        val stations = CityStations(added(fromStations, known?.from), added(toStations, known?.to), now())
        save(key, stations)
        return try {
            planPairs(from, to, query, stations.pairs())
        } catch (e: MotisToolException) {
            // the journeys between the centers are known, unless they are not those asked
            if (query.maxTransfers != null) throw e
            logger.warn { "Journeys between the centers instead of those from the stations found: ${e.message}" }
            journeys
        }
    }

    /** The stations of the two ends used by the journeys (see [cityStations]): an end asked as a station is its only one. */
    private fun JourneyResult.stations(from: ResolvedPlace, to: ResolvedPlace): Pair<List<String>, List<String>> {
        val [fromStations, toStations] = cityStations(Coordinates(from.lat, from.lon), Coordinates(to.lat, to.lon))
        // no train at an end: none at the other one either
        if (fromStations.isEmpty() && toStations.isEmpty()) return fromStations to toStations
        return (if (from.isCity) fromStations else listOf(from.id)) to (if (to.isCity) toStations else listOf(to.id))
    }

    /**
     * Adds to the [known] stations those of the journeys between the centers. [CityStations.discoveredAt] does not
     * change: the discovery still comes after [refreshAfter]. A failure only leaves the stations as they are.
     */
    private suspend fun addStations(key: String, known: CityStations, from: ResolvedPlace, to: ResolvedPlace, query: PlanQuery) {
        try {
            val [fromStations, toStations] = centerJourneys(from, to, query).stations(from, to)
            val stations = known.copy(from = added(fromStations, known.from), to = added(toStations, known.to))
            if (stations != known) save(key, stations)
        } catch (e: MotisToolException) {
            logger.warn { "Stations of $key not searched again: ${e.message}" }
        }
    }

    /** The stations [found] first, as only the first ones are searched, then the [known] ones seen less recently. */
    private fun added(found: List<String>, known: List<String>?): List<String> =
        (found + known.orEmpty()).distinct().take(MAX_KNOWN_STATIONS)

    /**
     * The journeys between the centers. Whatever the transfers asked: a bus or a metro to the station is one, a direct train
     * asked (0 transfer) would not be found, nor its stations.
     */
    private suspend fun centerJourneys(from: ResolvedPlace, to: ResolvedPlace, query: PlanQuery): JourneyResult =
        gateway
            .plan(query.copy(numItineraries = maxOf(query.numItineraries ?: 0, DISCOVERY_ITINERARIES), maxTransfers = null))
            .toDto()
            .fromMainLineStations(from.cityCenter(), to.cityCenter())

    private suspend fun planPairs(from: ResolvedPlace, to: ResolvedPlace, query: PlanQuery, pairs: List<StationPair>): JourneyResult {
        val fromCity = from.cityCenter()
        val toCity = to.cityCenter()
        // sent a few at once by the gateway: Transitous answers more with a 429
        val results =
            coroutineScope {
                pairs
                    .map { pair ->
                        async {
                            pair to
                                try {
                                    Result.success(gateway.plan(query.copy(from = pair.from, to = pair.to, pageCursor = pair.cursor)))
                                } catch (e: MotisToolException) {
                                    Result.failure(e)
                                }
                        }
                    }.awaitAll()
            }
        val succeeded = results.mapNotNull { [pair, result] -> result.getOrNull()?.let { pair to it.toDto() } }
        if (succeeded.isEmpty()) throw results.first().second.exceptionOrNull()!!
        results.forEach { [pair, result] ->
            result.exceptionOrNull()?.let { logger.warn { "Journeys from ${pair.from} to ${pair.to} left out: ${it.message}" } }
        }
        fun cursor(of: (JourneyResult) -> String?): String? =
            succeeded
                .mapNotNull { [pair, journeys] -> of(journeys)?.let { pair.copy(cursor = it) } }
                .takeIf { it.isNotEmpty() }
                ?.let { StationPairsCursor(it).encode() }
        return JourneyResult(
            from = PlaceDto(from.name, from.lat, from.lon),
            to = PlaceDto(to.name, to.lat, to.lon),
            // cut too: a journey from a station may take a local train to another one (e.g. Montparnasse to Massy)
            itineraries = succeeded.flatMap { [_, journeys] -> journeys.fromMainLineStations(fromCity, toCity).itineraries }.merged(),
            direct = emptyList(),
            nextPageCursor = cursor { it.nextPageCursor },
            previousPageCursor = cursor { it.previousPageCursor },
        )
    }

    /** A failure of the store only costs a discovery: the journeys are still searched. */
    private suspend fun load(key: String): CityStations? =
        try {
            store.get(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Stations of $key not read: ${e.message}" }
            null
        }

    private suspend fun save(key: String, stations: CityStations) {
        try {
            store.put(key, stations)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Stations of $key not saved: ${e.message}" }
        }
    }

    companion object {
        /** Itineraries between the centers of a discovery: several trains, from several stations. */
        const val DISCOVERY_ITINERARIES: Int = 10

        /** Searches of the journeys between two cities (pairs of stations). */
        const val MAX_STATION_PAIRS: Int = 4

        /** Stations of each city at most, the most used first. */
        private const val MAX_STATIONS: Int = 3

        /** Stations of each city kept at most: the least recently seen are dropped. */
        private const val MAX_KNOWN_STATIONS: Int = 10

        private val random: SecureRandom = SecureRandom()

        /** True for one call in 100 on average, whatever the Lambda instance: no state to share. */
        val ONE_IN_100: () -> Boolean = { random.nextInt(100) == 0 }

        /**
         * Pairs of the most used stations of each city, at most [MAX_STATION_PAIRS]: a station of the city with the
         * most is dropped while there are too many (3 × 3 → 2 × 3 → 2 × 2).
         */
        fun stationPairs(from: List<String>, to: List<String>): List<Pair<String, String>> {
            var fromStations = from.take(MAX_STATIONS)
            var toStations = to.take(MAX_STATIONS)
            while (fromStations.size * toStations.size > MAX_STATION_PAIRS) {
                if (fromStations.size >= toStations.size) fromStations = fromStations.dropLast(1) else toStations = toStations.dropLast(1)
            }
            return fromStations.flatMap { f -> toStations.map { t -> f to t } }
        }

        /** The center of a city, whose journeys are cut at its stations; null for a station. */
        private fun ResolvedPlace.cityCenter(): Coordinates? = Coordinates(lat, lon).takeIf { isCity }
    }
}

/** A pair of stations, with the MOTIS cursor of its journeys ([cursor] null: the first page). */
@Serializable
data class StationPair(val from: String, val to: String, val cursor: String? = null)

/**
 * Cursor of the journeys between two cities: the cursor of each pair of stations, encoded with the prefix [PREFIX] to
 * tell it from a MOTIS cursor.
 */
@Serializable
data class StationPairsCursor(val pairs: List<StationPair>) {
    fun encode(): String = PREFIX + Base64.UrlSafe.encode(Json.encodeToString(serializer(), this).encodeToByteArray())

    companion object {
        private const val PREFIX: String = "stations:"

        /** True for a cursor of the pairs of stations, false for a cursor of MOTIS. */
        fun isStationPairs(cursor: String): Boolean = cursor.startsWith(PREFIX)

        /**
         * The cursor of the pairs of stations, null for another cursor (of MOTIS). A cursor comes from the caller: more
         * pairs than [CityJourneys.MAX_STATION_PAIRS] would make as many concurrent MOTIS calls, it is refused.
         */
        fun decode(cursor: String): StationPairsCursor? {
            if (!isStationPairs(cursor)) return null
            return try {
                Json.decodeFromString(serializer(), Base64.UrlSafe.decode(cursor.removePrefix(PREFIX)).decodeToString())
                    .takeIf { it.pairs.size in 1..CityJourneys.MAX_STATION_PAIRS }
            } catch (e: IllegalArgumentException) {
                null
            } ?: throw MotisToolException("Invalid argument: 'pageCursor' is not a cursor returned by plan_journey")
        }
    }
}
