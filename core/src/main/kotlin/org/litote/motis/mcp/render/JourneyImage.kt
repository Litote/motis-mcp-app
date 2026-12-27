package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.JourneyResult
import org.litote.motis.mcp.dto.LegDto
import org.litote.motis.mcp.dto.LegPolylines
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.Polyline
import org.litote.motis.mcp.dto.PolylineCodec
import org.litote.motis.mcp.tools.hhmm
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.cos

/** Sizes of a [Layout] of the journey image, in pixels. */
private class JourneyMetrics(
    val width: Int,
    val padding: Double,
    val title: Double,
    val subtitle: Double,
    val headerHeight: Double,
    val rowHeight: Double,
    val time: Double,
    val info: Double,
    val badge: Double,
    val footer: Double,
    val footerHeight: Double,
    val maxRows: Int,
)

private val CARD_JOURNEY: JourneyMetrics =
    JourneyMetrics(
        width = 1200, padding = 48.0, title = 46.0, subtitle = 28.0, headerHeight = 160.0, rowHeight = 99.0, time = 36.0, info = 26.0,
        badge = 36.0, footer = 24.0, footerHeight = 72.0, maxRows = 4,
    )

private val FULL_JOURNEY: JourneyMetrics =
    JourneyMetrics(
        width = 1280, padding = 40.0, title = 38.0, subtitle = 24.0, headerHeight = 130.0, rowHeight = 84.0, time = 30.0, info = 22.0,
        badge = 30.0, footer = 20.0, footerHeight = 60.0, maxRows = 10,
    )

/** Sizes of the detail of an itinerary (the full image): its stops and legs, and their paths. */
private object Detail {
    const val GAP: Double = 32.0
    const val MAP_WIDTH: Double = 440.0
    const val MIN_HEIGHT: Double = 360.0
    const val STOP_HEIGHT: Double = 44.0
    const val LEG_HEIGHT: Double = 64.0
    const val WALK_HEIGHT: Double = 36.0
    const val TIME: Double = 22.0
    const val NAME: Double = 22.0
    const val INFO: Double = 18.0
    const val BADGE: Double = 28.0
    const val TIME_COLUMN: Double = 92.0

    /** The mark of another day ("J+1"), under the time of a stop. */
    const val SHIFT: Double = 14.0
    const val LINE: Double = 6.0
}

/**
 * The itinerary chosen in a view, as its link names it (`itinerary`, as ui/src/itinerary.ts): one by public transport by
 * its rank in the result, from 1 ("2": a link leaving now shows the second itinerary at the time it is opened, not a train
 * gone since); a direct one (walk, bike…) by its mode ("WALK"), its times being those of the request. The links made
 * before named one by public transport by the scheduled departure of its first leg and arrival of its last one, an
 * ISO-8601 interval ("2026-12-05T08:07:00Z/2026-12-05T12:02:00Z"): still read.
 */
sealed interface ChosenItinerary {
    /** The itinerary by public transport of rank [rank] (from 1) in the result. */
    data class Ranked(val rank: Int) : ChosenItinerary

    data class Transit(val departure: Instant, val arrival: Instant) : ChosenItinerary {
        companion object {
            /** The name of [itinerary], by public transport; null when its times cannot be read. */
            fun of(itinerary: ItineraryDto): Transit? =
                runCatching {
                    Transit(
                        parseInstant(itinerary.legs.firstOrNull()?.scheduledStartTime ?: itinerary.startTime),
                        parseInstant(itinerary.legs.lastOrNull()?.scheduledEndTime ?: itinerary.endTime),
                    )
                }.getOrNull()
        }
    }

    data class Direct(val mode: String) : ChosenItinerary {
        companion object {
            /** The name of [itinerary], a direct one; null without leg. */
            fun of(itinerary: ItineraryDto): Direct? = itinerary.legs.firstOrNull()?.let { Direct(it.mode) }
        }
    }

