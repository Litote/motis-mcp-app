package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.litote.motis.client.model.Mode
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.StopTimesQuery
import org.litote.motis.mcp.UnknownStopException
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.dto.withTrains
import org.litote.motis.mcp.dto.LocalizedNames
import org.litote.motis.mcp.dto.DEPARTURES_VIEW_FIELDS
import org.litote.motis.mcp.dto.DeparturesResult
import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.STATION_RADIUS
import org.litote.motis.mcp.dto.StationLineDto
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.dto.StopTimesCursor
import org.litote.motis.mcp.dto.TabBoard
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.dto.UnmatchedDto
import org.litote.motis.mcp.dto.lineName
import org.litote.motis.mcp.dto.matchingLines
import org.litote.motis.mcp.dto.distinctTrains
import org.litote.motis.mcp.dto.followedBy
import org.litote.motis.mcp.dto.label
import org.litote.motis.mcp.dto.onLines
import org.litote.motis.mcp.dto.stationLines
import org.litote.motis.mcp.dto.withStops
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.dto.via
import org.litote.motis.mcp.dto.withAlerts
import org.litote.motis.mcp.dto.withNearbyTrains
import org.litote.motis.mcp.dto.withRealTimeOf
import org.litote.motis.mcp.render.StationTabs
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val RAIL_LABELS: List<String> = TRAIN_MODES.map { it.label() } + Mode.RAIL.label()

internal fun DeparturesResult.summary(via: String? = null): String =
    buildString {
        val what = if (arriveBy) "Arrivals" else "Departures"
        val through = via?.let { if (arriveBy) " from $it" else " via $it" } ?: ""
        appendLine("$what at ${stop.name} (stopId=\"${stop.stopId}\")$through:")
        if (stopTimes.isEmpty()) appendLine(if (unmatched == null) "none in the requested period." else "none of the requested lines or through the requested place among the next ones.")
        unmatched?.let { appendUnmatched(it, arriveBy) }
        stopTimes.forEach { appendLine(stopTimeLine(it)) }
        appendAlerts(alerts)
        stationLines?.let { lines ->
            appendLine("Lines of the station (departures with station=true, modes and lines):")
            lines.groupBy { it.mode }.forEach { (mode, l) -> appendLine("- $mode: ${l.joinToString { line -> line.line + (line.agency.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") }}") }
        }
    }.trimEnd()

/** The destinations (origins) and lines read when none matched the request (see [DeparturesResult.unmatched]). */
private fun StringBuilder.appendUnmatched(unmatched: UnmatchedDto, arriveBy: Boolean) {
    if (unmatched.directions.isNotEmpty()) appendLine("${if (arriveBy) "Origins" else "Destinations"} of the next ones: ${unmatched.directions.joinToString()}")
    if (unmatched.lines.isNotEmpty()) appendLine("Their lines: ${unmatched.lines.joinToString()}")
}

/** Line of a departure (an arrival) [st] of this board in its summary. */
private fun DeparturesResult.stopTimeLine(st: StopTimeDto): String {
    val delay = if (st.realTime && st.time != st.scheduledTime) " (scheduled ${hhmm(st.scheduledTime, stop.tz)})" else ""
    val cancelled = if (st.cancelled) " CANCELLED" else ""
    val track = st.track?.let { " track $it" } ?: ""
    val source = st.realTimeSource?.let { " (real time: $it)" } ?: ""
    val twin = st.realTimeTripId?.let { " realTimeTripId=\"$it\"" } ?: ""
    // an arrival comes from somewhere: its destination is often this station
    val origin = if (arriveBy) st.stops?.firstOrNull()?.let { " from ${it.name}" } ?: "" else ""
    return "- ${hhmm(st.time, stop.tz)}$delay ${st.mode} ${st.line}$origin → ${st.headsign}$track$cancelled$source${alertRefs(st.alerts)} tripId=\"${st.tripId}\"$twin"
}

