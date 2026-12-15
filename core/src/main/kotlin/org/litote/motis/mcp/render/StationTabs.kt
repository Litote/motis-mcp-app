package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StationLineDto

/**
 * The tabs of the board of a railway station, as the view of the departures makes them (ui/src/shared/stationTabs.ts):
 * its trains (long-distance and regional), each line of Île-de-France (RER, Transilien), its metros, trams and buses.
 * The view opens on the first one: the image draws it too.
 */
internal object StationTabs {
    /** A tab: the departures of its [modes], and of its [lines] only when not null (arguments of the departures tool). */
    data class Tab(val modes: List<String>, val lines: List<String>? = null)

    private val LONG_DISTANCE: List<String> = listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL")
    private val REGIONAL: List<String> = listOf("REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")
    private val TRAINS: List<String> = LONG_DISTANCE + REGIONAL
    private val SUBWAY: List<String> = listOf("SUBWAY", "METRO")
    private val TRAM: List<String> = listOf("TRAM")
    private val BUS: List<String> = listOf("BUS", "COACH")

    private val IDF_NETWORK: Regex = Regex("\\b(RER|Transilien)\\b", RegexOption.IGNORE_CASE)

    /** The tab the view opens on: null when the station has a single tab (no tabs in the view). */
    fun first(lines: List<StationLineDto>): Tab? = tabs(lines).takeIf { it.size > 1 }?.first()

    /** The tabs, in the order of the boards of the SNCF stations. */
    fun tabs(lines: List<StationLineDto>): List<Tab> {
        val trains = linkedSetOf<String>()
        // the lines of Île-de-France (their pictogram), a tab each, by label; the same line may be in two feeds
        val idf = sortedMapOf<String, Tab>()
        val idfLines = mutableSetOf<String>()
        for (line in lines.filter { it.mode in TRAINS }) {
            if (line.mode !in REGIONAL || line.train?.pictogram == null) {
                trains += line.line
            } else if (idfLines.add(line.line)) {
                idf[label(line)] = Tab(REGIONAL, listOf(line.line))
            }
        }
        fun has(modes: List<String>) = lines.any { it.mode in modes }
        return buildList {
            // long-distance and regional trains together, without the lines of Île-de-France (their own tabs)
            if (trains.isNotEmpty()) add(Tab(TRAINS, trains.toList().takeIf { idf.isNotEmpty() }))
            addAll(idf.values)
            if (has(SUBWAY)) add(Tab(SUBWAY))
            if (has(TRAM)) add(Tab(TRAM))
            if (has(BUS)) add(Tab(BUS))
        }
    }

    /** "RER A", "Transilien R": the agency names the network of the lines of Île-de-France. */
    private fun label(line: StationLineDto): String = IDF_NETWORK.find(line.agency)?.let { "${it.groupValues[1]} ${line.line}" } ?: line.line
}
