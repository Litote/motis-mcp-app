package org.litote.motis.mcp.dto

import org.litote.motis.client.client.RoutingClient
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Mode
import kotlin.math.pow

/**
 * Part of the shape of a transit leg replaced by a straight line (see [LegGeometry]): the part from the stop [from] to
 * the stop [to] of the line [line] ([routeId]) was [drawnKm] long for [directKm] between the stops, [offStop] when it did
 * not pass near one of them. The trip is left out: logged, it would tell the time of a journey searched.
 */
data class ShapeRepair(
    val line: String?,
    val routeId: String?,
    val from: String,
    val to: String,
    val drawnKm: Double,
    val directKm: Double,
    val offStop: Boolean,
)

/** Journeys with the shapes of their transit legs repaired, see [LegGeometry]: [report] receives each repaired part. */
fun RoutingClient.PlanResponseBody.withRepairedShapes(report: (ShapeRepair) -> Unit = {}): RoutingClient.PlanResponseBody =
    copy(itineraries = itineraries.map { it.withRepairedShapes(report) })

/** Itinerary with the shapes of its transit legs repaired, see [LegGeometry]: [report] receives each repaired part. */
fun Itinerary.withRepairedShapes(report: (ShapeRepair) -> Unit = {}): Itinerary = copy(legs = legs.map { it.withRepairedShape(report) })

/**
 * Transit leg with its shape repaired, see [LegGeometry]: the other legs (walk, bike...) are kept as is. [report]
 * receives each repaired part.
 */
fun Leg.withRepairedShape(report: (ShapeRepair) -> Unit = {}): Leg {
    if (tripId == null) return this
    val precision = legGeometry.precision.toInt()
    val stops = listOf(from) + intermediateStops.orEmpty() + to
    val repair = LegGeometry.repair(PolylineCodec.decode(legGeometry.points, precision), stops.map { it.lat to it.lon }) ?: return this
    val line = listOf(displayName, routeShortName).firstOrNull { !it.isNullOrBlank() }
    repair.parts.forEach {
        report(ShapeRepair(line, routeId, stops[it.from].name, stops[it.to].name, it.drawnKm, it.directKm, it.offStop))
    }
    return copy(
        legGeometry = legGeometry.copy(points = PolylineCodec.encode(repair.points, precision), length = repair.points.size.toLong()),
    )
}

/** Stops of the leg, in order: its ends and intermediate stops. */
private fun Leg.stopPoints(): List<Pair<Double, Double>> = (listOf(from) + intermediateStops.orEmpty() + to).map { it.lat to it.lon }

/** True for a transit leg drawn by straight lines from stop to stop, see [LegGeometry.isStraight]. */
fun Leg.hasStraightShape(): Boolean =
    tripId != null && LegGeometry.isStraight(PolylineCodec.decode(legGeometry.points, legGeometry.precision.toInt()), stopPoints())

/**
 * Shape of another line, lent to the legs drawn straight: its [points], and the [modes] of the trips following it.
 *
 * Kept in memory by thousands (about a million points for the lines around a large station): the points are stored as
 * millionths of a degree (see [PolylineCodec.decodeMicroDegrees]), 8 bytes a point instead of about 50 for pairs of
 * boxed doubles, and decoded when read.
 */
class LineShape(private val coordinates: IntArray, val modes: Set<Mode>) {
    /** Number of [points]. */
    val size: Int get() = coordinates.size / 2

    val points: List<Pair<Double, Double>> =
        object : AbstractList<Pair<Double, Double>>(), RandomAccess {
            override val size: Int get() = this@LineShape.size

            // out of bounds: the index of the array is too
            override fun get(index: Int): Pair<Double, Double> =
                coordinates[2 * index] / MICRO_DEGREES to coordinates[2 * index + 1] / MICRO_DEGREES
        }

    companion object {
        private val MICRO_DEGREES: Double = 10.0.pow(PolylineCodec.MICRO_DEGREES_PRECISION)

        /** Shape of the encoded [polyline] (Google format, see [PolylineCodec]) followed by trips in the [modes]. */
        fun decode(polyline: String, precision: Int, modes: Set<Mode>): LineShape =
            LineShape(PolylineCodec.decodeMicroDegrees(polyline, precision), modes)
    }
}

/**
 * Transit leg drawn straight (see [hasStraightShape]) with the part of one of the [shapes] of other lines serving its
 * stops instead, see [LegGeometry.borrow]: only the shapes of lines on the same tracks (see [LegGeometry.sameTracks]),
 * a train does not follow a coach on the road. Kept as is when none serves its stops.
 */
