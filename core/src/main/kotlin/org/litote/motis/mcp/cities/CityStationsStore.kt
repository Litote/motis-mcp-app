package org.litote.motis.mcp.cities

import kotlin.time.Instant

/**
 * Stop ids of the stations of the journeys between two cities, most used first: [from] in the city of departure, [to]
 * in the city of arrival (e.g. Paris Montparnasse and Massy TGV, then Nantes). [discoveredAt]: when they were found from
 * the journeys between the city centers.
 */
data class CityStations(val from: List<String>, val to: List<String>, val discoveredAt: Instant)

/** Stations of the journeys between two cities, by key of the pair of cities (see [CityJourneys]). */
interface CityStationsStore {
    suspend fun get(key: String): CityStations?

    suspend fun put(key: String, stations: CityStations)
}

/** Stations kept by the process (or the warm Lambda instance): at most [maxSize] pairs, the least recently used evicted. */
class InMemoryCityStationsStore(private val maxSize: Int = 1000) : CityStationsStore {
    private val entries: LinkedHashMap<String, CityStations> =
        object : LinkedHashMap<String, CityStations>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CityStations>): Boolean = size > maxSize
        }

    override suspend fun get(key: String): CityStations? = synchronized(entries) { entries[key] }

    override suspend fun put(key: String, stations: CityStations) {
        synchronized(entries) { entries[key] = stations }
    }
}