    companion object {
        private val MODE: Regex = Regex("[A-Z_]+")
        private val RANK: Regex = Regex("[1-9][0-9]{0,2}")

        /** The itinerary named by [value], the `itinerary` of a link; null when it names none (a link edited by hand). */
        fun parse(value: String): ChosenItinerary? {
            val text = value.trim()
            if (MODE.matches(text)) return Direct(text)
            if (RANK.matches(text)) return Ranked(text.toInt())
            val parts = text.split('/')
            if (parts.size != 2) return null
            return runCatching { Transit(parseInstant(parts[0]), parseInstant(parts[1])) }.getOrNull()
        }
    }
}

/**
 * Image of the itineraries of a journey (plan_journey), and its text alternative: the itineraries as in the list of the
 * view (times, duration, transfers, the badges of their lines); the full image adds the detail of the first one, its stops
 * and legs beside their paths ([polylines], from the `_meta` of the result, the map without its background).
 *
 * [at] is the time asked, written on the image: a link preview stays for days on the Mastodon servers. [selected] is the
 * itinerary chosen in the view (the `itinerary` of its link, see [ChosenItinerary]): its row is highlighted, in place of
 * the last one drawn when after them, and it is the one detailed in the full image; none found, the image is the one of
 * the journey.
 */
class JourneyImage(
    private val result: JourneyResult,
    private val polylines: LegPolylines?,
    private val layout: Layout,
    private val messages: Messages,
    private val at: Instant,
    private val site: String?,
    private val source: String?,
    maxRows: Int? = null,
    selected: ChosenItinerary? = null,
    /** The colors of the image: the light or dark theme of the views. */
    theme: Theme = Theme.LIGHT,
) : SharedImage {
    private val colors: Palette = theme.palette
    private val m: JourneyMetrics = if (layout == Layout.CARD) CARD_JOURNEY else FULL_JOURNEY

    /** The itineraries by public transport, then the direct ones (walk, bike…), with their paths. */
    private val transit: List<Pair<ItineraryDto, List<Polyline>?>> = result.itineraries.mapIndexed { i, it -> it to polylines?.itineraries?.getOrNull(i) }
    private val direct: List<Pair<ItineraryDto, List<Polyline>?>> = result.direct.mapIndexed { i, it -> it to polylines?.direct?.getOrNull(i) }

    /** The itinerary chosen in the view, if in the result. */
    private val chosen: Pair<ItineraryDto, List<Polyline>?>? =
        when (selected) {
            null -> null
            is ChosenItinerary.Ranked -> transit.getOrNull(selected.rank - 1)
            is ChosenItinerary.Transit -> transit.firstOrNull { (itinerary, _) -> ChosenItinerary.Transit.of(itinerary) == selected }
            is ChosenItinerary.Direct -> direct.firstOrNull { (itinerary, _) -> ChosenItinerary.Direct.of(itinerary) == selected }
        }

    /**
     * The itineraries drawn in the list, as in the view: the one chosen in place of the last one when after them (a direct
     * one, the 5th of a card), the image showing what the user chose.
     */
    private val itineraries: List<Pair<ItineraryDto, List<Polyline>?>> =
        (transit + direct).take(minOf(maxRows ?: m.maxRows, m.maxRows)).let { drawn ->
            if (chosen == null || drawn.isEmpty() || drawn.any { it === chosen }) drawn else drawn.dropLast(1) + chosen
        }

    /** Time zones of the origin and of the destination: of the legs for an address or a position, which have none. */
    private val tz: String? = originTimeZone(result)
    private val toTz: String? = destinationTimeZone(result)
    private val zone: ZoneId = zone(tz)

    /** The day asked at the origin: the times of the other days are marked (+1d), as in the view. */
    private val day: LocalDate = at.atZone(zone).toLocalDate()

    /**
     * The two places of the journey, e.g. "Paris – Frankfurt": an en dash, the embedded fonts have no arrow (the text
     * alternative has one, [ARROW]).
     */
    private fun title(separator: String = DASH): String = "${endName(result.from)}$separator${endName(result.to)}"

    /** The times of an itinerary, e.g. "08:02 – 12:02". */
    private fun times(itinerary: ItineraryDto, separator: String = DASH): String =
        "${time(itinerary.startTime, tz)}$separator${time(itinerary.endTime, toTz)}"

    /**
     * Under the title: the day of the first itinerary, else the day asked, e.g. "Sat, Dec 5" ("sam. 5 déc."), as the
     * subtitle of the view.
     */
    private val heading: String
        get() {
            val first = (result.itineraries.firstOrNull() ?: result.direct.firstOrNull())?.startTime
            val shown = first?.let { runCatching { Instant.parse(it).atZone(zone).toLocalDate() }.getOrNull() } ?: day
            return shown.format(DateTimeFormatter.ofLocalizedPattern("MMMEd").withLocale(Locale.forLanguageTag(messages.language)))
        }

    private val none: String get() = messages.t("itinerary.none")

    /** The detail of the itinerary chosen in the view, else of the first one, in the full image only. */
    private val detail: Pair<ItineraryDto, List<Polyline>?>? = (chosen ?: itineraries.firstOrNull())?.takeIf { layout == Layout.FULL }

    /**
     * The name of a place: "Start" or "Destination" for a position, that MOTIS names START or END (placeName of the
     * view).
     */
    private fun name(place: PlaceDto): String =
        when {
            place.stopId == null && place.name == "START" -> messages.t("itinerary.start")
            place.stopId == null && place.name == "END" -> messages.t("itinerary.end")
            else -> place.name
        }

    /** A place of the journey, with its city or region when its name has not it (endName of the view). */
    private fun endName(place: PlaceDto): String {
        val name = name(place)
        val area = place.area?.takeIf { !name.lowercase().contains(it.lowercase()) }
        return if (area != null) "$name ($area)" else name
    }

    private fun zone(tz: String?): ZoneId = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneOffset.UTC)

    /** [iso] at [tz], with the mark of another day than the journey ("+1d", "J+1"). */
    private fun time(iso: String?, tz: String?): String = listOfNotNull(hhmm(iso, tz), shift(iso, tz)).joinToString(" ")

    /** The mark of another day than the journey ("+1d", "J+1") of [iso] at [tz], or null on the day of the journey. */
    private fun shift(iso: String?, tz: String?): String? =
        iso?.let { runCatching { ChronoUnit.DAYS.between(day, Instant.parse(it).atZone(zone(tz)).toLocalDate()) }.getOrNull() }
            ?.takeIf { it != 0L }
            ?.let { messages.t("departures.dayShift", "shift" to if (it > 0) "+$it" else "-${-it}") }

    /**
     * The number shown beside the line of [leg]: the one of its train, unless its line has it already as a word ("ICE 104",
     * not "RE 12" for the train 1).
     */
    private fun trainNumber(leg: LegDto): String? =
        (leg.train?.number ?: leg.trainNumber)?.takeIf { number -> leg.line?.split(WORD_SEPARATOR)?.contains(number) != true }

    private fun duration(seconds: Long): String {
        val minutes = Math.round(seconds / 60.0)
        if (minutes < 60) return messages.t("duration.minutes", "minutes" to minutes)
        return messages.t("duration.hours", "hours" to minutes / 60, "minutes" to (minutes % 60).toString().padStart(2, '0'))
    }

    private fun isDirect(itinerary: ItineraryDto) = itinerary in result.direct && itinerary !in result.itineraries

    /** "3 h 52 · 1 transfer", and "direct" without transfer or without public transport (as the list of the view). */
    private fun summary(itinerary: ItineraryDto): String {
        val transfers =
            if (isDirect(itinerary) || itinerary.transfers == 0L) messages.t("itinerary.direct") else messages.plural("transfers", itinerary.transfers)
        return "${duration(itinerary.durationSeconds)} · $transfers"
    }

    private fun transit(leg: LegDto) = leg.tripId != null || leg.line != null

    /** The badges of an itinerary: its public transport legs, else its legs (walk, bike). */
    private fun badges(itinerary: ItineraryDto, height: Double): List<LineBadge> =
        itinerary.legs.filter(::transit).ifEmpty { itinerary.legs }.map { leg ->
            LineBadge(leg.mode, leg.line ?: modeLabel(leg.mode, messages), leg.routeColor, leg.routeTextColor, leg.train, height, palette = colors)
        }

    override fun svg(): Svg {
        val listHeight = m.rowHeight * maxOf(itineraries.size, 1)
        val detailHeight = detail?.let { Detail.GAP + maxOf(Detail.MIN_HEIGHT, timelineHeight(it.first)) + Detail.GAP } ?: 0.0
        val height = if (layout == Layout.CARD) 630 else (m.headerHeight + listHeight + detailHeight + m.footerHeight).toInt()
        return Svg.build(m.width, height, colors.background) {
            val right = m.width - m.padding
            // the two places in a smaller type when they do not fit, cut only below three quarters of its size
            val title = title()
            val titleSize = (m.title * (right - m.padding) / Fonts.bold.width(title, m.title)).coerceIn(m.title * 0.75, m.title)
            text(m.padding, m.padding + m.title * 0.9, title, TextStyle(titleSize, colors.text, bold = true), maxWidth = right - m.padding)
            text(m.padding, m.padding + m.title * 0.9 + m.subtitle * 1.6, heading, TextStyle(m.subtitle, colors.secondary))
            rect(m.padding, m.headerHeight - 2, right - m.padding, 2.0, colors.border)
            if (itineraries.isEmpty()) text(m.padding, m.headerHeight + m.rowHeight * 0.6, none, TextStyle(m.time * 0.8, colors.secondary))
            itineraries.forEachIndexed { index, (itinerary, _) -> row(m.headerHeight + index * m.rowHeight, index, itinerary) }
            detail?.let { (itinerary, paths) ->
                val top = m.headerHeight + listHeight + Detail.GAP
                val sectionHeight = maxOf(Detail.MIN_HEIGHT, timelineHeight(itinerary))
                map(m.padding, top, Detail.MAP_WIDTH, sectionHeight, itinerary, paths)
                timeline(m.padding + Detail.MAP_WIDTH + Detail.GAP, top, itinerary)
            }
            footer(height.toDouble())
        }
    }

    /** An itinerary of the list: its times and summary, then the badges of its lines, as many as fit. */
    private fun SvgBuilder.row(top: Double, index: Int, itinerary: ItineraryDto) {
        val right = m.width - m.padding
        if (itinerary == chosen?.first) {
            rect(0.0, top, m.width.toDouble(), m.rowHeight, colors.selected)
            rect(0.0, top, m.padding / 3, m.rowHeight, colors.accent)
        } else if (index % 2 == 1) {
            rect(0.0, top, m.width.toDouble(), m.rowHeight, colors.stripe)
        }
        val first = top + m.rowHeight * 0.42
        val x = m.padding + text(m.padding, first, times(itinerary), TextStyle(m.time, colors.text, bold = true)) + m.info
        text(x, first, summary(itinerary), TextStyle(m.info, colors.secondary), maxWidth = right - x)
        val center = top + m.rowHeight * 0.74
        var badgeX = m.padding
        val badges = badges(itinerary, m.badge * 0.85)
        for ((i, badge) in badges.withIndex()) {
            val rest = badges.size - i - 1
            val more = if (rest > 0) Fonts.bold.width("+$rest", m.info) + m.info else 0.0
            if (badgeX + badge.width + more > right) {
                text(badgeX, center + m.info * 0.36, "+${badges.size - i}", TextStyle(m.info, colors.secondary, bold = true))
                break
            }
            badge.draw(this, badgeX, center)
            badgeX += badge.width + m.info * 0.4
        }
    }

    /** Height of the timeline of an itinerary: a stop where a vehicle is boarded and left, its legs between. */
    private fun timelineHeight(itinerary: ItineraryDto): Double =
        itinerary.legs.sumOf { if (transit(it)) Detail.STOP_HEIGHT * 2 + Detail.LEG_HEIGHT else Detail.WALK_HEIGHT } +
            listOfNotNull(startWalk(itinerary), endWalk(itinerary)).size * Detail.STOP_HEIGHT

    /** The walk (or ride) an itinerary starts with, null when a vehicle is boarded at its origin: its start is a stop of its own. */
    private fun startWalk(itinerary: ItineraryDto): LegDto? = itinerary.legs.firstOrNull()?.takeIf { !transit(it) }

    /** The walk (or ride) an itinerary ends with, null when a vehicle is left at its destination. */
    private fun endWalk(itinerary: ItineraryDto): LegDto? = itinerary.legs.lastOrNull()?.takeIf { !transit(it) }

    /**
     * The stops and legs of [itinerary], from top to bottom: the time and name of the stop where a vehicle is boarded, the
     * badge of its line and where it goes, the stop where it is left, the walks between them; joined by a line in the
     * color of each vehicle.
     */
    private fun SvgBuilder.timeline(left: Double, top: Double, itinerary: ItineraryDto) {
        val right = m.width - m.padding
        val paths = LineColors.legs(itinerary.legs.map { LineColors.LegColor(it.mode, it.routeColor, it.train, transit(it)) }).map(colors::path)
        val lineX = left + Detail.TIME_COLUMN + Detail.LINE
        val textX = lineX + Detail.LINE + 14
        var y = top
        startWalk(itinerary)?.let { walk ->
            stop(left, lineX, textX, y, walk.startTime, end(walk.from, result.from, tz), colors.secondary)
            y += Detail.STOP_HEIGHT
        }
        itinerary.legs.forEachIndexed { index, leg ->
            if (!transit(leg)) {
                // a walk (a bike ride): dotted, its duration and distance
                walk(lineX, y, y + Detail.WALK_HEIGHT)
                val distance = leg.distanceMeters?.let { if (it < 1000) "${Math.round(it)} m" else String.format(Locale.forLanguageTag(messages.language), "%.1f km", it / 1000) }
                val walk = listOfNotNull(modeLabel(leg.mode, messages), duration(leg.durationSeconds), distance).joinToString(" · ")
                text(textX, y + Detail.WALK_HEIGHT / 2 + Detail.INFO * 0.36, walk, TextStyle(Detail.INFO, colors.secondary), maxWidth = right - textX)
                y += Detail.WALK_HEIGHT
                return@forEachIndexed
            }
            val color = paths[index]
            rect(lineX - Detail.LINE / 2, y + Detail.STOP_HEIGHT / 2, Detail.LINE, Detail.STOP_HEIGHT + Detail.LEG_HEIGHT, color)
            stop(left, lineX, textX, y, leg.startTime, leg.from, color)
            y += Detail.STOP_HEIGHT
            val badge = LineBadge(leg.mode, leg.line ?: modeLabel(leg.mode, messages), leg.routeColor, leg.routeTextColor, leg.train, Detail.BADGE, palette = colors)
            val badgeCenter = y + Detail.LEG_HEIGHT * 0.36
            badge.draw(this, textX, badgeCenter)
            // the number of a train with a logo is in its badge
            val number = leg.train?.mission ?: trainNumber(leg)?.takeIf { leg.train?.logo == null }
            val numberWidth =
                number?.let { text(textX + badge.width + 10, badgeCenter + Detail.INFO * 0.36, it, TextStyle(Detail.INFO, colors.secondary, bold = true)) + 10 } ?: 0.0
            val directionX = textX + badge.width + 10 + numberWidth
            text(directionX, badgeCenter + Detail.NAME * 0.36, direction(leg), TextStyle(Detail.NAME, colors.text), maxWidth = right - directionX)
            val stops = leg.intermediateStops.orEmpty().size
            val info =
                listOfNotNull(
                    if (stops > 0) messages.plural("itinerary.stops", stops.toLong()) else messages.t("itinerary.nonstop"),
                    duration(leg.durationSeconds),
                    leg.agency,
                ).joinToString(" · ")
            text(textX, y + Detail.LEG_HEIGHT * 0.82, info, TextStyle(Detail.INFO, colors.secondary), maxWidth = right - textX)
            y += Detail.LEG_HEIGHT
            stop(left, lineX, textX, y, leg.endTime, leg.to, color)
            y += Detail.STOP_HEIGHT
        }
        endWalk(itinerary)?.let { walk -> stop(left, lineX, textX, y, walk.endTime, end(walk.to, result.to, toTz), colors.secondary) }
    }

    /** Where the vehicle of [leg] goes: its terminus for a RER train with a mission code, else its headsign. */
    private fun direction(leg: LegDto): String =
        if (leg.train?.mission != null) leg.terminus ?: name(leg.to) else leg.headsign ?: name(leg.to)

    /** The [place] of the walk at an end of the journey, named as this [end] of the journey, at [zone] when it has no time zone. */
    private fun end(place: PlaceDto, end: PlaceDto, zone: String?): PlaceDto = place.copy(name = endName(end), tz = place.tz ?: zone)

    /** A stop of the timeline: its time, a point on the line, its name and track. */
    private fun SvgBuilder.stop(left: Double, lineX: Double, textX: Double, top: Double, iso: String, place: PlaceDto, color: String) {
        val right = m.width - m.padding
        val center = top + Detail.STOP_HEIGHT / 2
        // a place that is not a stop (the end of an on-demand ride) has no time zone: the one of the journey
        val time = hhmm(iso, place.tz ?: tz)
        val shift = shift(iso, place.tz ?: tz)
        if (shift == null) {
            text(left, center + Detail.TIME * 0.36, time, TextStyle(Detail.TIME, colors.text, bold = true), maxWidth = Detail.TIME_COLUMN - 8)
        } else {
            // the mark of another day under the time: both do not fit in the column
            text(left, center - 1, time, TextStyle(Detail.TIME, colors.text, bold = true), maxWidth = Detail.TIME_COLUMN - 8)
            text(left, center + Detail.SHIFT + 2, shift, TextStyle(Detail.SHIFT, colors.secondary, bold = true), maxWidth = Detail.TIME_COLUMN - 8)
        }
        circle(lineX, center, Detail.LINE * 1.3, colors.background, Stroke(color, Detail.LINE * 0.7))
        val track = place.track?.takeIf { it.isNotBlank() }?.let { messages.t("track", "track" to it) }
        val trackWidth = track?.let { Fonts.regular.width(it, Detail.INFO) + Detail.INFO } ?: 0.0
        val nameWidth = text(textX, center + Detail.NAME * 0.36, name(place), TextStyle(Detail.NAME, colors.text, bold = true), maxWidth = right - textX - trackWidth)
        track?.let { text(textX + nameWidth + Detail.INFO, center + Detail.NAME * 0.36, it, TextStyle(Detail.INFO, colors.secondary)) }
    }

    /** A walk of the timeline: a dotted line. */
    private fun SvgBuilder.walk(x: Double, top: Double, bottom: Double) {
        polyline(listOf(x to top + 4, x to bottom - 4), colors.secondary, Detail.LINE * 0.6, dash = Detail.LINE * 0.4)
    }

    /**
     * The paths of the legs of [itinerary] in the box [left], [top], [width]×[height], without a map behind them: in the
     * color of their vehicle, the walks dotted, the stops where it changes of vehicle as points. A leg without path is a
     * straight line between its ends.
     */
    private fun SvgBuilder.map(left: Double, top: Double, width: Double, height: Double, itinerary: ItineraryDto, paths: List<Polyline>?) {
        rect(left, top, width, height, colors.map, radius = 12.0)
        val legs =
            itinerary.legs.mapIndexed { i, leg ->
                val path = paths?.getOrNull(i)?.takeIf { it.points.isNotEmpty() }?.let { runCatching { PolylineCodec.decode(it.points, it.precision) }.getOrNull() }
                path?.takeIf { it.size >= 2 } ?: listOf(leg.from.lat to leg.from.lon, leg.to.lat to leg.to.lon)
            }
        val points = legs.flatten()
        if (points.isEmpty()) return
        // equirectangular projection at the middle latitude: right for the extent of a journey
        val scaleX = cos(Math.toRadians((points.minOf { it.first } + points.maxOf { it.first }) / 2))
        val xs = points.map { it.second * scaleX }
        val ys = points.map { -it.first }
        val margin = 28.0
        val spanX = (xs.max() - xs.min()).coerceAtLeast(1e-6)
        val spanY = (ys.max() - ys.min()).coerceAtLeast(1e-6)
        val scale = minOf((width - margin * 2) / spanX, (height - margin * 2) / spanY)
        val offsetX = left + (width - spanX * scale) / 2 - xs.min() * scale
        val offsetY = top + (height - spanY * scale) / 2 - ys.min() * scale
        fun project(p: Pair<Double, Double>) = (p.second * scaleX * scale + offsetX) to (-p.first * scale + offsetY)

        val pathColors = LineColors.legs(itinerary.legs.map { LineColors.LegColor(it.mode, it.routeColor, it.train, transit(it)) }).map(colors::path)
        legs.forEachIndexed { i, path ->
            val projected = path.map(::project)
            if (transit(itinerary.legs[i])) {
                polyline(projected, colors.background, Detail.LINE + 4)
                polyline(projected, pathColors[i], Detail.LINE)
            } else {
                polyline(projected, colors.secondary, Detail.LINE * 0.6, dash = Detail.LINE * 0.4)
            }
        }
        // the ends of the legs: the start and the destination bigger
        val ends = legs.flatMap { listOf(it.first(), it.last()) }
        ends.forEachIndexed { i, p ->
            val (x, y) = project(p)
            val end = i == 0 || i == ends.size - 1
            circle(x, y, if (end) 8.0 else 5.0, if (end) colors.text else colors.background, Stroke(colors.text, 2.5))
        }
        // the names of the stations where a vehicle is boarded or left, those too close to a named one left out
        val named = mutableListOf<Pair<Double, Double>>()
        itinerary.legs.forEachIndexed { i, leg ->
            if (!transit(leg)) return@forEachIndexed
            listOf(legs[i].first() to name(leg.from), legs[i].last() to name(leg.to)).forEach { (point, name) ->
                val (x, y) = project(point)
                if (named.any { (nx, ny) -> Math.abs(nx - x) < MAP_LABEL_SPACING && Math.abs(ny - y) < MAP_LABEL * 1.6 }) return@forEach
                named += x to y
                mapLabel(x, y, name, left, left + width)
            }
        }
    }

    /** The name of a station beside its point at [x], [y], on its right unless it would leave the box [left]..[right]. */
    private fun SvgBuilder.mapLabel(x: Double, y: Double, name: String, left: Double, right: Double) {
        val shown = fit(name, Fonts.bold, MAP_LABEL, (right - left) * 0.6)
        val width = Fonts.bold.width(shown, MAP_LABEL)
        val onRight = x + 14 + width <= right - 8
        val textX = if (onRight) x + 14 else maxOf(left + 8, x - 14 - width)
        val top = y - MAP_LABEL * 0.75
        rect(textX - 4, top, width + 8, MAP_LABEL * 1.4, colors.background, radius = 4.0)
        text(textX, y + MAP_LABEL * 0.36, shown, TextStyle(MAP_LABEL, colors.text, bold = true))
    }

    private fun SvgBuilder.footer(height: Double) {
        val baseline = height - m.footerHeight / 2 + m.footer * 0.36
        rect(0.0, height - m.footerHeight, m.width.toDouble(), m.footerHeight, colors.stripe)
        rect(0.0, height - m.footerHeight, m.width.toDouble(), 1.0, colors.border)
        site?.let { text(m.padding, baseline, it, TextStyle(m.footer, colors.text, bold = true)) }
        source?.let { text(m.width - m.padding, baseline, it, TextStyle(m.footer, colors.secondary), anchor = Anchor.END) }
    }

    override fun undrawableText(): String? =
        sequence {
            yield(title())
            yield(heading)
            if (itineraries.isEmpty()) yield(none)
            itineraries.forEach { (itinerary, _) ->
                yield(times(itinerary))
                yield(summary(itinerary))
                badges(itinerary, m.badge).forEach { yieldAll(it.texts) }
            }
            detail?.first?.legs?.forEach { leg ->
                yield(name(leg.from))
                yield(name(leg.to))
                yield(direction(leg))
                leg.agency?.let { yield(it) }
                trainNumber(leg)?.let { yield(it) }
                leg.train?.mission?.let { yield(it) }
                // the track beside the stop (stop()), only when it is drawn
                leg.from.track?.takeIf { it.isNotBlank() }?.let { yield(it) }
                leg.to.track?.takeIf { it.isNotBlank() }?.let { yield(it) }
            }
            site?.let { yield(it) }
            source?.let { yield(it) }
        }.firstOrNull { !DeparturesImage.drawable(it) }

    /** The itineraries of [altText], or its line telling there are none. */
    override fun altTextResults(): Int = maxOf(1, itineraries.size)

    /** Text alternative: the itineraries, one a line, then the legs of the first one in the full image. */
    override fun altText(): String =
        buildString {
            append(title(ARROW)).append(" · ").append(heading)
            if (itineraries.isEmpty()) append('\n').append(none)
            val lines =
                itineraries.map { (itinerary, _) ->
                    val lines = itinerary.legs.filter(::transit).mapNotNull { leg -> listOfNotNull(leg.line, leg.train?.mission ?: trainNumber(leg)).joinToString(" ").ifEmpty { null } }
                    listOf(times(itinerary, ARROW), summary(itinerary))
                        .plus(lines.joinToString(", ").ifEmpty { null })
                        .filterNotNull()
                        .joinToString(" · ")
                } +
                    detail?.first?.let(::detailLines).orEmpty()
            for (line in lines) {
                if (length + line.length + 1 > DeparturesImage.MAX_ALT_TEXT) break
                append('\n').append(line)
            }
        }

    /** The legs of [itinerary] in the text alternative: its vehicles, and the walks from its origin and to its destination. */
    private fun detailLines(itinerary: ItineraryDto): List<String> =
        itinerary.legs.filter { transit(it) || it === startWalk(itinerary) || it === endWalk(itinerary) }.map { leg ->
            val start = leg === startWalk(itinerary)
            val end = leg === endWalk(itinerary)
            listOfNotNull(
                "${time(leg.startTime, leg.from.tz ?: if (end && !start) toTz else tz)} ${if (start) endName(result.from) else name(leg.from)}",
                leg.from.track?.takeIf { it.isNotBlank() }?.let { messages.t("track", "track" to it) },
                if (transit(leg)) leg.line else "${modeLabel(leg.mode, messages)} ${duration(leg.durationSeconds)}",
                "${time(leg.endTime, leg.to.tz ?: if (start && !end) tz else toTz)} ${if (end) endName(result.to) else name(leg.to)}",
            ).joinToString(" · ")
        }

    companion object {
        private const val DASH: String = " – "

        private val WORD_SEPARATOR: Regex = Regex("""[\s\-_/]+""")

        /**
         * Time zone of the origin of [result]: for an address or a position (MOTIS gives a time zone to the stops only),
         * the first one of its legs, the walk from it having none: the one of the stop where it goes.
         */
        internal fun originTimeZone(result: JourneyResult): String? =
            result.from.tz ?: (result.itineraries + result.direct).firstNotNullOfOrNull { itinerary -> itinerary.legs.firstNotNullOfOrNull { it.from.tz ?: it.to.tz } }

        /** Time zone of the destination of [result]: for an address or a position, the last one of its legs. */
        internal fun destinationTimeZone(result: JourneyResult): String? =
            result.to.tz ?: (result.itineraries + result.direct).firstNotNullOfOrNull { itinerary -> itinerary.legs.asReversed().firstNotNullOfOrNull { it.to.tz ?: it.from.tz } }

        /** Size of the names of the stations on the map, and the space between two of them. */
        private const val MAP_LABEL: Double = 15.0
        private const val MAP_LABEL_SPACING: Double = 120.0
        private const val ARROW: String = " → "
    }
}
