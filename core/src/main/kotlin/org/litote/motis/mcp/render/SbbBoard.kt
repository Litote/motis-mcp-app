package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val RULE: String = "#1d3a85"
private const val WHITE: String = "#ffffff"
private const val YELLOW: String = "#f2e14b"
private const val PALE: String = "#d5def5"

/** Regional and S-Bahn trains: white pictogram; the others (RE, IR, IC, EC...) red. */
private val REGIONAL_CATEGORY: Regex = Regex("^(R|S|SN)\\d*$")

/**
 * Board of a Swiss railway station, like the departure boards of the SBB stations (ui/src/boards/sbb.ts): white on royal
 * blue under the trilingual title "Départ Abfahrt Partenza", a train a line (pictogram of its category, time, a few stops
 * then the destination, track) and the remarks in yellow (delays, cancellations).
 */
internal class SbbBoard(image: DeparturesImage) :
    CountryBoardImage(
        image,
        BoardColors(paper = "#2c4fa6", ink = WHITE, band = RULE, bandText = WHITE, bandSecondary = PALE),
        rowUnits = 2.2,
        bandUnits = 1.4,
    ) {
    /** The trilingual title of the boards, as at the stations whatever the language. */
    override fun SvgBuilder.band(top: Double, height: Double) {
        rect(0.0, top, width.toDouble(), 1.0, "#3459b3")
        val title = if (arriveBy) "Arrivée Ankunft Arrivo" else "Départ Abfahrt Partenza"
        text(side, top + height / 2 + u * 0.8 * 0.36, title, TextStyle(u * 0.8, PALE))
    }

    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        if (index > 0) rect(0.0, top, width.toDouble(), 1.0, RULE)
        val center = top + rowHeight / 2
        val baseline = middle(top, u)
        val gap = u * 0.375

        // the pictogram of the category of the train ("IC" of "IC 727") or of its line ("S5", "IR36")
        val category = category(st) ?: st.line.ifBlank { st.mode }
        val regional = REGIONAL_CATEGORY.matches(category)
        box(
            side, center, category, TextStyle(u * 0.78, if (regional) "#000000" else WHITE, bold = true), if (regional) WHITE else "#eb0000",
            BoxSize(u * 1.25, minWidth = u * 1.6, maxWidth = u * 2.6),
        )
        var x = side + u * 2.6 + gap
        text(x, baseline, scheduled(st), TextStyle(u, WHITE))
        x += u * 2.9 + gap

        // the remarks at the right, the track before them
        val remarks = right - u * 4.5
        val delay = delay(st)
        when {
            st.cancelled -> text(remarks, baseline, t("departures.cancelled"), TextStyle(u * 0.8, YELLOW), maxWidth = u * 4.5)
            delay > 0 -> text(remarks, baseline, "+$delay'", TextStyle(u * 0.8, YELLOW), maxWidth = u * 4.5)
            theoretical(st) -> text(remarks, baseline, t("departures.theoretical"), TextStyle(u * 0.7, PALE), maxWidth = u * 4.5)
        }
        val track = remarks - gap - u * 1.3
        st.track?.takeIf { it.isNotBlank() }?.let { text(track, baseline, it, TextStyle(u, WHITE), anchor = Anchor.MIDDLE, maxWidth = u * 2.6) }

        // the day of a train of another day, the stops next to the station (after it, before it for an arrival), then the destination
        val end = track - u * 1.3 - gap
        dayShift(st)?.let { x += text(x, baseline, it, TextStyle(u * 0.8, YELLOW, bold = true)) + u * 0.35 }
        val trip = tripEnd(st)
        val near = (if (arriveBy) trip.via.takeLast(VIA_STOPS) else trip.via.take(VIA_STOPS)).joinToString(" ") { it.name }
        val destination = TextStyle(u, WHITE, bold = true)
        val room = end - x - minOf(Fonts.bold.width(trip.label, u), (end - x) / 2) - u * 0.4
        if (near.isNotEmpty() && room > u * 2) {
            val style = TextStyle(u, WHITE)
            val width = text(x, baseline, near, style, maxWidth = room)
            if (st.cancelled) strike(x, baseline, width, style)
            x += width + u * 0.4
        }
        label(x, baseline, trip.label, destination, end, struck = st.cancelled)
    }

    private companion object {
        /** Stops shown before the destination. */
        const val VIA_STOPS: Int = 2
    }
}
