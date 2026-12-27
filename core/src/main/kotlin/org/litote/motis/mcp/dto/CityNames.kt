package org.litote.motis.mcp.dto

import kotlin.math.cos
import kotlin.math.hypot

/**
 * Cities with their name in each language of [STATION_LANGUAGES], for the ones [StationNames] has no station of ("Praha",
 * "København"). Read from `stations/cities.tsv`, written by hand: see its README.
 */
class CityNames(tsv: String) {
    private class City(val lat: Double, val lon: Double, locals: List<String>, val names: List<String>) {
        val localName: String = locals.first()
        val local: Set<String> = locals.map(::normalizeName).toSet()
        val all: Set<String> = local + names.map(::normalizeName)
    }

    private val cities: List<City> =
        tsv.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
            // lat, lon, local names, then a name per language
            .filter { it.size == 3 + STATION_LANGUAGES.size }
            .map { City(it[0].toDouble(), it[1].toDouble(), it[2].split('|'), it.drop(3)) }
            .toList()

    private val byName: Map<String, List<City>> = cities.flatMap { c -> c.all.map { it to c } }.groupBy({ it.first }, { it.second })

    private val maxWords: Int = byName.keys.maxOfOrNull { it.count { c -> c == ' ' } + 1 } ?: 0

    /** Number of cities. */
    val size: Int get() = cities.size

    /**
     * [name] of a stop with its city, when it begins with one, in the language at [index] of [STATION_LANGUAGES]
     * ("Praha hl.n." -> "Prague hl.n.", "Praha-Holešovice" -> "Prague-Holešovice"), null for the other stops. With
     * coordinates, the city must be there, and may be written in any language ("Warsaw West"). Without, only its local
     * name is known: "Lisbon Street" is not in Lisbon.
     */
    fun localize(name: String, lat: Double?, lon: Double?, index: Int): String? {
        // the city ends at the end of a word: at the first character that is not a letter nor a digit after it
        val ends = (1..name.length).filter { i -> name[i - 1].isLetterOrDigit() && (i == name.length || !name[i].isLetterOrDigit()) }
        for (end in ends.take(maxWords).reversed()) {
            val prefix = normalizeName(name.substring(0, end))
            val city = byName[prefix]?.firstOrNull { if (lat != null && lon != null) it.isNear(lat, lon) else prefix in it.local } ?: continue
            // the feed's spelling is kept unless the city has another name in the language
            return if (normalizeName(city.names[index]) == prefix) null else city.names[index] + name.substring(end)
        }
        return null
    }

    /** The local name of the city named [text] in another language ("Varsovie" -> "Warszawa"), null for the others. */
    fun local(text: String): String? {
        val name = normalizeName(text)
        ENGLISH_CITIES[name]?.let { return it }
        return byName[name]?.singleOrNull()?.takeIf { name !in it.local }?.localName
    }

    private fun City.isNear(lat: Double, lon: Double): Boolean =
        hypot((this.lat - lat) * METERS_PER_DEGREE, (this.lon - lon) * METERS_PER_DEGREE * cos(Math.toRadians(lat))) <= RADIUS_M

    private companion object {
        const val METERS_PER_DEGREE: Double = 111_320.0

        /** Cities searched by their name in another language, whose stops are not translated (see README.md): "London Road". */
        val ENGLISH_CITIES: Map<String, String> =
            mapOf("londres" to "London", "londra" to "London", "londen" to "London", "edimbourg" to "Edinburgh", "edimburgo" to "Edinburgh", "dublino" to "Dublin")

        /** Distance (m) between a stop of a city and its center. */
        const val RADIUS_M: Double = 30_000.0
    }
}
