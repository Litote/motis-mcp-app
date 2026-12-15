package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val BLUE: String = "#003082"
private const val YELLOW: String = "#ffc917"
private const val WHITE: String = "#ffffff"
private const val PALE: String = "#c3cde6"
private const val LATE: String = "#ff7a6b"

/**
 * Board of a Dutch railway station, like the departure screens of the NS stations (ui/src/boards/ns.ts): white on the
 * blue of the NS, the columns Vertrek, Naar, Spoor, Trein, the track on the yellow of the NS, the delays under the time
 * ("+5").
 */
internal class NsBoard(image: DeparturesImage) :
    CountryBoardImage(image, BoardColors(paper = BLUE, ink = WHITE, band = YELLOW, bandText = BLUE, bandSecondary = BLUE), rowUnits = 2.9) {
    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index > 0) rect(side, top, width - side * 2, 1.0, "#33599b")
        val center = top + rowHeight / 2
        val (first, second) = twoLines(top, u, u * 0.72)

        // the time, the day of a train of another day and its delay below it
        val delay = delay(st)
        val below = listOfNotNull(dayShift(st)?.let { it to PALE }, if (!st.cancelled && delay > 0) "+$delay" to LATE else null)
        text(side, if (below.isEmpty()) middle(top, u) else first, scheduled(st), TextStyle(u, WHITE, bold = true))
        var belowX = side
        below.forEach { (value, color) -> belowX += text(belowX, second, value, TextStyle(u * 0.75, color, bold = true)) + u * 0.3 }

        // the type of train ("Intercity", "Sprinter", "ICE") and its operator, at the right
        val trein = right - u * 5
        // without an operator, the type alone centered in the row
        val operator = agency(st)
        val (type, agencyBaseline) = if (operator.isBlank()) middle(top, u * 0.78) to null else twoLines(top, u * 0.78, u * 0.68)
        text(trein, type, category(st) ?: st.line, TextStyle(u * 0.78, WHITE, bold = true), maxWidth = u * 5)
        agencyBaseline?.let { text(trein, it, operator, TextStyle(u * 0.68, PALE), maxWidth = u * 5) }

        // the track on yellow before it
        val spoor = trein - u * 0.5
        st.track?.takeIf { it.isNotBlank() }?.let {
            box(spoor - u * 1.25, center, it, TextStyle(u * 1.05, BLUE, bold = true), YELLOW, BoxSize(u * 2, minWidth = u * 2.5, maxWidth = u * 2.5), anchor = Anchor.MIDDLE)
        }

        val x = side + maxOf(u * 3, Fonts.bold.width("00:00", u)) + u * 0.5
        val end = spoor - u * 2.5 - u * 0.5
        val trip = tripEnd(st)
        val via = trip.via.joinToString(", ") { it.name }
        val status =
            when {
                st.cancelled -> Mark(t("departures.cancelled"), TextStyle(u * 0.72, WHITE, bold = true), fill = "#db0029")
                theoretical(st) -> Mark(t("departures.theoretical"), TextStyle(u * 0.7, PALE))
                else -> null
            }
        label(x, if (via.isEmpty()) middle(top, u) else first, trip.label, TextStyle(u, WHITE, bold = true), end, listOfNotNull(status), struck = st.cancelled)
        if (via.isNotEmpty()) text(x, second, via, TextStyle(u * 0.72, PALE), maxWidth = end - x)
    }
}