/** Text description of an itinerary, one line per leg. */
internal fun ItineraryDto.describe(): String =
    buildString {
        val tz = legs.firstOrNull()?.from?.tz
        // the stops first: the itineraries between two cities do not all leave from the same station
        val stops = withStops()
        val ends = stops.departure?.let { "${it.name} → ${stops.arrival?.name}: " } ?: ""
        val at = stops.transferStops?.let { " at ${it.joinToString()}" } ?: ""
        appendLine(
            "$ends${hhmm(startTime, tz)} → ${hhmm(endTime, legs.lastOrNull()?.to?.tz)}, ${durationSeconds / 60} min, $transfers transfer(s)$at",
        )
        legs.forEach { leg ->
            val line = leg.line?.let { " $it" } ?: ""
            val headsign = leg.headsign?.let { " → $it" } ?: ""
            // the scheduled times of a late vehicle: those of the walks follow it, they would only repeat it
            val schedule = leg.realTime && leg.tripId != null
            val start = withSchedule(leg.startTime, leg.scheduledStartTime.takeIf { schedule }, leg.from.tz)
            val end = withSchedule(leg.endTime, leg.scheduledEndTime.takeIf { schedule }, leg.to.tz)
            appendLine("  $start ${leg.from.name} — ${leg.mode}$line$headsign — $end ${leg.to.name}${alertRefs(leg.alerts)}")
        }
    }.trimEnd()

/** [time] in the local time of [tz], followed by the [scheduled] one when it differs: "16:07 (scheduled 16:02)". */
private fun withSchedule(time: String?, scheduled: String?, tz: String?): String {
    val actual = hhmm(time, tz)
    val planned = scheduled?.let { hhmm(it, tz) }
    return if (planned == null || planned == actual) actual else "$actual (scheduled $planned)"
}

/**
 * Line of a stop of a trip: its arrival and departure when the vehicle waits there ("16:01 → 16:07"), each with its
 * scheduled time when it differs ([realTime] leg).
 */
internal fun PlaceDto.tripStopLine(realTime: Boolean): String {
    val arr = arrival?.let { withSchedule(it, scheduledArrival.takeIf { realTime }, tz) }
    val dep = departure?.let { withSchedule(it, scheduledDeparture.takeIf { realTime }, tz) }
    val times = if (arr == null || dep == null || arr == dep) dep ?: arr ?: "--:--" else "$arr → $dep"
    val status = if (cancelled == true) " CANCELLED" else ""
    return "  - $times $name${track?.let { " (track $it)" } ?: ""}$status"
}

/**
 * Families of the lines of a station, each probed with its next stop times (MOTIS has no list of the lines of a stop): the
 * long-distance trains, the other trains, metros, trams, buses.
 */
private val STATION_FAMILIES: List<List<Mode>> =
    listOf(
        listOf(Mode.HIGHSPEED_RAIL, Mode.LONG_DISTANCE, Mode.NIGHT_RAIL),
        listOf(Mode.REGIONAL_FAST_RAIL, Mode.REGIONAL_RAIL, Mode.SUBURBAN),
        listOf(Mode.SUBWAY, Mode.METRO),
        listOf(Mode.TRAM),
        listOf(Mode.BUS, Mode.COACH),
    )

/** Stop times probed per family: enough to find the lines of a big station, without the next stops of the trips. */
private const val STATION_PROBE: Int = 40

/** Pages of MOTIS read to find the stop times asked of the requested lines, or through the requested station. */
private const val LINE_PAGES: Int = 4

/**
 * Pages read while none is found for a tab of the view, whose lines and modes are those of the station: its trains of the
 * morning come after a night of RER ("no departure" would be wrong).
 */
private const val TAB_PAGES: Int = 12

/** Destinations and lines listed when none matches the request (see [DeparturesResult.unmatched]). */
private const val UNMATCHED_NAMES: Int = 15

