package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.StopCallDto
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.tools.hhmm

/**
 * Colors of a board of a country: its [paper] and its [ink] (the rows), and the [band] heading it (the name of the
 * station in [bandText], the day and time in [bandSecondary]) and closing it (the footer).
 */
internal class BoardColors(val paper: String, val ink: String, val band: String, val bandText: String, val bandSecondary: String)

/** A short text after a label (a state: delay, cancelled; a time), in a box of [fill] color when given. */
internal class Mark(val text: String, val style: TextStyle, val fill: String? = null) {
    val width: Double get() = Fonts.of(style.bold).width(text, style.size) + if (fill != null) style.size * 0.8 else 0.0
}

/** The end of the trip of a departure (its origin for an arrival), the big label of a board, and the stops in between. */
internal class TripEnd(val label: String, val time: String?, val via: List<StopCallDto>)

/** Size of a box ([CountryBoardImage.box]): [height] high, between [minWidth] and [maxWidth] wide. */
internal class BoxSize(val height: Double, val minWidth: Double = 0.0, val maxWidth: Double = Double.MAX_VALUE)

/**
 * Board of the railway stations of a country in an image, like the one of the view (ui/src/boards/<board>.ts): its
 * columns and colors, in units of the 1rem of the view ([u]), under a band naming the station and the time of the data
 * and above a footer, as the SNCF board ([SncfBoard]). A board gives the height of its rows ([rowUnits]) and of the band
 * heading them ([bandUnits]: title, column labels), in units, and draws them.
 */
