package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val NAVY: String = "#14284b"
private const val INK: String = "#1b1f2a"
private const val GREY: String = "#5a6275"
private const val GREEN: String = "#0a7a35"
private const val RED: String = "#c8102e"

/**
 * Board of a British railway station, like the live departures of National Rail (ui/src/boards/nationalRail.ts): navy on
 * white, the columns Time, Destination, Plat, Expected ("On time" in green, the expected time or "Cancelled" in red), the
 * stops and the operator below the destination.
 */
internal class NationalRailBoard(image: DeparturesImage) :
    CountryBoardImage(image, BoardColors(paper = "#ffffff", ink = INK, band = NAVY, bandText = "#ffffff", bandSecondary = "#c9d3e6"), rowUnits = 4.0) {
    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index > 0) rect(side, top, width - side * 2, 1.0, "#d5d9e2")
        val trip = tripEnd(st)
        val stops = trip.via.joinToString(", ") { it.name }
        // the destination, its stops and the operator, one under the other
        val small = u * 0.72
        val operator = agency(st)
        val lines = listOf(u) + listOf(stops, operator).filter { it.isNotBlank() }.map { small }
        val blockTop = top + (rowHeight - lines.sumOf { it * 1.25 }) / 2
        val baselines = lines.runningFold(blockTop) { y, size -> y + size * 1.25 }.zip(lines) { y, size -> y + size }
        val first = baselines.first()

        text(side, first, scheduled(st), TextStyle(u, NAVY, bold = true))
        dayShift(st)?.let { text(side, first + small * 1.4, it, TextStyle(small, GREY, bold = true)) }

        // the expected time at the right, the platform before it
        val expectedWidth = u * 5.5
        val delay = delay(st)
        val expected =
            when {
                st.cancelled -> t("departures.cancelled") to TextStyle(u, RED, bold = true)
                delay > 0 -> (time(st.time) ?: "--:--") to TextStyle(u, RED, bold = true)
                st.realTime -> t("departures.onTime") to TextStyle(u, GREEN, bold = true)
                theoretical(st) -> t("departures.theoretical") to TextStyle(u * 0.7, GREY)
                else -> null
            }
        expected?.let { (value, style) -> text(right, first, value.replaceFirstChar { it.uppercaseChar() }, style, anchor = Anchor.END, maxWidth = expectedWidth) }
        val plat = right - expectedWidth - u * 0.5 - u
        st.track?.takeIf { it.isNotBlank() }?.let { text(plat, first, it, TextStyle(u, NAVY, bold = true), anchor = Anchor.MIDDLE, maxWidth = u * 2) }

        val x = side + maxOf(u * 3, Fonts.bold.width("00:00", u)) + u * 0.5
        val end = plat - u - u * 0.5
        label(x, first, trip.label, TextStyle(u, INK, bold = true), end, struck = st.cancelled)
        var line = 1
        if (stops.isNotBlank()) text(x, baselines[line++], stops, TextStyle(small, GREY), maxWidth = end - x)
        if (operator.isNotBlank()) text(x, baselines[line], operator, TextStyle(small, GREY), maxWidth = end - x)
    }
}