/** Departures (or arrivals) asked by the arguments of the departures tool. */
private class DeparturesRequest(private val gateway: MotisGateway, private val args: Args) {
    private val language: List<String>? = args.stringList("language")
    private val arriveBy: Boolean = args.boolean("arriveBy") ?: false
    private val n: Int = args.int("count") ?: MotisGateway.DEFAULT_STOP_TIMES
    private val modes: List<Mode>? = args.modes("modes")
    private val station: Boolean = args.boolean("station") ?: false
    private val lines: Set<String>? = args.stringList("lines")?.toSet()
    private val via: String? = args.string("via")?.takeIf { it.isNotBlank() }
    private val names: LocalizedNames? = LocalizedNames.of(language)
    private val pageCursor: String? = args.string("pageCursor")
    private val earlier: Boolean = pageCursor?.let(StopTimesCursor::isEarlier) == true

    suspend fun departures(): DeparturesResult {
        val stopId = args.string("stopId")
        val stop =
            // only the id of a stop given by id is known (its time zone is asked to MOTIS if needed)
            stopId?.let { ResolvedPlace(it, it, 0.0, 0.0, isStop = true) }
                ?: resolveStop()
                ?: throw MotisToolException("Invalid argument: 'stopId' or 'stop' is required")
        return try {
            departures(stop)
        } catch (e: UnknownStopException) {
            // unknown stopId given with the stop name: use the name
            val resolved = if (stopId != null) resolveStop() else null
            if (resolved == null || resolved.id == stop.id) throw e
            departures(resolved)
        }
    }

    private suspend fun resolveStop(): ResolvedPlace? =
        args.string("stop")?.let { gateway.resolvePlace(it, "stop", stopArgument = "stopId", stopsOnly = true, language = language) }

    private suspend fun departures(stop: ResolvedPlace): DeparturesResult {
        // a time without offset is in the time zone of the stop
        val time = args.instant("time") { gateway.timeZone(stop) }
        val board = Board(time)
        val result = if (station) board.stationStopTimes(stop.id) else board.stopStopTimes(stop.id)
        // nothing at all, not only for the station or the lines asked: maybe a time without timetables
        if (time != null && pageCursor == null && result.stopTimes.isEmpty() && result.unmatched == null) gateway.checkTimetable(stop.id, time)
        return with(board) { result.withCountry() }
    }

