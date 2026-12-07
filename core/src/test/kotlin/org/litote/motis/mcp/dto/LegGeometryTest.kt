package org.litote.motis.mcp.dto

import org.litote.motis.client.model.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegGeometryTest {
    private fun length(points: List<Pair<Double, Double>>) = points.zipWithNext { a, b -> distanceKm(a.first, a.second, b.first, b.second) }.sum()

    @Test
    fun `keeps a geometry passing by its stops`() {
        val points = listOf(48.80 to 2.30, 48.805 to 2.31, 48.81 to 2.32, 48.815 to 2.33, 48.82 to 2.34)
        assertNull(LegGeometry.repair(points, listOf(48.80 to 2.30, 48.81 to 2.32, 48.82 to 2.34)))
    }

    @Test
    fun `replaces a detour between two stops by a straight line`() {
        // second part goes 10 km north before reaching the last stop
        val points = listOf(48.80 to 2.30, 48.81 to 2.32, 48.90 to 2.33, 48.82 to 2.34)
        val repair = assertNotNull(LegGeometry.repair(points, listOf(48.80 to 2.30, 48.81 to 2.32, 48.82 to 2.34)))
        assertEquals(listOf(48.80 to 2.30, 48.81 to 2.32, 48.82 to 2.34), repair.points)
        val part = repair.parts.single()
        assertEquals(1 to 2, part.from to part.to)
        assertTrue(part.drawnKm > 18 && part.directKm < 2 && !part.offStop, "$part")
    }

    @Test
    fun `keeps a loop of a mountain railway`() {
        // 5 km between the stops, 12 km by the track (like the spirals of Bergün -> Preda)
        val points = listOf(48.0 to 2.0, 48.025 to 2.017, 48.05 to 2.0337, 48.025 to 2.05, 48.0 to 2.0674)
        assertTrue(length(points) > 2 * distanceKm(48.0, 2.0, 48.0, 2.0674))
        assertNull(LegGeometry.repair(points, listOf(48.0 to 2.0, 48.0 to 2.0674)))
    }

    @Test
    fun `repairs the RER A going around Paris by the north`() {
        // geometry of MOTIS (Transitous, November 2026) for a RER A from Gare de Lyon to La Défense
        val encoded = javaClass.getResource("/motis/rer-a-detour-polyline.txt")!!.readText().trim()
        val points = PolylineCodec.decode(encoded, 6)
        val stops =
            listOf(
                48.843403 to 2.376366, // Gare de Lyon
                48.861744 to 2.346977, // Châtelet - Les Halles
                48.872276 to 2.329646, // Auber
                48.874146 to 2.295169, // Charles de Gaulle - Étoile
                48.891560 to 2.238251, // La Défense
            )
        assertTrue(length(points) > 20)

        val repair = assertNotNull(LegGeometry.repair(points, stops))

        assertTrue(length(repair.points) < 14, "${length(repair.points)} km")
        assertTrue(repair.points.all { it.first < 48.895 }, "still goes north of La Défense")
        // Châtelet -> Auber, through Gare du Nord and La Plaine
        val part = repair.parts.single()
        assertEquals(1 to 2, part.from to part.to)
        assertTrue(part.drawnKm > 14 && part.directKm < 2, "$part")
    }

    @Test
    fun `tells a leg drawn straight from stop to stop`() {
        val stops = listOf(48.84 to 2.32, 48.80 to 2.14)
        assertTrue(LegGeometry.isStraight(stops, stops))
        // a curve, or a straight line too short to matter
        assertFalse(LegGeometry.isStraight(listOf(48.84 to 2.32, 48.83 to 2.25, 48.80 to 2.14), stops))
        assertFalse(LegGeometry.isStraight(listOf(48.84 to 2.32, 48.841 to 2.33), listOf(48.84 to 2.32, 48.841 to 2.33)))
    }

    @Test
    fun `borrows the shape of another line serving the stops`() {
        val stops = listOf(48.80 to 2.30, 48.81 to 2.32, 48.82 to 2.34)
        // goes on after the last stop, drawn in the other direction
        val line = listOf(48.83 to 2.36, 48.82 to 2.341, 48.815 to 2.33, 48.81 to 2.321, 48.805 to 2.31, 48.80 to 2.301)
        // passes by the ends only
        val other = listOf(48.80 to 2.30, 48.78 to 2.33, 48.82 to 2.34)

        val shape = assertNotNull(LegGeometry.borrow(stops, listOf(other, line)))

        assertEquals(listOf(48.80 to 2.30, 48.80 to 2.301, 48.805 to 2.31, 48.81 to 2.321, 48.815 to 2.33, 48.82 to 2.341, 48.82 to 2.34), shape)
    }

    @Test
    fun `borrows no shape detouring between two stops`() {
        val stops = listOf(48.80 to 2.30, 48.82 to 2.34)
        val detour = listOf(48.80 to 2.30, 48.95 to 2.32, 48.82 to 2.34)
        assertNull(LegGeometry.borrow(stops, listOf(detour)))
    }

    @Test
    fun `borrows the shape of the line N for a TER from Paris Montparnasse to Versailles Chantiers`() {
        // shape of the line N of MOTIS (Transitous, November 2026), the TER BreizhGo having none
        val encoded = javaClass.getResource("/motis/line-n-montparnasse-versailles-polyline.txt")!!.readText().trim()
        val line = PolylineCodec.decode(encoded, 6)
        val stops = listOf(48.84117 to 2.320514, 48.795826 to 2.135883)
        assertTrue(LegGeometry.isStraight(stops, stops))

        val shape = assertNotNull(LegGeometry.borrow(stops, listOf(line)))

        assertEquals(stops.first(), shape.first())
        assertEquals(stops.last(), shape.last())
        assertTrue(shape.size > 100, "${shape.size} points")
        assertTrue(length(shape) in 15.0..17.0, "${length(shape)} km")
    }

    @Test
    fun `borrows the shape of the rails, not a coach drawn from stop to stop, for a TER from Brest to Quimper`() {
        // shapes of MOTIS (Transitous, December 2026), the TER BreizhGo having none: the coach 931, 300 m in Brest
        // then straight to Quimper, and the line of the TER matched on the rails
        val coach = listOf(48.384544 to -4.481667, 48.38682 to -4.48427, 47.99677 to -4.100211)
        val encoded = javaClass.getResource("/motis/rail-brest-quimper-polyline.txt")!!.readText().trim()
        val rails = PolylineCodec.decode(encoded, 6)
        val stops = listOf(48.38762 to -4.480306, 47.994453 to -4.092103)
        assertTrue(LegGeometry.isStraight(stops, stops))

        assertNull(LegGeometry.borrow(stops, listOf(coach)))
        val shape = assertNotNull(LegGeometry.borrow(stops, listOf(coach, rails)))

        assertEquals(stops.first(), shape.first())
        assertEquals(stops.last(), shape.last())
        assertTrue(shape.size > 1000, "${shape.size} points")
    }

    @Test
    fun `tells the lines on the same tracks`() {
        assertTrue(LegGeometry.sameTracks(Mode.REGIONAL_RAIL, setOf(Mode.SUBURBAN)))
        assertTrue(LegGeometry.sameTracks(Mode.BUS, setOf(Mode.TRAM, Mode.COACH)))
        assertTrue(LegGeometry.sameTracks(Mode.TRAM, setOf(Mode.TRAM)))
        assertFalse(LegGeometry.sameTracks(Mode.REGIONAL_RAIL, setOf(Mode.BUS, Mode.COACH)))
        assertFalse(LegGeometry.sameTracks(Mode.SUBWAY, setOf(Mode.RAIL)))
        // a shape whose lines are unknown
        assertFalse(LegGeometry.sameTracks(Mode.RAIL, emptySet()))
    }
}
