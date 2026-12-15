package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val BLUE: String = "#003a8c"
private const val DARK: String = "#002c6b"
private const val WHITE: String = "#ffffff"
private const val PALE: String = "#c7d5ef"
private const val YELLOW: String = "#ffd500"

/**
 * Board of a Belgian railway station, like the screens of the SNCB / NMBS stations (ui/src/boards/sncb.ts): white on
 * the blue of the SNCB, a row in two darker, the type and number of the train, the delays in yellow ("+5'"), the
 * cancellations in red, the track in a white box.
 */
internal class SncbBoard(image: DeparturesImage) :
    CountryBoardImage(image, BoardColors(paper = BLUE, ink = WHITE, band = DARK, bandText = WHITE, bandSecondary = PALE), rowUnits = 2.9) {
    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index % 2 == 1) rect(0.0, top, width.toDouble(), rowHeight, DARK)
        val center = top + rowHeight / 2
        val (first, second) = twoLines(top, u, u * 0.72)
        val time = TextStyle(u, WHITE, bold = true)
        val shift = dayShift(st)
        text(side, if (shift == null) middle(top, u) else first, scheduled(st), time)
        shift?.let { text(side, second, it, TextStyle(u * 0.72, PALE, bold = true)) }

        // the type and number of a train ("IC" 1935), the badge of an S line in its color
        val trein = side + maxOf(u * 3, Fonts.bold.width("00:00", u)) + u * 0.5
        val treinWidth = u * 4
        val number = number(st)
        if (st.mode == "SUBURBAN" || number == null) {
            badge(trein, center, st, u * 1.25, treinWidth)
        } else {
            text(trein, first, category(st).orEmpty(), time, maxWidth = treinWidth)
            text(trein, second, number, TextStyle(u * 0.7, PALE), maxWidth = treinWidth)
        }

        // the track in a white box at the right
        val voie =
            st.track?.takeIf { it.isNotBlank() }?.let {
                box(right, center, it, TextStyle(u * 1.15, BLUE, bold = true), WHITE, BoxSize(u * 2, minWidth = u * 2.25, maxWidth = u * 3.5), anchor = Anchor.END)
            } ?: (u * 2.25)
        val end = right - voie - u * 0.5

        val x = trein + treinWidth + u * 0.5
        val trip = tripEnd(st)
        val via = trip.via.joinToString(" – ") { it.name }
        val delay = delay(st)
        val remark =
            when {
                st.cancelled -> Mark(t("departures.cancelled"), TextStyle(u * 0.72, WHITE, bold = true), fill = "#e2001a")
                delay > 0 -> Mark("+$delay'", TextStyle(u, YELLOW, bold = true))
                theoretical(st) -> Mark(t("departures.theoretical"), TextStyle(u * 0.7, PALE))
                else -> null
            }
        label(x, if (via.isEmpty()) middle(top, u) else first, trip.label, TextStyle(u, WHITE, bold = true), end, listOfNotNull(remark), struck = st.cancelled)
        if (via.isNotEmpty()) text(x, second, via, TextStyle(u * 0.72, PALE), maxWidth = end - x)
    }
}