    /** Stop times from [time], null for now. */
    private inner class Board(private val time: Instant?) {
        private suspend fun stopTimes(
            id: String,
            modes: List<Mode>?,
            radius: Long? = null,
            cursor: String? = pageCursor,
            count: Int = n,
            fetchStops: Boolean = true,
        ) = gateway.stopTimes(
            StopTimesQuery(
                stopId = id,
                time = time,
                arriveBy = arriveBy,
                n = count,
                modes = modes,
                pageCursor = cursor,
                language = language,
                radius = radius,
                fetchStops = fetchStops,
            ),
        ).toDto(arriveBy)

        /**
         * All the stops of the station: pages of MOTIS read until n stop times of the requested lines, through the
         * requested station.
         */
        suspend fun stationStopTimes(id: String): DeparturesResult {
            // the lines as named by the station ("14" written for "M14"), else as asked; given with their modes by a tab of
            // the view, as named by the station: without the probes of its lines
            val lines =
                if (modes != null) lines else lines?.let { wanted -> matchingLines(Board(null).currentStationLines(id).map { it.line }, wanted).ifEmpty { wanted } }
            // lines asked without modes (by the model): the pages of their modes only, not filled with buses
            val modes = modes ?: lines?.let { modesOf(id, it) }
            val page = stopTimes(id, modes, STATION_RADIUS).distinctTrains()
            // the whole board of the station (asked by the model): its lines, for the tabs
            val first = if (lines == null && modes == null) page.withStationLines(id) else page
            if (lines == null && via == null) return first
            return first.until({ page, loose -> page.onRequestedLines(lines, loose).throughVia(loose) }, { it.onRequestedLines(lines, loose = true) }) { cursor ->
                stopTimes(id, modes, STATION_RADIUS, cursor)
            }
        }

        /** The stop with the trains around it (see [withNearbyTrains]): pages read until n stop times through the requested station. */
        suspend fun stopStopTimes(id: String): DeparturesResult {
            val first = withNearbyTrains(id)
            if (via == null) return first
            return first.until({ page, loose -> page.throughVia(loose) }) { cursor -> withNearbyTrains(id, cursor, withLines = false) }
        }

        private fun DeparturesResult.onRequestedLines(lines: Set<String>?, loose: Boolean) = lines?.let { onLines(it, loose) } ?: this

        private fun DeparturesResult.throughVia(loose: Boolean) = via?.let { via(it, names, loose) } ?: this

        /**
         * The stop times of this page [kept], followed by the ones of the [next] pages (read from their cursor in the
         * paging direction) until n stop times, [LINE_PAGES] pages at most ([TAB_PAGES] while a tab is empty). When none is
         * kept, those kept by the loose matching of the names (the second argument of [kept]: see [via], [onLines]), else none with the
         * destinations and lines of the pages read, for the user to correct the request ([DeparturesResult.unmatched]).
         */
        private suspend fun DeparturesResult.until(
            kept: (DeparturesResult, Boolean) -> DeparturesResult,
            onLines: (DeparturesResult) -> DeparturesResult = { it },
            next: suspend (cursor: String) -> DeparturesResult,
        ): DeparturesResult {
            val pages = mutableListOf(this)
            var result = kept(this, false)
            // the lines and modes of a tab run here; those asked by the model may not exist
            val maxPages = if (modes != null && lines != null && via == null) TAB_PAGES else LINE_PAGES
            for (i in 1 until maxPages) {
                if (i >= LINE_PAGES && result.stopTimes.isNotEmpty()) break
                val page = pages.last()
                val cursor = (if (earlier) page.previousPageCursor else page.nextPageCursor) ?: break
                if (result.stopTimes.size >= n) break
                pages += next(cursor)
                result = result.followedBy(kept(pages.last(), false), earlier)
            }
            if (result.stopTimes.isNotEmpty()) return result
            val loose = pages.drop(1).fold(kept(pages.first(), true)) { all, page -> all.followedBy(kept(page, true), earlier) }
            if (loose.stopTimes.isNotEmpty()) return loose
            // the destinations of the requested lines, when they run (the place misspelled), else of all
            val all = pages.flatMap { it.stopTimes }
            val ofLines = pages.flatMap { onLines(it).stopTimes }.ifEmpty { all }
            return result.copy(unmatched = unmatched(all, ofLines))
        }

        /**
         * The destinations (origins of arrivals) of [directed] and the lines of [stopTimes], [UNMATCHED_NAMES] of each at
         * most, without the stop itself (the end of a loop).
         */
        private fun DeparturesResult.unmatched(stopTimes: List<StopTimeDto>, directed: List<StopTimeDto>): UnmatchedDto? {
            if (stopTimes.isEmpty()) return null
            val directions = directed.mapNotNull { st -> if (arriveBy) st.stops?.firstOrNull()?.name else st.headsign }
            return UnmatchedDto(
                directions.filter { it.isNotBlank() && it != stop.name }.distinct().take(UNMATCHED_NAMES),
                stopTimes.map { it.lineName() }.filter { it.isNotBlank() }.distinct().take(UNMATCHED_NAMES),
            )
        }

        /**
         * The trains of a station may be at stops of other feeds, e.g. the TGV of the IDFM stop "Gare de Lyon". A stop without
         * stop times may be a copy of a station in another feed, e.g. "Lyon Part Dieu (FR)" of the SNCB: its trains are nearby.
         * A stop of a railway station may have only buses and metros, e.g. the IDFM stop "Gare Montparnasse", its trains at
         * the SNCF stop 100 m away: MOTIS gives it a train mode.
         */
        private suspend fun withNearbyTrains(id: String, cursor: String? = pageCursor, withLines: Boolean = true): DeparturesResult {
            val result = stopTimes(id, modes, cursor = cursor)
            val trainModes = modes?.let { m -> TRAIN_MODES.filter { it in m } } ?: TRAIN_MODES
            if (trainModes.isEmpty() || result.stopTimes.isNotEmpty() && !result.hasTrains()) return result
            val nearby = stopTimes(id, trainModes, STATION_RADIUS, cursor)
            val merged = result.withNearbyTrains(nearby, n, earlier)
            return if (withLines) merged.withStationLines(id) else merged
        }

        /** Lines of the station of a board with trains. */
        private suspend fun DeparturesResult.withStationLines(id: String): DeparturesResult =
            if (!hasTrains()) this else copy(stationLines = stationLines(id).takeIf { it.isNotEmpty() })

        /** The country of the station of a board with trains, which chooses the board of the view. */
        suspend fun DeparturesResult.withCountry(): DeparturesResult =
            if (!hasTrains()) this else copy(stop = stop.copy(country = gateway.country(stop.lat, stop.lon)))

        /** Trains on the board, or at its stop (its next ones may be buses and metros only, as at a big station). */
        private fun DeparturesResult.hasTrains(): Boolean =
            stopTimes.any { it.mode in RAIL_LABELS } || stop.modes.orEmpty().any { it in RAIL_LABELS }

        /**
         * Lines of a railway station, for the tabs of the first page of its board. They are found from the next departures
         * of the probe time: only those of now are cached, a given time may be a quiet period with fewer lines.
         */
        private suspend fun stationLines(id: String): List<StationLineDto> =
            when {
                pageCursor != null -> emptyList()
                time != null -> stationLines(probes(id))
                else -> currentStationLines(id)
            }

        /** Lines of the station now, cached. */
        private suspend fun currentStationLines(id: String): List<StationLineDto> =
            gateway.stationLines.getOrPut(id to language) { stationLines(probes(id)) }

        /**
         * Modes of the [lines] of the station, from its lines now (a line keeps its modes): their families (see
         * [STATION_FAMILIES]), e.g. the high-speed and long-distance trains for "FR" in both. Null when no line is known.
         */
        private suspend fun modesOf(id: String, lines: Set<String>): List<Mode>? {
            val labels = Board(null).currentStationLines(id).filter { it.line in lines }.map { it.mode }.toSet()
            return STATION_FAMILIES.filter { family -> family.any { it.label() in labels } }.flatten().ifEmpty { null }
        }

        private suspend fun probes(id: String): List<DeparturesResult> =
            coroutineScope {
                STATION_FAMILIES
                    .map { family -> async { stopTimes(id, family, STATION_RADIUS, null, STATION_PROBE, fetchStops = false) } }
                    .awaitAll()
            }
    }
}

