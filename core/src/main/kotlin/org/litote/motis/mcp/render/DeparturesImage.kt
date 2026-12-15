package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.RAIL_MODE_LABELS
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.tools.hhmm
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Format of an image: the preview of a link (small, few rows, big text) or the whole result. */
enum class Layout(val value: String) {
    /** Link preview (`og:image`): 1200×630, shown about 640×360 by Mastodon. */
    CARD("card"),

    /** Image of the whole result, to attach to a post: 1280 wide. */
    FULL("full"),
    ;

    companion object {
        fun of(value: String?): Layout? = if (value.isNullOrBlank()) CARD else entries.firstOrNull { it.value == value }
    }
}

/** Sizes of a [Layout], in pixels. */
private class Metrics(
    val width: Int,
    val padding: Double,
    val title: Double,
    val subtitle: Double,
    val headerHeight: Double,
    val rowHeight: Double,
    val time: Double,
    val badge: Double,
    val label: Double,
    val status: Double,
    val footer: Double,
    val footerHeight: Double,
    val maxRows: Int,
) {
    val timeWidth: Double = time * 2.9
    val badgeHeight: Double = badge * 1.7
    val badgeMaxWidth: Double = badge * 6.5
    val trackSize: Double = badgeHeight
}

/** The rows of a card at most: its rows, and the units of the boards of the countries ([CountryBoardImage]), sized for them. */
internal const val CARD_MAX_ROWS: Int = 5

private val CARD_METRICS: Metrics =
    Metrics(
        width = 1200, padding = 48.0, title = 52.0, subtitle = 30.0, headerHeight = 178.0, rowHeight = 76.0, time = 40.0, badge = 26.0,
        label = 34.0, status = 28.0, footer = 24.0, footerHeight = 72.0, maxRows = CARD_MAX_ROWS,
    )

private val FULL_METRICS: Metrics =
    Metrics(
        width = 1280, padding = 40.0, title = 40.0, subtitle = 24.0, headerHeight = 140.0, rowHeight = 60.0, time = 30.0, badge = 20.0,
        label = 26.0, status = 22.0, footer = 20.0, footerHeight = 60.0, maxRows = 100,
    )

/**
 * Image of a departures board, and its text alternative: like the boards of the stations of its country for a railway
 * station of France ([SncfBoard]), Germany, Italy, Spain, Belgium, the United Kingdom, Switzerland or the Netherlands
 * ([CountryBoardImage]), else in the generic style of the views, in their light or dark [Theme].
 *
 * [at] is the time of the data, written on the image: a link preview stays for days on the Mastodon servers.
 * [site] (e.g. `errance.litote.org`) and [source] (e.g. `Transitous`) are written in the footer. [maxRows]: the rows
 * drawn at most, fewer than the departures of the [result] when it has more for the board of a country (only its trains
 * drawn).
 */
