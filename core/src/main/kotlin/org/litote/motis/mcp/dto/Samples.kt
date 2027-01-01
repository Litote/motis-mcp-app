package org.litote.motis.mcp.dto

import kotlin.math.floor
import kotlin.time.Instant

/** Distance between a vehicle parked at a station and the station. */
private const val AT_STATION_KM: Double = 0.04

/** Height of the rows of stations of [atStations], in degrees of latitude: more than [AT_STATION_KM] (0.00036°). */
private const val STATION_ROW: Double = 0.0005

/** Where a shared vehicle, or a station of its provider, is; [vehicles]: those available at the station. */
class RentalPoint(val providerId: String, val lat: Double, val lon: Double, val vehicles: Int = 0)

/**
 * Whether each of the [vehicles] is parked at one of the [stations] of its provider, and counted there already: a vehicle
 * within 40 m of a station, for as many vehicles as the station has. Some feeds give them twice, without telling the station
 * of the vehicle (Citiz in Lyon: 45 stations with 54 cars, and 57 cars, 52 of them there).
 *
 * A vehicle is compared to the stations of its row of latitude and of the two next to it: around Châtelet, comparing it to
 * all of them (3.8 million pairs) took as long as decoding the 5 MB answer of MOTIS.
 */
fun atStations(vehicles: List<RentalPoint>, stations: List<RentalPoint>): List<Boolean> {
    fun row(point: RentalPoint) = floor(point.lat / STATION_ROW).toInt()
    val byRow = stations.filter { it.vehicles > 0 }.groupBy { it.providerId to row(it) }
    val left = HashMap<RentalPoint, Int>()
    return vehicles.map { vehicle ->
        val row = row(vehicle)
        val station =
            (row - 1..row + 1)
                .flatMap { byRow[vehicle.providerId to it].orEmpty() }
                .filter { (left[it] ?: it.vehicles) > 0 && distanceKm(it.lat, it.lon, vehicle.lat, vehicle.lon) <= AT_STATION_KM }
                .minByOrNull { distanceKm(it.lat, it.lon, vehicle.lat, vehicle.lon) }
        if (station != null) left[station] = (left[station] ?: station.vehicles) - 1
        station != null
    }
}

/**
 * [max] elements of this list at most, evenly spread over it, its first and last ones included: the places reached in an
 * hour, sorted by time, up to the farthest ones rather than those of the first half hour.
 */
fun <T> List<T>.sampled(max: Int): List<T> = if (size <= max) this else List(max) { this[(it.toLong() * (size - 1) / (max - 1)).toInt()] }

/** Fastest walk of a change, in meters per second: 7.2 km/h, a hurried walk. */
private const val MAX_WALK_SPEED: Double = 2.0

/** Shortest walk of a change checked: below, the time given by the feed for a change in the station. */
private const val MIN_CHECKED_WALK_METERS: Double = 150.0

/**
 * The journeys without those whose change cannot be made on foot, when others are left: 436 m in 2 min from the metro to the
 * trains of Lyon Perrache. The feeds give a time of change by stop, short, not by distance.
 */
fun JourneyResult.withoutRushedChanges(): JourneyResult {
    val feasible = itineraries.filterNot { it.hasRushedChange() }
    return if (feasible.isEmpty() || feasible.size == itineraries.size) this else copy(itineraries = feasible)
}

private fun ItineraryDto.hasRushedChange(): Boolean =
    legs.indices.any { i ->
        val walk = legs[i]
        val meters = walk.distanceMeters ?: 0.0
        val change = walk.mode == "WALK" && legs.getOrNull(i - 1)?.tripId != null && legs.getOrNull(i + 1)?.tripId != null
        // the time from a vehicle to the other, the wait included: a walk said to last 2 min may have 10 of them
        change && meters >= MIN_CHECKED_WALK_METERS && meters / seconds(legs[i - 1].endTime, legs[i + 1].startTime) > MAX_WALK_SPEED
    }

private fun seconds(from: String, to: String): Double =
    (Instant.parse(to) - Instant.parse(from)).inWholeSeconds.coerceAtLeast(1).toDouble()
