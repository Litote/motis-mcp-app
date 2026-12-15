package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.RAIL_MODE_LABELS
import org.litote.motis.mcp.dto.StopTimeDto
import java.util.concurrent.ConcurrentHashMap

/** Logos of the brands and pictograms of the Île-de-France lines (ui/src/shared/sncf, copied in render/sncf). */
internal object SncfPictograms {
    private val NAME: Regex = Regex("[A-Za-z0-9]{1,20}")
    private val cache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

    private fun load(file: String): String? =
        cache[file] ?: SncfPictograms::class.java.getResourceAsStream("/render/sncf/$file.svg")
            ?.use { it.readBytes().toString(Charsets.UTF_8).trim() }
            ?.also { cache[file] = it }

    /** Logo of a brand ([org.litote.motis.mcp.dto.TrainDto.logo]), if known. */
    fun logo(name: String?): String? = name?.takeIf { NAME.matches(it) }?.let(::load)

    /** Pictogram of a line ([org.litote.motis.mcp.dto.TrainDto.pictogram]), if known. */
    fun line(name: String?): String? = name?.takeIf { NAME.matches(it) }?.let { load("line-$it") }
}

/** Colors of the SNCF boards: blue for the departures, green for the arrivals (`ol.sncf-board` of ui/src/boards/sncf.ts). */
private class SncfColors(val bright: String, val dark: String, val via: String, val mark: String)

// mark: the translucent color of the title in the view, on the bright color
private val DEPARTURES: SncfColors = SncfColors(bright = "#2b67b0", dark = "#103a78", via = "#c3cdf2", mark = "#6b9ad3")
private val ARRIVALS: SncfColors = SncfColors(bright = "#24842b", dark = "#0d5f13", via = "#c9ecc4", mark = "#679f6c")

private const val WHITE: String = "#ffffff"
private const val YELLOW: String = "#fde68a"
private const val DELAY: String = "#ffa24d"
private const val CANCELLED_ROW: String = "#b93535"
private const val CANCELLED_TRACK: String = "#ffc9c9"

/** The mark of a theoretical time, as in the view (ui/src/boards/sncf.ts). */
private const val THEORETICAL: String = "#cdd5e0"

/**
 * Sizes of a [Layout] of the SNCF board: those of the view in units of its text ([unit], the 1rem of the view), so that
 * the image has its proportions.
 */
private class SncfMetrics(
    val width: Int,
    val unit: Double,
    val headerHeight: Double,
    val title: Double,
    val subtitle: Double,
    val footerHeight: Double,
    val footer: Double,
) {
    val padding: Double = unit * 0.6
    val verticalPadding: Double = unit * 0.45
    val gap: Double = unit * 0.6
    val originWidth: Double = unit * 2.5
    val pictogram: Double = unit * 1.25
    val repereWidth: Double = unit * 4.0
    val mainHeight: Double = unit * 1.6
    val time: Double = unit * 1.15
    val second: Double = unit * 0.9
    val secondHeight: Double = second * 1.3
    val track: Double = unit * 1.8
    val watermark: Double = unit * 3.2
    val rowHeight: Double = verticalPadding * 2 + mainHeight + secondHeight

    /**
     * Column of the title written down the right side, from its baseline: the view, narrower, lets the tracks cover it,
     * not the image, whose rows end before the legs of its letters ([Font.descent], the "p" of "Départs").
     */
    val watermarkColumn: Double = unit * 0.3 + watermark * 0.8
}

private val CARD: SncfMetrics = SncfMetrics(width = 1200, unit = 26.0, headerHeight = 104.0, title = 38.0, subtitle = 22.0, footerHeight = 48.0, footer = 20.0)
private val FULL: SncfMetrics = SncfMetrics(width = 1280, unit = 20.0, headerHeight = 120.0, title = 36.0, subtitle = 22.0, footerHeight = 56.0, footer = 20.0)

/**
 * Board of a French railway station in an image, like the boards of the SNCF stations (ui/src/boards/sncf.ts): the
 * logo of the brand or the pictogram of the line, the number of the train (its mission code for a RER) or its state
 * when late or cancelled (they alternate in the view), the time in yellow, the end of the trip and its stops, the track
 * in a box, the title written down the right side.
 */
internal class SncfBoard(private val image: DeparturesImage) {
    private val result: DeparturesResult = image.result
    private val colors: SncfColors = if (result.arriveBy) ARRIVALS else DEPARTURES
    private val m: SncfMetrics = if (image.layout == Layout.CARD) CARD else FULL
    private val tz: String? = result.stop.tz