class DeparturesImage(
    internal val result: DeparturesResult,
    internal val layout: Layout,
    internal val messages: Messages,
    private val at: Instant,
    internal val site: String?,
    internal val source: String?,
    maxRows: Int? = null,
    /** The station the trains go through (come from for the arrivals), chosen in the view: the board shows only them. */
    private val via: String? = null,
    /** The theme of the generic board; the boards of the countries keep the colors of the stations. */
    theme: Theme = Theme.LIGHT,
) : SharedImage {
    private val colors: Palette = theme.palette
    private val metrics: Metrics = if (layout == Layout.CARD) CARD_METRICS else FULL_METRICS
    private val maxRows: Int = minOf(maxRows ?: metrics.maxRows, metrics.maxRows)
    private val tz: String? = result.stop.tz

    /**
     * The board of the stations of the country of a railway station (chosen by the server: DeparturesResult.board), with
     * trains among the departures; null for the generic board.
     */
    private val board: String? =
        result.board?.takeIf { board -> CountryBoardImage.draws(board) && result.stopTimes.any { onBoard(board, it) } }

    /**
     * The rows drawn: only the trains on the board of a country, in the order of their scheduled times (a late train
     * keeps its place, as at the stations), as in the view.
     */
    internal val rows: List<StopTimeDto> =
        board?.let { board ->
            result.stopTimes
                .filter { onBoard(board, it) }
                .sortedBy { st -> (st.scheduledTime ?: st.time)?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.MAX }
                .take(this.maxRows)
        } ?: result.stopTimes.take(this.maxRows)

    /**
     * Marks the theoretical times (without real time) on a board mixing them with real ones: they cannot be told from
     * the times on time otherwise. Not when none has real time (a feed without it), as in the view. On the board of a
     * country, among the rows drawn only: the image does not show the other departures (the view lists them all).
     */
    internal val markTheoretical: Boolean = rows.any { !it.cancelled && !it.realTime } && rows.any { it.realTime }

    /** Scheduled time of a departure (its expected one without it), "--:--" for a time that is not an ISO instant. */
    internal fun scheduledTime(st: StopTimeDto): String = runCatching { hhmm(st.scheduledTime ?: st.time, tz) }.getOrDefault("--:--")

    /** Width of the badges column: the widest badge of the rows, so that their destinations are aligned. */
    private val badgeColumn: Double = rows.maxOfOrNull { badgeWidth(badgeText(it)) } ?: 0.0

    private fun badgeText(st: StopTimeDto): String =
        fit(st.line.ifBlank { st.mode }, Fonts.bold, metrics.badge, metrics.badgeMaxWidth - metrics.badge)

    private fun badgeWidth(text: String): Double = maxOf(metrics.badgeHeight * 1.4, Fonts.bold.width(text, metrics.badge) + metrics.badge)

    internal val title: String get() = messages.t(if (result.arriveBy) "departures.arrivals" else "departures.departures")

    /** The message of an empty board. */
    internal val none: String get() = messages.t(if (result.arriveBy) "departures.noneArrivals" else "departures.none")

    private val zone: ZoneId = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneOffset.UTC)

    /** Day of the board at the stop. */
    private val boardDay: LocalDate = at.atZone(zone).toLocalDate()

    /**
     * Under the name of the stop: departures or arrivals, the day and the time of the data, then the station chosen in the
     * view, e.g. "Departures · Sat, Dec 5 · 14:05 · via Lyon Part-Dieu" ("Départs · sam. 5 déc. · 14:05 · vers Lyon
     * Part-Dieu"): a link preview stays for days on the Mastodon servers. The station last, a long one cut rather than the
     * time; left out when the fonts cannot draw it, the board drawn all the same.
     */
    internal val heading: String
        get() =
            listOfNotNull(
                title,
                day,
                hhmm(at.toString(), tz),
                via
                    ?.takeIf { drawable(it) }
                    ?.let { messages.t(if (result.arriveBy) "departures.headingFrom" else "departures.headingVia", "station" to it) },
            ).joinToString(" · ")

    /** The day of the board in the language of the image, e.g. "Sat, Dec 5". */
    private val day: String
        get() = boardDay.format(DateTimeFormatter.ofLocalizedPattern("MMMEd").withLocale(Locale.forLanguageTag(messages.language)))

    /** The mark of a time on another day than the board, e.g. "+1d" ("J+1" in French), as in the view; else null. */
    internal fun dayShift(st: StopTimeDto): String? {
        val time = st.scheduledTime ?: st.time ?: return null
        val days = runCatching { ChronoUnit.DAYS.between(boardDay, Instant.parse(time).atZone(zone).toLocalDate()) }.getOrDefault(0L)
        if (days == 0L) return null
        // a hyphen, not the minus sign of the view (U+2212): the embedded fonts do not have it
        return messages.t("departures.dayShift", "shift" to if (days > 0) "+$days" else "-${-days}")
    }

    /** The image, drawn once: [undrawableText] checks the texts written while drawing it, then it is rasterized. */
    private val drawn: Svg by lazy { draw() }

    override fun svg(): Svg = drawn

    private fun draw(): Svg {
        when (board) {
            null -> Unit
            "sncf" -> return SncfBoard(this).svg()
            else -> CountryBoardImage.of(board, this)?.let { return it.svg() }
        }
        val m = metrics
        val listHeight = if (rows.isEmpty()) m.rowHeight else m.rowHeight * rows.size
        val height =
            if (layout == Layout.CARD) 630 else (m.headerHeight + listHeight + m.footerHeight).toInt()
        return Svg.build(m.width, height, colors.background) {
            val right = m.width - m.padding
            text(m.padding, m.padding + m.title * 0.9, result.stop.name, TextStyle(m.title, colors.text, bold = true), maxWidth = right - m.padding)
            text(m.padding, m.padding + m.title * 0.9 + m.subtitle * 1.6, heading, TextStyle(m.subtitle, colors.secondary), maxWidth = right - m.padding)
            rect(m.padding, m.headerHeight - 2, right - m.padding, 2.0, colors.border)
            if (rows.isEmpty()) {
                text(m.padding, m.headerHeight + m.rowHeight * 0.62, none, TextStyle(m.label, colors.secondary))
            }
            rows.forEachIndexed { index, st -> row(m.headerHeight + index * m.rowHeight, index, st) }
            footer(height.toDouble())
        }
    }

    private fun SvgBuilder.row(top: Double, index: Int, st: StopTimeDto) {
        val m = metrics
        val right = m.width - m.padding
        if (index % 2 == 1) rect(0.0, top, m.width.toDouble(), m.rowHeight, colors.stripe)
        val baseline = top + m.rowHeight / 2 + m.label * 0.35
        val center = top + m.rowHeight / 2
        val scheduled = scheduledTime(st)
        text(m.padding, top + m.rowHeight / 2 + m.time * 0.36, scheduled, TextStyle(m.time, if (st.cancelled) colors.danger else colors.text, bold = true))

        // line badge, in the colors of the line
        val badgeX = m.padding + m.timeWidth
        val badgeText = badgeText(st)
        val badgeWidth = badgeWidth(badgeText)
        // the text color of the line only on its own color: on the gray of a line without color, white
        val lineColor = color(st.routeColor)
        val lineTextColor = lineColor?.let { color(st.routeTextColor) } ?: "#ffffff"
        val badgeColor = lineColor ?: colors.badge
        val outline = colors.badgeOutline(badgeColor)?.let { Stroke(it, 2.0) }
        rect(badgeX, center - m.badgeHeight / 2, badgeWidth, m.badgeHeight, badgeColor, radius = m.badgeHeight * 0.18, stroke = outline)
        text(badgeX + badgeWidth / 2, center + m.badge * 0.36, badgeText, TextStyle(m.badge, lineTextColor, bold = true), anchor = Anchor.MIDDLE)

        // track, at the right
        var end = right
        st.track?.takeIf { it.isNotBlank() }?.let { track ->
            val shown = fit(track, Fonts.bold, m.status, m.trackSize * 1.6)
            val boxWidth = maxOf(m.trackSize, Fonts.bold.width(shown, m.status) + m.status * 0.8)
            rect(right - boxWidth, center - m.trackSize / 2, boxWidth, m.trackSize, "none", radius = m.trackSize * 0.18, stroke = Stroke(colors.text, 2.0))
            text(right - boxWidth / 2, center + m.status * 0.36, shown, TextStyle(m.status, colors.text, bold = true), anchor = Anchor.MIDDLE)
            end = right - boxWidth - m.status
        }

        // state: cancelled, delay, on time (real time only)
        val (state, stateColor) = state(st) ?: (null to null)
        if (state != null && stateColor != null) {
            end -= text(end, center + m.status * 0.36, state, TextStyle(m.status, stateColor, bold = st.cancelled || delay(st) > 0), anchor = Anchor.END) + m.status
        }

        // before the destination: the mark of a departure on another day than the board
        var labelX = badgeX + badgeColumn + m.badge
        dayShift(st)?.let { labelX += text(labelX, baseline, it, TextStyle(m.label * 0.8, colors.secondary, bold = true)) + m.label * 0.4 }
        text(labelX, baseline, label(st), TextStyle(m.label, if (st.cancelled) colors.secondary else colors.text), maxWidth = end - labelX)
    }

    private fun SvgBuilder.footer(height: Double) {
        val m = metrics
        val baseline = height - m.footerHeight / 2 + m.footer * 0.36
        rect(0.0, height - m.footerHeight, m.width.toDouble(), m.footerHeight, colors.stripe)
        rect(0.0, height - m.footerHeight, m.width.toDouble(), 1.0, colors.border)
        site?.let { text(m.padding, baseline, it, TextStyle(m.footer, colors.text, bold = true)) }
        source?.let { text(m.width - m.padding, baseline, it, TextStyle(m.footer, colors.secondary), anchor = Anchor.END) }
    }

    override fun undrawableText(): String? = svg().texts.firstOrNull { !drawable(it) }

    /** Text alternative of the image: the same rows, one a line. */
    override fun altText(): String =
        buildString {
            append(title).append(" · ").append(result.stop.name).append(" · ").append(heading.removePrefix("$title · "))
            if (rows.isEmpty()) append('\n').append(none)
            rows.forEach { st ->
                val line =
                    listOfNotNull(
                        scheduledTime(st),
                        dayShift(st),
                        lineText(st),
                        label(st),
                        st.track?.takeIf { it.isNotBlank() }?.let { messages.t("track", "track" to it) },
                        state(st)?.first,
                    ).joinToString(" · ")
                if (length + line.length + 1 > MAX_ALT_TEXT) return@buildString
                append('\n').append(line)
            }
        }

    /** The line of a row in the text alternative: the brand and the number of a train of the board of a country ("TGV INOUI 6633"). */
    private fun lineText(st: StopTimeDto): String? {
        val train = st.train?.takeIf { board != null }
        val name = train?.pictogram ?: train?.brand ?: st.line.ifBlank { null }
        val number = (train?.mission ?: train?.number)?.let { if (board == "db") dbTrainNumber(it) else it }
        return listOfNotNull(name, number).joinToString(" ").ifEmpty { null }
    }

    /**
     * The end of the trip: its destination, or its origin on an arrivals board. On the board of a country, its last stop
     * (its first for an arrival), as in the view: the headsign of a RER train is its mission code. A stop of a blank name
     * (a bad feed) is not the end: the headsign for a departure, the first stop with a name for an arrival (its headsign
     * is where it goes, the station itself: none when no stop has a name, the headsign only when the stops are unknown).
     */
    internal fun label(st: StopTimeDto): String =
        when {
            result.arriveBy -> st.stops?.takeIf { it.isNotEmpty() }?.let { stops -> stops.firstOrNull { it.name.isNotBlank() }?.name.orEmpty() } ?: st.headsign
            board != null -> st.stops?.lastOrNull()?.name?.takeIf { it.isNotBlank() } ?: st.headsign
            else -> st.headsign
        }

    internal fun delay(st: StopTimeDto): Long {
        if (!st.realTime) return 0
        val time = st.time ?: return 0
        val scheduled = st.scheduledTime ?: return 0
        // rounded to the minute, as in the view (delayMinutes of ui/src/shared/format.ts)
        return runCatching { Math.round(Duration.between(Instant.parse(scheduled), Instant.parse(time)).toMillis() / 60_000.0) }.getOrDefault(0)
    }

    private fun state(st: StopTimeDto): Pair<String, String>? {
        val delay = delay(st)
        return when {
            st.cancelled -> messages.t("departures.cancelled") to colors.danger
            delay > 0 -> messages.t("departures.delay", "minutes" to delay) to colors.warning
            st.realTime -> messages.t("departures.onTime") to colors.success
            else -> null
        }
    }

    internal fun color(value: String?): String? = value?.trim()?.removePrefix("#")?.takeIf { HEX.matches(it) }?.let { "#$it" }

    companion object {
        /** The departure is on the [board] of a country: its trains (and the trams of Île-de-France on the SNCF board). */
        internal fun onBoard(board: String, st: StopTimeDto): Boolean = if (board == "sncf") SncfBoard.onBoard(st) else st.mode in RAIL_MODE_LABELS

        /** Longest text alternative: the limit of the old Mastodon versions is 1 500 characters. */
        const val MAX_ALT_TEXT: Int = 1400

        private val HEX: Regex = Regex("[0-9a-fA-F]{6}")

        /** True when the fonts of the images can draw [text], without the characters the SVG drops (control characters of a bad feed). */
        fun drawable(text: String): Boolean {
            val drawn = SvgBuilder.drawable(text)
            return Fonts.regular.covers(drawn) && Fonts.bold.covers(drawn)
        }
    }
}