/** How long the answer waits for the board of the first tab: beyond, the view asks it. */
private val FIRST_TAB_TIMEOUT: Duration = 3.seconds

/** The departures asked by [args], as given to the view: their names in the language asked, their alerts and trains. */
private suspend fun departuresOf(gateway: MotisGateway, args: Args): DeparturesResult =
    DeparturesRequest(gateway, args).departures()
        .let { r -> LocalizedNames.of(args.stringList("language"))?.departures(r) ?: r }
        .withAlerts()
        .withTrains()

/**
 * The board of the tab the view of this [DeparturesResult] opens on, when its station has tabs and [args] ask neither its
 * modes nor its lines: the departures of the result are those of all the tabs, too few of the first one to fill it. Null when
 * it cannot be loaded, or not in [FIRST_TAB_TIMEOUT]: the view asks it then. Null too without a language in [args]: the
 * names would be those of the feeds, whereas the view asks them in its own language, unknown here.
 */
private suspend fun DeparturesResult.firstTab(gateway: MotisGateway, args: Args): TabBoard? {
    if (args.stringList("modes") != null || args.stringList("lines") != null) return null
    if (args.stringList("language") == null) return null
    val tab = StationTabs.first(stationLines.orEmpty()) ?: return null
    val tabArguments =
        buildMap {
            stop.stopId?.let { put("stopId", JsonPrimitive(it)) }
            put("station", JsonPrimitive(true))
            put("modes", JsonArray(tab.modes.map(::JsonPrimitive)))
            tab.lines?.let { lines -> put("lines", JsonArray(lines.map(::JsonPrimitive))) }
        }
    val loadedAt = Clock.System.now()
    val board =
        try {
            withTimeoutOrNull(FIRST_TAB_TIMEOUT) { departuresOf(gateway, args.with(tabArguments)) }
        } catch (_: MotisToolException) {
            null
        }
    return board?.let { TabBoard(tab.modes, tab.lines, loadedAt.toString(), it) }
}

