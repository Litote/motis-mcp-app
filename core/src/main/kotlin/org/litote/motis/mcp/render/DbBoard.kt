package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val INK: String = "#000000"
private const val WHITE: String = "#ffffff"
private const val RED: String = "#c50014"

/** Long-distance trains (high speed, intercity, night trains): in red. */
internal val LONG_DISTANCE_MODES: Set<String> = setOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL")

private val LEADING_ZEROS: Regex = Regex("^0+(?=\\d)")

/** The number of a German train without its leading zeros ("546" for "0546"), as on the boards of the Deutsche Bahn. */
internal fun dbTrainNumber(number: String): String = number.replace(LEADING_ZEROS, "")

/** A category alone ("ICE", "IC"), named by the train number, as in the view: ASCII letters only. */
private val BARE_CATEGORY: Regex = Regex("^[A-Za-z]+$")

private val CATEGORY_AND_LINE: Regex = Regex("^([A-Za-zÄÖÜäöü]+)(\\d+)$")

/**
 * Board of a German railway station, like the timetables posted at the stations of the Deutsche Bahn
 * (ui/src/boards/db.ts): black on yellow for the departures, on white for the arrivals, the long-distance trains in red,
 * a train a row (time, train, destination and its stops with their times, track).
 */
internal class DbBoard(image: DeparturesImage) :
    CountryBoardImage(
        image,
        BoardColors(
            paper = if (image.result.arriveBy) WHITE else "#ffdc00",
            ink = INK,
            band = INK,
            bandText = WHITE,
            bandSecondary = if (image.result.arriveBy) "#cccccc" else "#ffdc00",
        ),
        rowUnits = 3.3,
    ) {
    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index > 0) rect(side, top, width - side * 2, 1.0, INK)
        val accent = if (st.mode in LONG_DISTANCE_MODES) RED else INK
        val (first, second) = twoLines(top, u * 1.15, u * 0.75)
        val timeStyle = TextStyle(u * 1.15, accent, bold = true)
        text(side, first, scheduled(st), timeStyle)
        dayShift(st)?.let { text(side, second, it, TextStyle(u * 0.75, INK, bold = true)) }

        val zug = side + maxOf(u * 3, Fonts.bold.width("00:00", timeStyle.size)) + u * 0.5
        product(zug, top, first, second, st, accent)

        // the track at the right: "7 D-G" (its sectors) wider than a number
        val trackStyle = TextStyle(u * 1.25, INK, bold = true)
        val track = st.track?.takeIf { it.isNotBlank() }
        val trackWidth = maxOf(u * 2.25, minOf(u * 4, track?.let { Fonts.bold.width(it, trackStyle.size) } ?: 0.0))
        track?.let { text(right, first, it, trackStyle, anchor = Anchor.END, maxWidth = trackWidth) }

        // the destination and the time of its arrival, the state; its stops with their times below
        val x = zug + PRODUCT * u + u * 0.5
        val end = right - trackWidth - u * 0.5
        val trip = tripEnd(st)
        val delay = delay(st)
        val marks =
            listOfNotNull(
                trip.time?.let(::time)?.let { Mark(it, TextStyle(u, INK)) },
                when {
                    st.cancelled -> Mark(t("departures.cancelled"), TextStyle(u * 0.75, WHITE, bold = true), fill = RED)
                    delay > 0 -> Mark(t("departures.delay", "minutes" to delay), TextStyle(u * 0.75, RED, bold = true))
                    theoretical(st) -> Mark(t("departures.theoretical"), TextStyle(u * 0.7, "#444444"))
                    else -> null
                },
            )
        label(x, first, trip.label, TextStyle(u, INK, bold = true), end, marks, struck = st.cancelled)
        val via = trip.via.joinToString(" – ") { stop -> listOfNotNull(stop.name, stop.time?.let(::time)).joinToString(" ") }
        if (via.isNotEmpty()) text(x, second, via, TextStyle(u * 0.75, INK), maxWidth = end - x)
    }

    /**
     * Train of a departure: "ICE 546" (a category and the train number), "RE 20" and the train number below it (a
     * regional line), the badge of an S-Bahn line in the color of its network.
     */
    private fun SvgBuilder.product(x: Double, top: Double, first: Double, second: Double, st: StopTimeDto, accent: String) {
        val width = PRODUCT * u
        val category = category(st)
        val style = TextStyle(u, accent, bold = true)
        when {
            st.mode == "SUBURBAN" -> badge(x, top + rowHeight / 2, st, u * 1.3, width)
            category == null -> text(x, first, st.line, style.copy(fill = INK), maxWidth = width)
            else -> {
                val number = number(st)?.let(::dbTrainNumber)
                // a bare category ("ICE"): named by the train number
                if (number != null && BARE_CATEGORY.matches(category)) {
                    text(x, first, "$category $number", style, maxWidth = width)
                } else {
                    text(x, first, category.replace(CATEGORY_AND_LINE, "$1 $2"), style, maxWidth = width)
                    number?.let { text(x, second, it, TextStyle(u * 0.7, INK), maxWidth = width) }
                }
            }
        }
    }

    private companion object {
        /** Width of the column of the trains, in units. */
        const val PRODUCT: Double = 4.75
    }
}