    fun svg(): Svg {
        val rows = image.rows
        val mark = image.title
        val margins = (WATERMARK_OFFSET + 0.25) * m.unit
        // the card of a fixed height: the title written down its side shrunk to fit above its footer ("Departures")
        val markSize =
            if (image.layout == Layout.CARD) {
                minOf(m.watermark, m.watermark * (CARD_HEIGHT - m.headerHeight - m.footerHeight - margins) / Fonts.bold.width(mark, m.watermark))
            } else {
                m.watermark
            }
        // the list as long as the title at least: cut by the footer with few rows otherwise
        val listHeight = maxOf(m.rowHeight * maxOf(rows.size, 1), Fonts.bold.width(mark, markSize) + margins)
        val height = if (image.layout == Layout.CARD) CARD_HEIGHT else (m.headerHeight + listHeight + m.footerHeight).toInt()
        return Svg.build(m.width, height, colors.bright) {
            header()
            // the backgrounds of the rows, then the title over them, then the rows over it, as in the view
            rows.forEachIndexed { index, st ->
                val fill = if (st.cancelled) CANCELLED_ROW else if (index % 2 == 1) colors.dark else null
                fill?.let { rect(0.0, top(index), m.width.toDouble(), m.rowHeight, it) }
            }
            verticalText(m.width - m.watermarkColumn, m.headerHeight + m.unit * WATERMARK_OFFSET, mark, TextStyle(markSize, colors.mark, bold = true))
            if (rows.isEmpty()) {
                text(m.padding, m.headerHeight + m.rowHeight / 2 + m.time * 0.36, image.none, TextStyle(m.time, colors.via))
            }
            // the rows end before the legs of the letters of the title, left of its baseline
            val end = m.width - m.watermarkColumn - Fonts.bold.descent(markSize) - m.gap
            rows.forEachIndexed { index, st -> row(top(index), end, st) }
            footer(height.toDouble())
        }
    }

    private fun top(index: Int) = m.headerHeight + index * m.rowHeight

    private fun SvgBuilder.header() {
        rect(0.0, 0.0, m.width.toDouble(), m.headerHeight, colors.dark)
        val right = m.width - m.padding * 2
        val name = m.headerHeight * 0.46
        text(m.padding * 2, name, result.stop.name, TextStyle(m.title, WHITE, bold = true), maxWidth = right - m.padding * 2)
        text(m.padding * 2, name + m.subtitle * 1.7, image.heading, TextStyle(m.subtitle, colors.via), maxWidth = right - m.padding * 2)
    }

    private fun SvgBuilder.footer(height: Double) {
        val baseline = height - m.footerHeight / 2 + m.footer * 0.36
        rect(0.0, height - m.footerHeight, m.width.toDouble(), m.footerHeight, colors.dark)
        image.site?.let { text(m.padding * 2, baseline, it, TextStyle(m.footer, WHITE, bold = true)) }
        image.source?.let { text(m.width - m.padding * 2, baseline, it, TextStyle(m.footer, colors.via), anchor = Anchor.END) }
    }

    private fun SvgBuilder.row(top: Double, rowEnd: Double, st: StopTimeDto) {
        val mainTop = top + m.verticalPadding
        val center = mainTop + m.mainHeight / 2
        var x = m.padding
        origin(x, center, st)
        x += m.originWidth + m.gap
        repere(x, center, st)
        x += m.repereWidth + m.gap

        // the track at the right, in a box
        var end = rowEnd
        st.track?.takeIf { it.isNotBlank() }?.let { track ->
            val color = if (st.cancelled) CANCELLED_TRACK else WHITE
            val shown = fit(track, Fonts.bold, m.time, m.track * 1.6)
            val boxWidth = maxOf(m.track, Fonts.bold.width(shown, m.time) + m.unit * 0.5)
            val boxTop = mainTop - (m.track - m.mainHeight) / 2
            rect(end - boxWidth, boxTop, boxWidth, m.track, "none", radius = m.unit * 0.4, stroke = Stroke(color, m.unit * 0.12))
            text(end - boxWidth / 2, boxTop + m.track / 2 + m.time * 0.36, shown, TextStyle(m.time, color, bold = true), anchor = Anchor.MIDDLE)
            end -= boxWidth + m.gap
        }

        // the time in yellow (with the mark of another day), then the end of the trip
        val baseline = center + m.time * 0.36
        x += text(x, baseline, image.scheduledTime(st), TextStyle(m.time, YELLOW, bold = true))
        image.dayShift(st)?.let { x += m.unit * 0.2 + text(x + m.unit * 0.2, baseline, it, TextStyle(m.time * 0.7, YELLOW, bold = true)) }
        x += m.gap
        // a theoretical time (no real time) on a board mixing them: marked after the end of the trip, as in the view
        if (image.markTheoretical && !st.realTime && !st.cancelled) {
            val mark = TextStyle(m.time * 0.6, THEORETICAL)
            val markWidth = Fonts.regular.width(image.messages.t("departures.theoretical"), mark.size)
            val labelWidth = text(x, baseline, image.label(st), TextStyle(m.time, WHITE), maxWidth = end - x - markWidth - m.gap)
            text(x + labelWidth + m.gap * 0.5, baseline, image.messages.t("departures.theoretical"), mark)
        } else {
            text(x, baseline, image.label(st), TextStyle(m.time, WHITE), maxWidth = end - x)
        }

        // the stops on the second line, separated by yellow points, as many as fit
        stops(m.padding + m.originWidth + m.repereWidth + m.gap * 2, mainTop + m.mainHeight + m.second, end, st)
    }

