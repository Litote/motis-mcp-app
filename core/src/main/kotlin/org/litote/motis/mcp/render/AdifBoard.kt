package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val GREEN: String = "#2f8f3a"
private const val CREAM: String = "#f7f5df"
private const val DARK: String = "#262626"
private const val INK: String = "#111111"
private const val WHITE: String = "#ffffff"
private const val ORANGE: String = "#e2700c"
private const val RED: String = "#d6001c"

/** Operators written with their color, over the product of the train. */
private val OPERATORS: Map<String, String> = mapOf("renfe" to "#8a1a77", "ouigo" to "#e6007e", "iryo" to "#c8102e")

/**
 * Board of a Spanish railway station, like the boards of the Adif stations (ui/src/boards/adif.ts): the bilingual title
 * "Salidas DEPARTURES" on a dark band, the bilingual column labels in green, then on cream a train a line: time on a
 * green column, destination in capitals, operator and product ("renfe" over "AVE"), number, platform, remarks in orange.
 */
internal class AdifBoard(image: DeparturesImage) :
    CountryBoardImage(
        image,
        BoardColors(paper = CREAM, ink = INK, band = DARK, bandText = WHITE, bandSecondary = "#bbbbbb"),
        rowUnits = 2.4,
        bandUnits = TITLE + LABELS,
    ) {
    private val gap: Double get() = u * 0.5
    private val time: Double get() = u * 3.4
    private val remarksLeft: Double get() = width - u * 0.5 - u * 6
    private val platformCenter: Double get() = remarksLeft - gap - u * 1.5
    private val numberCenter: Double get() = platformCenter - u * 1.5 - gap - u * 1.7
    private val trainCenter: Double get() = numberCenter - u * 1.7 - gap - u * 2.2
    private val destinationLeft: Double get() = time + gap
    private val destinationRight: Double get() = trainCenter - u * 2.2 - gap

    /** Bilingual title and column labels, in Spanish and English as on the boards of the stations. */
    override fun SvgBuilder.band(top: Double, height: Double) {
        val title = u * TITLE
        rect(0.0, top, width.toDouble(), title, DARK)
        rect(0.0, top, width.toDouble(), 1.0, "#444444")
        val titleStyle = TextStyle(u * 1.15, WHITE)
        val baseline = top + title / 2 + titleStyle.size * 0.36
        val x = side + text(side, baseline, if (arriveBy) "Llegadas" else "Salidas", titleStyle) + u * 0.4
        rect(x, top + title / 2 - u * 0.45, 1.0, u * 0.9, "#888888")
        text(x + u * 0.5, top + title / 2 + u * 0.75 * 0.36, if (arriveBy) "ARRIVALS" else "DEPARTURES", TextStyle(u * 0.75, WHITE))

        val labels = top + title
        val spanish = labels + (u * LABELS - u * 0.78 * 1.2 - u * 0.55 * 1.2) / 2 + u * 0.78
        val english = spanish + u * 0.55 * 1.25
        fun columnLabel(x: Double, es: String, en: String, anchor: Anchor = Anchor.START, maxWidth: Double) {
            text(x, spanish, es, TextStyle(u * 0.78, GREEN, bold = true), anchor, maxWidth)
            text(x, english, en, TextStyle(u * 0.55, GREEN), anchor, maxWidth)
        }
        columnLabel(u * 0.5, "Hora", "TIME", maxWidth = time - u * 0.5)
        columnLabel(destinationLeft, if (arriveBy) "Procedencia" else "Destino", if (arriveBy) "ORIGIN" else "DESTINATION", maxWidth = destinationRight - destinationLeft)
        columnLabel(trainCenter, "Tren", "TRAIN", Anchor.MIDDLE, u * 4.4)
        columnLabel(numberCenter, "Número", "NUMBER", Anchor.MIDDLE, u * 3.4)
        columnLabel(platformCenter, "Vía", "PLATFORM", Anchor.MIDDLE, u * 3)
        columnLabel(remarksLeft, "Observaciones", "OBSERVATIONS", maxWidth = u * 6)
    }

    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        rect(0.0, top, width.toDouble(), 1.0, "#d8d4b0")
        rect(0.0, top, time, rowHeight, GREEN)
        val baseline = middle(top, u)
        text(u * 0.5, baseline, scheduled(st), TextStyle(u, WHITE, bold = true))

        trainColumn(top, st)
        number(st)?.let { text(numberCenter, baseline, it, TextStyle(u, INK), anchor = Anchor.MIDDLE, maxWidth = u * 3.4) }
        st.track?.takeIf { it.isNotBlank() }?.let { text(platformCenter, middle(top, u * 1.2), it, TextStyle(u * 1.2, INK, bold = true), anchor = Anchor.MIDDLE, maxWidth = u * 3) }
        val delay = delay(st)
        when {
            st.cancelled -> text(remarksLeft, middle(top, u * 0.75), t("departures.cancelled").uppercase(), TextStyle(u * 0.75, RED, bold = true), maxWidth = u * 6)
            delay > 0 -> text(remarksLeft, middle(top, u * 0.75), t("departures.delay", "minutes" to delay).uppercase(), TextStyle(u * 0.75, ORANGE, bold = true), maxWidth = u * 6)
            theoretical(st) -> text(remarksLeft, middle(top, u * 0.68), t("departures.theoretical"), TextStyle(u * 0.68, "#777777"), maxWidth = u * 6)
        }

        // the destination in capitals, after the day of a train of another day
        var x = destinationLeft
        dayShift(st)?.let { x += text(x, baseline, it, TextStyle(u * 0.75, GREEN, bold = true)) + u * 0.35 }
        label(x, baseline, tripEnd(st).label.uppercase(), TextStyle(u, INK, bold = true), destinationRight, struck = st.cancelled)
    }

    /** Operator and product of a train ("renfe" over "AVE"); the badge of a Cercanías / Rodalies line. */
    private fun SvgBuilder.trainColumn(top: Double, st: StopTimeDto) {
        val center = top + rowHeight / 2
        val category = category(st)
        if (number(st) == null || category == null) {
            val badge = LineBadge(st.mode, st.line.ifBlank { st.mode }, st.routeColor, st.routeTextColor, st.train, u * 1.25, u * 4.4)
            badge.draw(this, trainCenter - badge.width / 2, center)
            return
        }
        val operator = OPERATORS.keys.firstOrNull { st.agency.lowercase().contains(it) }
        val operatorStyle = TextStyle(u * 0.8, operator?.let { OPERATORS[it] } ?: "#555555", bold = true)
        // the product, unless it is the operator ("OUIGO 06231")
        val product = category.takeUnless { operator != null && it.lowercase() == operator }
        val name = operator ?: agency(st)
        val productStyle = TextStyle(u * 0.68, "#8a1a77")
        when {
            product == null -> text(trainCenter, middle(top, operatorStyle.size), name, operatorStyle, Anchor.MIDDLE, u * 4.4)
            // no operator (unknown, or not drawable): the product alone, centered, as in the view
            name.isBlank() -> text(trainCenter, middle(top, productStyle.size), product, productStyle, Anchor.MIDDLE, u * 4.4)
            else -> {
                val (first, second) = twoLines(top, operatorStyle.size, productStyle.size)
                text(trainCenter, first, name, operatorStyle, Anchor.MIDDLE, u * 4.4)
                text(trainCenter, second, product, productStyle, Anchor.MIDDLE, u * 4.4)
            }
        }
    }

    private companion object {
        /** Heights of the title and of the column labels, in units. */
        const val TITLE: Double = 1.9
        const val LABELS: Double = 2.0
    }
}
