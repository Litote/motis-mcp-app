package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopTimeDto

private const val YELLOW: String = "#fcd700"
private const val PALE: String = "#fde68e"
private const val GREY: String = "#4a4a4a"
private const val BLACK: String = "#000000"
private const val WHITE: String = "#ffffff"

/**
 * Brand of a category of trains, and the category shown: the Frecce of Trenitalia are high-speed (AV) trains. A brand
 * of an [agency] only (a EuroCity of Trenitalia, not of the SBB or the ÖBB): the agency otherwise.
 */
private class Brand(val brand: String, val category: String? = null, val agency: Regex? = null)

private val BRANDS: Map<String, Brand> =
    mapOf(
        "FR" to Brand("Frecciarossa", "AV"),
        "FA" to Brand("Frecciargento", "AV"),
        "FB" to Brand("Frecciabianca", "AV"),
        "IC" to Brand("Intercity"),
        "ICN" to Brand("Intercity Notte"),
        "EC" to Brand("Trenitalia", agency = Regex("trenitalia", RegexOption.IGNORE_CASE)),
        "RV" to Brand("Regionale Veloce"),
        "REG" to Brand("Regionale"),
        "R" to Brand("Regionale"),
    )

private val ITALO: Regex = Regex("italo", RegexOption.IGNORE_CASE)

/** Agencies with their own brand: their name rather than the one of the category. */
private val OWN_BRAND: Regex = Regex("trenord|tper|sad\\b", RegexOption.IGNORE_CASE)

private val LINE_CATEGORY: Regex = Regex("^([A-Za-z]+)\\d+$")

/** Width of the columns, in units: brand, category, number, (destination), time, delay, platform. */
private val COLUMNS: List<Double> = listOf(6.25, 4.6, 3.4, 0.0, 3.0, 3.4, 3.4)

/**
 * Board of an Italian railway station, like the arrivals & departures monitors of RFI (ui/src/boards/rfi.ts): the column
 * labels on a yellow band, the rows alternately pale yellow and dark grey, a train a line (brand, category, number,
 * destination in capitals, time, delay, platform).
 */
internal class RfiBoard(image: DeparturesImage) :
    CountryBoardImage(
        image,
        BoardColors(paper = WHITE, ink = BLACK, band = "#1c1c1c", bandText = WHITE, bandSecondary = YELLOW),
        rowUnits = 2.2,
        bandUnits = 1.6,
    ) {
    private val gap: Double get() = u * 0.375

    /** Left of the columns, the destination taking the room the others leave. */
    private val lefts: List<Double> by lazy {
        val starts = MutableList(COLUMNS.size) { 0.0 }
        var x = side
        for (i in 0 until 3) {
            starts[i] = x
            x += COLUMNS[i] * u + gap
        }
        starts[3] = x
        x = right
        for (i in COLUMNS.size - 1 downTo 4) {
            x -= COLUMNS[i] * u
            starts[i] = x
            x -= gap
        }
        starts
    }

    private fun columnWidth(i: Int) = if (i == 3) lefts[4] - gap - lefts[3] else COLUMNS[i] * u

    /** Center of the delay and platform columns, centered as on the monitors. */
    private fun columnCenter(i: Int) = lefts[i] + columnWidth(i) / 2

    /** Column labels, in Italian as on the monitors of the stations. */
    override fun SvgBuilder.band(top: Double, height: Double) {
        rect(0.0, top, width.toDouble(), height, YELLOW)
        val style = TextStyle(u * 0.8, BLACK, bold = true)
        val baseline = top + height / 2 + style.size * 0.36
        listOf("Impresa", "Categoria", "Treno", if (arriveBy) "Da" else "Per", "Orario").forEachIndexed { i, label ->
            text(lefts[i], baseline, label, style, maxWidth = columnWidth(i))
        }
        text(columnCenter(5), baseline, "Ritardo", style, anchor = Anchor.MIDDLE, maxWidth = columnWidth(5))
        text(columnCenter(6), baseline, "Binario", style, anchor = Anchor.MIDDLE, maxWidth = columnWidth(6))
    }

    override fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        val pale = index % 2 == 0
        val ink = if (pale) BLACK else WHITE
        rect(0.0, top, width.toDouble(), rowHeight, if (pale) PALE else GREY)
        rect(0.0, top, width.toDouble(), u * 0.1, WHITE)
        val baseline = middle(top + u * 0.05, u)
        val style = TextStyle(u, ink)
        val (brand, category, number) = columns(st)
        text(lefts[0], middle(top + u * 0.05, u * 0.75), brand, TextStyle(u * 0.75, ink, bold = true), maxWidth = columnWidth(0))
        text(lefts[1], baseline, category, style, maxWidth = columnWidth(1))
        text(lefts[2], baseline, number, style, maxWidth = columnWidth(2))
        text(lefts[4], baseline, scheduled(st), style, maxWidth = columnWidth(4))
        val delay = delay(st)
        when {
            st.cancelled -> Unit
            delay > 0 -> text(columnCenter(5), baseline, delay.toString(), style, anchor = Anchor.MIDDLE, maxWidth = columnWidth(5))
            theoretical(st) ->
                text(columnCenter(5), baseline, t("departures.theoretical"), TextStyle(u * 0.65, if (pale) "#555555" else "#cccccc"), anchor = Anchor.MIDDLE, maxWidth = columnWidth(5))
        }
        st.track?.takeIf { it.isNotBlank() }?.let { text(columnCenter(6), baseline, it, style, anchor = Anchor.MIDDLE, maxWidth = columnWidth(6)) }

        // the destination in capitals, after the day of a train of another day
        var x = lefts[3]
        dayShift(st)?.let { x += text(x, baseline, it, TextStyle(u * 0.75, ink, bold = true)) + u * 0.35 }
        val cancelled = Mark(t("departures.cancelled"), TextStyle(u * 0.7, WHITE, bold = true), fill = "#d6001c").takeIf { st.cancelled }
        label(x, baseline, tripEnd(st).label.uppercase(), style, lefts[3] + columnWidth(3), listOfNotNull(cancelled), struck = st.cancelled)
    }

    /** Brand (the agency without its own brand: "Trenord", "Italo"), category ("AV", "RE" of the line "RE2") and number. */
    private fun columns(st: StopTimeDto): Triple<String, String, String> {
        // the category of a line with a train number ("RE" of "RE2"), the line without it ("S5")
        val line = category(st) ?: st.line
        val number = number(st)
        val category = if (number != null) line.replace(LINE_CATEGORY, "$1") else line
        val known = if (ITALO.containsMatchIn(st.agency)) Brand("Italo", "AV") else BRANDS[category.uppercase()]
        // a brand of an agency only: not for another agency, still without one (a feed without it)
        val other = known?.agency != null && st.agency.isNotBlank() && !known.agency.containsMatchIn(st.agency)
        val own = OWN_BRAND.containsMatchIn(st.agency) || other
        val brand = if (known != null && !own) known.brand else agency(st)
        return Triple(brand, known?.category ?: category, number.orEmpty())
    }
}