    /** The logo of the brand, the pictogram of the line, the brand, else the badge of the line. */
    private fun SvgBuilder.origin(x: Double, center: Double, st: StopTimeDto) {
        val train = st.train
        SncfPictograms.line(train?.pictogram)?.let {
            image(x, center - m.pictogram / 2, m.pictogram, m.pictogram, it)
            return
        }
        SncfPictograms.logo(train?.logo)?.let {
            image(x, center - m.pictogram / 2, m.originWidth, m.pictogram, it, left = true)
            return
        }
        train?.brand?.let {
            text(x, center + m.unit * 0.6 * 0.36, it.uppercase(), TextStyle(m.unit * 0.6, WHITE, bold = true), maxWidth = m.originWidth)
            return
        }
        val size = m.unit * 0.6
        val shown = fit(st.line.ifBlank { st.mode }, Fonts.bold, size, m.originWidth - size)
        val width = minOf(m.originWidth, Fonts.bold.width(shown, size) + size)
        val color = image.color(st.routeColor)
        val textColor = color?.let { image.color(st.routeTextColor) } ?: WHITE
        rect(x, center - m.pictogram / 2, width, m.pictogram, color ?: "#5c6370", radius = m.pictogram * 0.18)
        text(x + width / 2, center + size * 0.36, shown, TextStyle(size, textColor, bold = true), anchor = Anchor.MIDDLE)
    }

    /**
     * The number of the train (its mission code for a RER, under its category), or its state when late or cancelled:
     * the view alternates them, the image shows the state first.
     */
    private fun SvgBuilder.repere(x: Double, center: Double, st: StopTimeDto) {
        val train = st.train?.takeIf { it.brand != null || it.mission != null }
        val number = train?.mission ?: train?.number
        val category = train?.takeIf { it.pictogram == null }?.brand?.takeIf { it != number }.orEmpty()
        val delay = image.delay(st)
        val state =
            when {
                st.cancelled -> image.messages.t("departures.cancelled") to WHITE
                delay > 0 -> image.messages.t("departures.delay", "minutes" to delay) to DELAY
                number == null && category.isEmpty() && st.realTime -> image.messages.t("departures.onTime") to WHITE
                else -> null
            }
        if (state != null) {
            val size = m.unit * 0.7
            val lines = twoLines(state.first, size)
            val first = center - (lines.size - 1) * size * 0.55 + size * 0.36
            lines.forEachIndexed { i, line -> text(x, first + i * size * 1.1, line, TextStyle(size, state.second, bold = true), maxWidth = m.repereWidth) }
            return
        }
        val numberSize = m.unit * 0.8
        if (category.isEmpty()) {
            number?.let { text(x, center + numberSize * 0.36, it, TextStyle(numberSize, WHITE, bold = true), maxWidth = m.repereWidth) }
            return
        }
        val categorySize = m.unit * 0.6
        text(x, center - categorySize * 0.2, category, TextStyle(categorySize, WHITE, bold = true), maxWidth = m.repereWidth)
        number?.let { text(x, center + numberSize * 0.95, it, TextStyle(numberSize, WHITE, bold = true), maxWidth = m.repereWidth) }
    }

    /** [text] on two lines when it does not fit the width of the column ("retard 20 min"), cut on a space. */
    private fun twoLines(text: String, size: Double): List<String> {
        if (Fonts.bold.width(text, size) <= m.repereWidth) return listOf(text)
        val cut = text.indices.filter { text[it] == ' ' }.lastOrNull { Fonts.bold.width(text.substring(0, it), size) <= m.repereWidth }
        return if (cut == null) listOf(text) else listOf(text.substring(0, cut), text.substring(cut + 1))
    }

    private fun SvgBuilder.stops(start: Double, baseline: Double, end: Double, st: StopTimeDto) {
        val style = TextStyle(m.second, colors.via)
        val radius = m.second * 0.225
        val space = m.second * 0.35
        var x = start
        for ((index, stop) in st.stops.orEmpty().withIndex()) {
            if (index > 0) {
                if (x + space * 2 + radius * 2 + m.second * 2 > end) break
                circle(x + space + radius, baseline - m.second * 0.32, radius, YELLOW)
                x += space * 2 + radius * 2
            }
            x += text(x, baseline, stop.name, style, maxWidth = end - x)
            if (x >= end - m.second) break
        }
    }

    companion object {
        /** Space above the title written down the side of the board, in units of [SncfMetrics.unit]. */
        private const val WATERMARK_OFFSET: Double = 0.25

        /** Height of a link preview (`og:image`), 1200×630. */
        private const val CARD_HEIGHT: Int = 630

        /** The departures on the board: the trains, and the trams of Île-de-France (their pictogram), as in the view. */
        fun onBoard(st: StopTimeDto): Boolean = st.mode in RAIL_MODE_LABELS || st.train?.pictogram != null

    }
}