fun Server.addTimetableTools(gateway: MotisGateway, view: AppView) {
    motisTool(
        name = "departures",
        labels = ToolLabels("Next departures", "🚉 Getting the departures…", "🚉 Departures ready"),
        description =
            """
            Use this when the user asks for the next departures or arrivals of a stop or station (timetable, delays,
            tracks). Give the stop name in 'stop', or its 'stopId' when another result gave it. Returns the departures
            with real-time delays, cancellations and tracks when available, shown as a departure board.
            For a railway station, the first answer also lists the lines of the whole station (its stops within 200 m),
            and the board shows its trains, metros and buses in tabs: call it without 'station', 'modes' and 'lines',
            unless the user asks for some modes or lines (e.g. the trains, metro line 14): then give 'station' true and
            those 'modes' or 'lines'. For the trains to (or from, with 'arriveBy') a place, give it in 'via'.
            Not for a journey between two places (plan_journey), nor for the lines and stops around a place on a map
            (explore_area).
            $ALERTS_DESCRIPTION
            """.trimIndent(),
        output = OutputSchema(DeparturesResult.serializer(), viewFields = DEPARTURES_VIEW_FIELDS),
        view = view,
        schema = {
            string("stopId", "Exact stop id, when known (e.g. from a previous result): used rather than 'stop'.")
            // required, though 'stopId' alone is still accepted: with a constrained decoding of the tool calls, a small
            // model can no longer leave the stop out
            string("stop", "Stop name, resolved by geocoding (with stopId: its name, used if the id is unknown).", required = true)
            string("time", "Start date-time, ISO-8601: with offset, or in the local time of the stop. Default: now.")
            boolean("arriveBy", "true: arrivals instead of departures.")
            integer("count", "Number of departures (default 20).", minimum = 1, maximum = 100)
            stringArray("modes", "Only these transit modes, when the user asks for them.", TRANSIT_MODES)
            boolean("station", "true: departures of all the stops of the station (within 200 m), not only of this stop.")
            stringArray("lines", "Only these lines of the station (names listed in the station lines, else as written: '14' for 'M14'), with 'station' true.")
            string("via", "Only the trips stopping at this station after the stop (before it with arriveBy): its name, e.g. a city or a stop of a departure.")
            string("pageCursor", "Cursor returned by a previous call, to get the next or previous page.")
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val result = departuresOf(gateway, args).let { it.copy(firstTab = it.firstTab(gateway, args)) }
        ToolOutput.of(
            result.summary(args.string("via")?.takeIf { it.isNotBlank() }),
            DeparturesResult.serializer(),
            result,
            viewFields = DEPARTURES_VIEW_FIELDS,
        )
    }

    motisTool(
        name = "trip_details",
        labels = ToolLabels("Trip stops", "🚆 Getting the trip…", "🚆 Trip ready"),
        description =
            """
            Use this when the user asks for all the stops and times of a train, bus or other vehicle of a departures or
            plan_journey result (e.g. "where does this train stop?"). 'tripId' comes from those results. A train known by
            its number only (e.g. "the train 8414"): give 'train' and a station where it stops in 'stop' instead; the
            train closest in time to 'time' (default now) is given, with the other trains of this number there, if any.
            $ALERTS_DESCRIPTION
            """.trimIndent(),
        output = OutputSchema(TripResult.serializer()),
        view = view,
        schema = {
            string("tripId", "Trip id, from departures or plan_journey. Else 'train' and 'stop'.")
            string("train", "Number of a train (e.g. 8414), or mission code of a RER or Transilien train (e.g. JUJU), with 'stop', when its tripId is not known.")
            string("stop", "With 'train': name of a station where the train stops, e.g. Bordeaux Saint-Jean.")
            string("stopId", "With 'train': id of the station, instead of 'stop'.")
            string("time", "With 'train': the train closest to this time at the stop (ISO-8601, local time of the stop without offset). Default: now.")
            string(
                "realTimeTripId",
                "The realTimeTripId of the departure, if it has one: the same train in another data source, which gives its real time.",
            )
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val language = args.stringList("language")
        val found = if (args.string("tripId") == null) findTrain(gateway, args, language) else null
        val tripId = found?.stopTime?.tripId ?: args.requireString("tripId")
        val realTimeTripId = (found?.stopTime?.realTimeTripId ?: args.string("realTimeTripId"))?.takeIf { it != tripId }
        val merged =
            coroutineScope {
                // the twin is only for its real time: the trip is shown without it if it fails (e.g. a trip of yesterday)
                val twin =
                    realTimeTripId?.let { id ->
                        async {
                            try {
                                gateway.trip(id, language).toDto()
                            } catch (_: MotisToolException) {
                                null
                            }
                        }
                    }
                val own = gateway.trip(tripId, language).toDto()
                twin?.await()?.let { own.withRealTimeOf(it) } ?: own
            }
        val itinerary = merged.withStops()
        val trip =
            TripResult(
                tripId = tripId,
                itinerary = itinerary,
                otherTrains = found?.others?.takeIf { it.isNotEmpty() },
                atStop = found?.let { itinerary.stopAt(it.stopTime.scheduledTime ?: it.stopTime.time) },
                realTimeTripId = found?.let { realTimeTripId },
            )
        val result = (LocalizedNames.of(language)?.trip(trip) ?: trip).withAlerts().withTrains()
        val tripItinerary = result.itinerary
        val summary =
            buildString {
                appendLine(tripItinerary.describe())
                tripItinerary.legs.filter { it.tripId != null }.forEach { leg ->
                    val stops = listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to
                    stops.forEach { s -> appendLine(s.tripStopLine(leg.realTime)) }
                }
                appendAlerts(result.alerts)
                result.otherTrains?.let { others ->
                    val tz = tripItinerary.legs.firstOrNull()?.from?.tz
                    appendLine("Other trains of this number at the stop: " + others.joinToString { "${hhmm(it.time, tz)} ${it.line} to ${it.headsign} (${it.agency}, tripId=\"${it.tripId}\")" })
                }
            }.trimEnd()
        ToolOutput.of(summary, TripResult.serializer(), result, ToolOutput.legPolylinesMeta(result.legPolylines()))
    }
}

/** The train of the arguments `train` and `stop` (or `stopId`) of trip_details (see [findTrain]). */
private suspend fun findTrain(gateway: MotisGateway, args: Args, language: List<String>?): FoundTrain {
    val number = args.string("train") ?: throw MotisToolException("Invalid argument: 'tripId', or 'train' and 'stop', is required")
    val stop =
        args.string("stopId")?.let { ResolvedPlace(it, it, 0.0, 0.0, isStop = true) }
            ?: args.string("stop")?.let { gateway.resolvePlace(it, "stop", stopArgument = "stopId", stopsOnly = true, language = language) }
            ?: throw MotisToolException("Invalid argument: 'stop' (a station where the train stops) is required with 'train'")
    // a time without offset is in the time zone of the stop
    val time = args.instant("time") { gateway.timeZone(stop) }
    return findTrain(gateway, number, stop, time, language)
}

/**
 * The index of the stop of this trip at [time] (the scheduled time of the train at the stop where it was asked), among
 * the stops of its legs (see [TripResult.atStop]); null when none.
 */
private fun ItineraryDto.stopAt(time: String?): Int? {
    fun instant(value: String?) = value?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val at = instant(time) ?: return null
    val stops = legs.filter { it.tripId != null }.flatMap { leg -> listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to }
    return stops.indexOfFirst { stop -> listOf(stop.scheduledDeparture, stop.scheduledArrival).any { instant(it) == at } }.takeIf { it >= 0 }
}