fun Leg.withBorrowedShape(shapes: List<LineShape>): Leg {
    val paths = shapes.filter { LegGeometry.sameTracks(mode, it.modes) }.map { it.points }
    val points = LegGeometry.borrow(stopPoints(), paths) ?: return this
    val precision = legGeometry.precision.toInt()
    return copy(legGeometry = legGeometry.copy(points = PolylineCodec.encode(points, precision), length = points.size.toLong()))
}

/**
 * Repairs the shape of a transit leg: the shapes of the feeds (`shapes.txt`) or matched by MOTIS on the OpenStreetMap
 * rails are sometimes wrong, e.g. the RER A from Gare de Lyon to La Défense drawn via Saint-Denis (25 km for 12 km) in
 * the IDFM feed of November 2026.
 *
 * The geometry is cut at the stops of the leg (its ends and intermediate stops, in order): a part between two stops
 * is replaced by a straight line between them when it does not pass near them or is much longer than their distance.
 */
internal object LegGeometry {
    /** A stop farther than this from the geometry is not served by it. */
    private const val MAX_STOP_DISTANCE_KM: Double = 0.5

    /**
     * A part is a detour when longer than [DETOUR_RATIO] times the distance of its stops plus [DETOUR_SLACK_KM]: high
     * enough to keep the real loops of mountain railways (e.g. Bergün -> Preda, about 2.5 times the distance).
     */
    private const val DETOUR_RATIO: Double = 3.0
    private const val DETOUR_SLACK_KM: Double = 1.5

    /** Part replaced between the stops of indexes [from] and [to], see [ShapeRepair]. */
    data class Part(val from: Int, val to: Int, val drawnKm: Double, val directKm: Double, val offStop: Boolean)

    /** Repaired geometry: its [points], and the [parts] replaced. */
    class Repair(val points: List<Pair<Double, Double>>, val parts: List<Part>)

    /** Repair of the geometry of the [points] serving the [stops], null when the geometry is kept as is. */
    fun repair(points: List<Pair<Double, Double>>, stops: List<Pair<Double, Double>>): Repair? {
        if (points.size < 2 || stops.size < 2) return null
        val matches = matchStops(points, stops)
        val indexes = matches.map { it.index }
        val far = matches.map { it.distanceKm > MAX_STOP_DISTANCE_KM }
        val parts = mutableListOf<Part>()
        val result = mutableListOf<Pair<Double, Double>>()
        for (s in 0 until stops.lastIndex) {
            val part = points.subList(indexes[s], indexes[s + 1] + 1)
            val direct = distance(stops[s], stops[s + 1])
            val drawn = length(part)
            val offStop = far[s] || far[s + 1]
            val bad = offStop || drawn > direct * DETOUR_RATIO + DETOUR_SLACK_KM
            if (bad) parts += Part(s, s + 1, drawn, direct, offStop)
            val segment = if (bad) listOf(stops[s], stops[s + 1]) else part
            // the first point of a part is the last one of the previous part
            result += if (result.isEmpty()) segment else segment.drop(1)
        }
        if (parts.isEmpty()) return null
        // keeps the walk from/to the platform drawn before the first and after the last stop
        return Repair(points.subList(0, indexes.first()) + result + points.subList(indexes.last() + 1, points.size), parts)
    }

    /**
     * A leg drawn straight is shorter than this: below, the straight line is close to the rails (and the search of
     * another shape not worth it).
     */
    private const val MIN_STRAIGHT_KM: Double = 2.0

    /**
     * Farther than this from a shape, the first or last stop of a leg is not served by it: farther than the
     * intermediate stops, as the point of a large station may be far from its platforms (e.g. 450 m at Paris
     * Montparnasse).
     */
    private const val MAX_END_DISTANCE_KM: Double = 0.75

    /**
     * A shape with a segment longer than this is itself drawn from stop to stop (e.g. the coach 931 of BreizhGo from
     * Brest to Quimper in November 2026, 3 points for 60 km): it has nothing to lend. The shapes matched on the
     * OpenStreetMap rails or roads have points every few hundred meters.
     */
    private const val MAX_SEGMENT_KM: Double = 5.0

    /** Modes of the trains, running on the same rails. */
    private val RAIL_MODES: Set<Mode> =
        setOf(Mode.RAIL, Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL, Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL, Mode.SUBURBAN)

