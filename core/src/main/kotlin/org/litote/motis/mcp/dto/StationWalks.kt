package org.litote.motis.mcp.dto

import java.time.Duration
import java.time.Instant

/** Distance between two stops of one station, e.g. the metro and RER stop of Paris Gare de Lyon and its Hall 1 - 2: 181 m. */
private const val STATION_STOPS_KM: Double = 0.5

/**
 * The journeys without the walks between two stops of the same station at their ends: asked from Paris Gare de Lyon, the
 * place found is the stop of the metro and RER, and the TGV leaves from the stop "Paris Gare de Lyon Hall 1 - 2" of the
 * SNCF feed, 181 m away. The itinerary then starts with the train: the traveler asked for the station, not for the RER.
 * Only when the end asked is a stop ([fromStop], [toStop]): from an address, the walk is a real one. The stops are of the
 * same station when they are close and the name of one is in the name of the other (see [isNameIn]).
 */
fun JourneyResult.withoutWalksInStations(fromStop: Boolean, toStop: Boolean): JourneyResult {
    if (!fromStop && !toStop) return this
    val trimmed = itineraries.map { it.withoutWalksInStations(fromStop, toStop) }
    return if (trimmed.indices.all { trimmed[it] === itineraries[it] }) this else copy(itineraries = trimmed)
}

private fun ItineraryDto.withoutWalksInStations(fromStop: Boolean, toStop: Boolean): ItineraryDto {
    val dropFirst = fromStop && legs.size > 1 && legs.first().isWalkInStation()
    val dropLast = toStop && legs.size > 1 + (if (dropFirst) 1 else 0) && legs.last().isWalkInStation()
    if (!dropFirst && !dropLast) return this
    val kept = legs.subList(if (dropFirst) 1 else 0, if (dropLast) legs.size - 1 else legs.size)
    val start = kept.first().startTime
    val end = kept.last().endTime
    return copy(startTime = start, endTime = end, durationSeconds = Duration.between(Instant.parse(start), Instant.parse(end)).seconds, legs = kept)
}

private fun LegDto.isWalkInStation(): Boolean =
    mode == "WALK" &&
        distanceKm(from.lat, from.lon, to.lat, to.lon) <= STATION_STOPS_KM &&
        (isNameIn(from.name, to.name) || isNameIn(to.name, from.name))

/** True when the words of [name] are words of [other], in a row: "Gare de Lyon" is in "Paris Gare de Lyon Hall 1 - 2". */
private fun isNameIn(name: String, other: String): Boolean {
    val words = normalizeName(name)
    return words.isNotEmpty() && " ${normalizeName(other)} ".contains(" $words ")
}
