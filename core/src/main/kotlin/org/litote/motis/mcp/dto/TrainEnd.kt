package org.litote.motis.mcp.dto

import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg

/**
 * Some feeds give a train stops after its announced destination: the Frecciarossa 6105 of the Italian Trenitalia feed,
 * Paris to Marseille-Saint-Charles, goes back to Lyon-Saint Exupery after Marseille (November 2026), in its trip and in
 * the next stops of its departures. These stops end at the first one named as its [headsign], unless the last one is
 * (the train ends at its destination). Names compared without case, spaces and punctuation, as given by the same feed.
 */
internal fun <T> List<T>.untilHeadsign(headsign: String?, name: (T) -> String): List<T> {
    val destination = headsign?.let(::nameKey)?.takeIf { it.isNotEmpty() } ?: return this
    if (isEmpty() || nameKey(name(last())) == destination) return this
    val end = indexOfFirst { nameKey(name(it)) == destination }
    return if (end < 0) this else subList(0, end + 1)
}

private fun nameKey(name: String): String = name.lowercase().filter(Char::isLetterOrDigit)

/**
 * The legs of [following], the next trips of the same vehicle, this train goes on with to its announced destination: none when
 * it stops there already, or when none of them does. A headsign may tell the two parts of a train ("Vallorbe | Le Brassus").
 */
internal fun Leg.untilDestination(following: List<Leg>): List<Leg> {
    val destinations = headsign.orEmpty().split('|').map(::nameKey).filter { it.isNotEmpty() }.toSet()
    fun Leg.reaches() = (intermediateStops.orEmpty() + to).any { nameKey(it.name) in destinations }
    if (reaches()) return emptyList()
    val last = following.indexOfFirst { it.reaches() }
    return following.subList(0, last + 1)
}

/** The legs of trains of this trip ending at their announced destination (see [untilHeadsign]). */
internal fun Itinerary.endingAtHeadsigns(): Itinerary {
    val ended = legs.map { it.endingAtHeadsign() }
    if (ended == legs) return this
    val end = ended.last().endTime
    return copy(legs = ended, endTime = end, duration = (end - startTime).inWholeSeconds)
}

/**
 * This leg of a train ending at its announced destination (see [untilHeadsign]): the stop of the destination becomes its
 * end, its path is cut there.
 */
internal fun Leg.endingAtHeadsign(): Leg {
    if (tripId == null || mode !in TRAINS) return this
    val stops = listOf(from) + intermediateStops.orEmpty() + to
    // after the stop of departure: a circular train leaves from its destination
    val kept = listOf(from) + stops.drop(1).untilHeadsign(headsign) { it.name }
    if (kept.size == stops.size) return this
    val end = kept.last()
    val precision = legGeometry.precision.toInt()
    val points = PolylineCodec.decode(legGeometry.points, precision)
    val endPoint = LegGeometry.stopPoints(points, kept.map { it.lat to it.lon }).lastOrNull()
    val path = if (endPoint == null) points else points.subList(0, endPoint + 1)
    val endTime = end.arrival ?: end.scheduledArrival ?: endTime
    return copy(
        to = end,
        intermediateStops = kept.subList(1, kept.lastIndex),
        endTime = endTime,
        scheduledEndTime = end.scheduledArrival ?: scheduledEndTime,
        duration = (endTime - startTime).inWholeSeconds,
        distance = null,
        legGeometry = legGeometry.copy(points = PolylineCodec.encode(path, precision), length = path.size.toLong()),
    )
}