    /** Modes of the buses and coaches, running on the same roads. */
    private val ROAD_MODES: Set<Mode> = setOf(Mode.BUS, Mode.COACH)

    /** Modes running on the same tracks as the [mode] (rails, roads...), the [mode] included. */
    fun tracks(mode: Mode): Set<Mode> = listOf(RAIL_MODES, ROAD_MODES).firstOrNull { mode in it } ?: setOf(mode)

    /** True when a leg in the [mode] runs on the same tracks as one of the [modes] of a line (rails, roads...). */
    fun sameTracks(mode: Mode, modes: Set<Mode>): Boolean {
        val tracks = tracks(mode)
        return modes.any { it in tracks }
    }

    /**
     * True when the [points] serving the [stops] are straight lines from stop to stop (no more points than stops), at
     * least [MIN_STRAIGHT_KM] long: the trips of the feeds without shapes that MOTIS does not match on the rails, e.g.
     * the TER BreizhGo from Paris Montparnasse in November 2026.
     */
    fun isStraight(points: List<Pair<Double, Double>>, stops: List<Pair<Double, Double>>): Boolean =
        points.size in 2..stops.size && length(points) >= MIN_STRAIGHT_KM

    /**
     * Shape of a leg drawn straight, serving its [stops] (see [isStraight]): the shortest part of the [paths] (shapes of
     * other lines, in either direction) passing near all its stops in order, without detour between two of them; its
     * first and last points are the stops. Null when none does.
     */
    fun borrow(stops: List<Pair<Double, Double>>, paths: List<List<Pair<Double, Double>>>): List<Pair<Double, Double>>? {
        if (stops.size < 2) return null
        return paths
            .asSequence()
            // straight shapes have nothing to lend (see also [MAX_SEGMENT_KM]); a path not passing near both ends is not
            // searched further
            .filter { path -> path.size > stops.size && path.passesNear(stops.first()) && path.passesNear(stops.last()) }
            .flatMap { sequenceOf(it, it.asReversed()) }
            .mapNotNull { cut(it, stops) }
            .minByOrNull { length(it) }
    }

    private fun List<Pair<Double, Double>>.passesNear(stop: Pair<Double, Double>) = any { distance(it, stop) <= MAX_END_DISTANCE_KM }

    /** Part of the [path] serving the [stops] in order without detour (see [borrow]), null when it does not. */
    private fun cut(path: List<Pair<Double, Double>>, stops: List<Pair<Double, Double>>): List<Pair<Double, Double>>? {
        val matches = matchStops(path, stops)
        val served =
            matches.withIndex().all { (i, match) ->
                match.distanceKm <= if (i == 0 || i == matches.lastIndex) MAX_END_DISTANCE_KM else MAX_STOP_DISTANCE_KM
            }
        if (!served || matches.first().index >= matches.last().index) return null
        val detour =
            (0 until stops.lastIndex).any { s ->
                val part = path.subList(matches[s].index, matches[s + 1].index + 1)
                length(part) > distance(stops[s], stops[s + 1]) * DETOUR_RATIO + DETOUR_SLACK_KM
            }
        if (detour) return null
        val part = path.subList(matches.first().index, matches.last().index + 1)
        if (part.zipWithNext().any { (a, b) -> distance(a, b) > MAX_SEGMENT_KM }) return null
        return listOf(stops.first()) + part + stops.last()
    }

    /** Index of the point of the [points] closest to each of the [stops], in their order (see [matchStops]). */
    fun stopPoints(points: List<Pair<Double, Double>>, stops: List<Pair<Double, Double>>): List<Int> =
        if (points.isEmpty()) emptyList() else matchStops(points, stops).map { it.index }

    /** Closest point of a stop: its [index] in the points, at [distanceKm]. */
    private class StopMatch(val index: Int, val distanceKm: Double)

    /** Closest point of each of the [stops], in their order: a stop is searched from the point of the previous one. */
    private fun matchStops(points: List<Pair<Double, Double>>, stops: List<Pair<Double, Double>>): List<StopMatch> {
        var start = 0
        return stops.map { stop ->
            val index = (start..points.lastIndex).minBy { distance(points[it], stop) }
            start = index
            StopMatch(index, distance(points[index], stop))
        }
    }

    private fun distance(a: Pair<Double, Double>, b: Pair<Double, Double>) = distanceKm(a.first, a.second, b.first, b.second)

    private fun length(points: List<Pair<Double, Double>>) = points.zipWithNext { a, b -> distance(a, b) }.sum()
}
