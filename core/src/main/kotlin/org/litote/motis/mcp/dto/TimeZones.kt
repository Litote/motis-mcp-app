package org.litote.motis.mcp.dto

/**
 * Time zone of a place by its country and position, for the places whose stops have none in MOTIS (a city far from the
 * stops of the feeds). From the main city of each time zone of the IANA database, and other large cities of the countries
 * with several ones: exact in the countries with a single time zone, the zone of the nearest of these cities in the others.
 * Read from `timezones/zones.tsv`.
 */
class TimeZones(tsv: String) {
    private class Zone(val lat: Double, val lon: Double, val countries: List<String>, val id: String)

    private val zones: List<Zone> =
        tsv.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
            .filter { it.size == 4 }
            .map { Zone(it[0].toDouble(), it[1].toDouble(), it[2].split(','), it[3]) }
            .toList()

    /** The time zone of [lat], [lon] in [country] (ISO 3166-1 alpha-2, null when unknown); null without any zone. */
    fun at(lat: Double, lon: Double, country: String?): String? =
        zones.filter { country != null && country.uppercase() in it.countries }.ifEmpty { zones }
            .minByOrNull { distanceKm(it.lat, it.lon, lat, lon) }?.id

    companion object {
        /** The zones of the resources; none when missing (a native image built without them). */
        val default: TimeZones by lazy {
            TimeZones(TimeZones::class.java.getResourceAsStream("/timezones/zones.tsv")?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty())
        }
    }
}
