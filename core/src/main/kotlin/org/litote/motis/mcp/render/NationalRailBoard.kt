package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val AMBER: String = "#ffaa00"
private const val DIM: String = "#b87a00"

/**
 * Board of a British railway station, like the dot-matrix boards of the National Rail stations
 * (ui/src/boards/nationalRail.ts): amber on black, the columns Time, Destination, Plat, Expected ("On time", the
 * expected time, "Cancelled"), the stops and the operator below the destination.
 */
internal class NationalRailBoard(image: DeparturesImage) :
    CountryBoardImage(image, BoardColors(paper = "#000000", ink = AMBER, band = "#1a1200", bandText = AMBER, bandSecondary = DIM), rowUnits = 4.0) {
    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index > 0) polyline(listOf(side to top, right to top), "#3a2a00", 1.5, dash = 2.0)
        val trip = tripEnd(st)
        val stops = trip.via.joinToString(", ") { it.name }
        // the destination, its stops and the operator, one under the other
        val small = u * 0.72
        val operator = agency(st)
        val lines = listOf(u) + listOf(stops, operator).filter { it.isNotBlank() }.map { small }
        val blockTop = top + (rowHeight - lines.sumOf { it * 1.25 }) / 2
        val baselines = lines.runningFold(blockTop) { y, size -> y + size * 1.25 }.zip(lines) { y, size -> y + size }
        val first = baselines.first()

        text(side, first, scheduled(st), TextStyle(u, AMBER, bold = true))
        dayShift(st)?.let { text(side, first + small * 1.4, it, TextStyle(small, DIM, bold = true)) }

        // the expected time at the right, the platform before it
        val expectedWidth = u * 5.5
        val delay = delay(st)
        val expected =
            when {
                st.cancelled -> t("departures.cancelled") to TextStyle(u, AMBER, bold = true)
                delay > 0 -> (time(st.time) ?: "--:--") to TextStyle(u, AMBER, bold = true)
                st.realTime -> t("departures.onTime") to TextStyle(u, AMBER, bold = true)
                theoretical(st) -> t("departures.theoretical") to TextStyle(u * 0.7, DIM)
                else -> null
            }
        expected?.let { (value, style) -> text(right, first, value.replaceFirstChar { it.uppercaseChar() }, style, anchor = Anchor.END, maxWidth = expectedWidth) }
        val plat = right - expectedWidth - u * 0.5 - u
        st.track?.takeIf { it.isNotBlank() }?.let { text(plat, first, it, TextStyle(u, AMBER, bold = true), anchor = Anchor.MIDDLE, maxWidth = u * 2) }

        val x = side + maxOf(u * 3, Fonts.bold.width("00:00", u)) + u * 0.5
        val end = plat - u - u * 0.5
        label(x, first, trip.label, TextStyle(u, AMBER, bold = true), end, struck = st.cancelled)
        var line = 1
        if (stops.isNotBlank()) text(x, baselines[line++], stops, TextStyle(small, DIM), maxWidth = end - x)
        if (operator.isNotBlank()) text(x, baselines[line], operator, TextStyle(small, DIM), maxWidth = end - x)
    }
}