internal abstract class CountryBoardImage(
    protected val image: DeparturesImage,
    protected val colors: BoardColors,
    rowUnits: Double,
    bandUnits: Double = 0.0,
) {
    private val card: Boolean = image.layout == Layout.CARD
    protected val width: Int = if (card) CARD_WIDTH else FULL_WIDTH
    private val headerHeight: Double = if (card) 104.0 else 120.0
    private val footerHeight: Double = if (card) 48.0 else 56.0
    private val titleSize: Double = if (card) 38.0 else 36.0

    /** The 1rem of the view, in pixels: on a card, as big as its rows fit its height. */
    protected val u: Double =
        if (card) minOf(MAX_CARD_UNIT, (CARD_HEIGHT - headerHeight - footerHeight) / (CARD_MAX_ROWS * rowUnits + bandUnits)) else FULL_UNIT
    protected val rowHeight: Double = rowUnits * u
    private val bandHeight: Double = bandUnits * u

    /** Space at the left and at the right of the rows. */
    protected val side: Double = u * 0.6
    protected val right: Double get() = width - side
    protected val arriveBy: Boolean = image.result.arriveBy
    private val tz: String? = image.result.stop.tz

    fun svg(): Svg {
        val rows = image.rows
        val listTop = headerHeight + bandHeight
        val height = if (card) CARD_HEIGHT else (listTop + rowHeight * maxOf(rows.size, 1) + footerHeight).toInt()
        return Svg.build(width, height, colors.paper) {
            rect(0.0, 0.0, width.toDouble(), headerHeight, colors.band)
            val name = headerHeight * 0.46
            text(PADDING, name, image.result.stop.name, TextStyle(titleSize, colors.bandText, bold = true), maxWidth = width - PADDING * 2)
            text(PADDING, name + SUBTITLE * 1.7, image.heading, TextStyle(SUBTITLE, colors.bandSecondary), maxWidth = width - PADDING * 2)
            if (bandHeight > 0) band(headerHeight, bandHeight)
            if (rows.isEmpty()) text(side, middle(listTop, u), image.none, TextStyle(u, colors.ink))
            rows.forEachIndexed { index, st -> row(listTop + index * rowHeight, index, st) }
            val footerTop = height - footerHeight
            val baseline = footerTop + footerHeight / 2 + FOOTER * 0.36
            rect(0.0, footerTop, width.toDouble(), footerHeight, colors.band)
            image.site?.let { text(PADDING, baseline, it, TextStyle(FOOTER, colors.bandText, bold = true)) }
            image.source?.let { text(width - PADDING, baseline, it, TextStyle(FOOTER, colors.bandSecondary), anchor = Anchor.END) }
        }
    }

    /** The band heading the rows, from [top], [height] high: the title of the board, the labels of its columns. */
    protected open fun SvgBuilder.band(top: Double, height: Double) = Unit

    /** A departure, its row from [top] ([rowHeight] high), the [index]-th of the board. */
    protected abstract fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto)

    /** Baseline of a text of [size] centered in the row from [top]. */
    protected fun middle(top: Double, size: Double) = top + rowHeight / 2 + size * 0.36

    /**
     * Baselines of two lines of text of [first] and [second] sizes centered together in the row from [top]: the
     * destination and its stops, a category and its number.
     */
    protected fun twoLines(top: Double, first: Double, second: Double): Pair<Double, Double> {
        val blockTop = top + (rowHeight - first * 1.25 - second * 1.25) / 2
        return blockTop + first * 1.0 to blockTop + first * 1.25 + second * 1.0
    }

    protected fun t(key: String, vararg params: Pair<String, Any>) = image.messages.t(key, *params)

    /** Scheduled time of a departure (its expected one without it), the time of the boards. */
    protected fun scheduled(st: StopTimeDto) = image.scheduledTime(st)

    /** A time of the data ([hhmm]); null for a time that is not an ISO instant, left out rather than failing the image. */
    protected fun time(iso: String?): String? = runCatching { hhmm(iso, tz) }.getOrNull()

    protected fun delay(st: StopTimeDto) = image.delay(st)

    /** Its time is theoretical (no real time) on a board mixing real and theoretical times: marked. */
    protected fun theoretical(st: StopTimeDto) = image.markTheoretical && !st.realTime && !st.cancelled

    /** The mark of a departure on another day than the board ("+1d"), if so. */
    protected fun dayShift(st: StopTimeDto) = image.dayShift(st)

    /**
     * The end of the trip of a departure (its origin for an arrival: its first stop with a name, see
     * [DeparturesImage.label]) and the stops in between (from the station, or to it).
     */
    protected fun tripEnd(st: StopTimeDto): TripEnd {
        val stops = st.stops.orEmpty()
        val origin = stops.indexOfFirst { it.name.isNotBlank() }
        val end = if (arriveBy) stops.getOrNull(origin) else stops.lastOrNull()
        // left out: the stops of a blank name (a feed without them), no empty line of stops under the destination; those
        // the fonts cannot draw, which would refuse the whole image for a stop maybe cut by the ellipsis
        val via =
            (if (arriveBy) stops.drop(origin + 1) else stops.dropLast(1))
                .filter { it.name.isNotBlank() && DeparturesImage.drawable(it.name) }
        // the time of the end only when it is the label: not next to the headsign standing for a stop without a name
        return TripEnd(image.label(st), end?.takeIf { it.name.isNotBlank() }?.time, via)
    }

    /**
     * The operator of a departure drawn on a board: empty when the fonts cannot draw it (a bad feed), rather than
     * refusing the whole image for it, as the stops ([tripEnd]).
     */
    protected fun agency(st: StopTimeDto): String = st.agency.takeIf { DeparturesImage.drawable(it) }.orEmpty()

    /** Category and number of a train: "ICE" and "546" for the line "ICE 546" (TrainDto, computed by the server). */
    protected fun category(st: StopTimeDto): String? = st.train?.brand

    protected fun number(st: StopTimeDto): String? = st.train?.takeIf { it.brand != null }?.number

    /** Badge of a line (an S-Bahn line) in the colors of its network, its left at [x], centered on [center]; its width. */
    protected fun SvgBuilder.badge(x: Double, center: Double, st: StopTimeDto, height: Double, maxWidth: Double): Double {
        val badge = LineBadge(st.mode, st.line.ifBlank { st.mode }, st.routeColor, st.routeTextColor, st.train, height, maxWidth)
        badge.draw(this, x, center)
        return badge.width
    }

    /**
     * [value] in a box of [fill] color and of [size], its left at [x] (or its right with [Anchor.END], or its center with
     * [Anchor.MIDDLE]), centered on [center]; returns its width.
     */
    protected fun SvgBuilder.box(
        x: Double,
        center: Double,
        value: String,
        style: TextStyle,
        fill: String,
        size: BoxSize = BoxSize(style.size * 1.5),
        anchor: Anchor = Anchor.START,
    ): Double {
        val font = Fonts.of(style.bold)
        val shown = fit(value, font, style.size, size.maxWidth - style.size * 0.6)
        val boxWidth = minOf(size.maxWidth, maxOf(size.minWidth, font.width(shown, style.size) + style.size * 0.6))
        val left =
            when (anchor) {
                Anchor.START -> x
                Anchor.MIDDLE -> x - boxWidth / 2
                Anchor.END -> x - boxWidth
            }
        rect(left, center - size.height / 2, boxWidth, size.height, fill, radius = size.height * 0.15)
        text(left + boxWidth / 2, center + style.size * 0.36, value, style, anchor = Anchor.MIDDLE, maxWidth = boxWidth - style.size * 0.6)
        return boxWidth
    }

    /** [mark] drawn at [x] on [baseline]; returns its width. */
    protected fun SvgBuilder.mark(x: Double, baseline: Double, mark: Mark): Double {
        val fill = mark.fill ?: return text(x, baseline, mark.text, mark.style)
        val height = mark.style.size * 1.4
        rect(x, baseline - mark.style.size * 0.36 - height / 2, mark.width, height, fill, radius = height * 0.15)
        text(x + mark.width / 2, baseline, mark.text, mark.style, anchor = Anchor.MIDDLE)
        return mark.width
    }

    /**
     * [label] at [x] on [baseline], then its [marks], the label cut to leave them room up to [end]; struck out when
     * [struck] (a cancelled train).
     */
    protected fun SvgBuilder.label(x: Double, baseline: Double, label: String, style: TextStyle, end: Double, marks: List<Mark> = emptyList(), struck: Boolean = false) {
        val gap = u * 0.35
        val room = marks.sumOf { it.width + gap }
        val width = text(x, baseline, label, style, maxWidth = maxOf(u * 2, end - x - room))
        if (struck) strike(x, baseline, width, style)
        var markX = x + width
        marks.forEach { markX += gap + mark(markX + gap, baseline, it) }
    }

    /** A line through a text of [width] drawn at [x] on [baseline] (a cancelled train). */
    protected fun SvgBuilder.strike(x: Double, baseline: Double, width: Double, style: TextStyle) =
        rect(x, baseline - style.size * 0.3, width, maxOf(1.0, style.size * 0.07), style.fill)

    companion object {
        private const val CARD_WIDTH: Int = 1200
        private const val FULL_WIDTH: Int = 1280

        /** Height of a link preview (`og:image`), 1200×630. */
        private const val CARD_HEIGHT: Int = 630

        /** The 1rem of the view in the image of the whole board, and at most on a card. */
        private const val FULL_UNIT: Double = 20.0
        private const val MAX_CARD_UNIT: Double = 28.0

        private const val PADDING: Double = 24.0
        private const val SUBTITLE: Double = 22.0
        private const val FOOTER: Double = 20.0

        /** The boards drawn, by their names given by the server (DeparturesResult.board), but the SNCF one ([SncfBoard]). */
        private val BOARDS: Map<String, (DeparturesImage) -> CountryBoardImage> =
            mapOf(
                "db" to ::DbBoard,
                "sbb" to ::SbbBoard,
                "sncb" to ::SncbBoard,
                "ns" to ::NsBoard,
                "rfi" to ::RfiBoard,
                "adif" to ::AdifBoard,
                "nationalRail" to ::NationalRailBoard,
            )

        /** The board named [board] is drawn (the SNCF one included). */
        fun draws(board: String): Boolean = board == "sncf" || board in BOARDS

        /** The board named [board] by the server (DeparturesResult.board), drawing [image]; null for a board not drawn. */
        fun of(board: String, image: DeparturesImage): CountryBoardImage? = BOARDS[board]?.invoke(image)
    }
}
