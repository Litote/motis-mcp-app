package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import org.litote.motis.mcp.BoundingBox
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.apps.UiView
import org.litote.motis.mcp.dto.AreaResult
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.ReachabilityResult
import org.litote.motis.mcp.dto.RouteDto
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.lines
import org.litote.motis.mcp.dto.routeName
import org.litote.motis.mcp.dto.toAreaResult
import org.litote.motis.mcp.dto.toDto
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

private const val DEFAULT_RADIUS_KM = 1.5
private const val MAX_RADIUS_KM = 50.0

/** Area given either by a place and a radius, or by explicit bounds. */
internal suspend fun Args.area(gateway: MotisGateway): Pair<String, BoundingBox> {
    val minLat = double("minLat")
    val minLon = double("minLon")
    val maxLat = double("maxLat")
    val maxLon = double("maxLon")
    if (minLat != null && minLon != null && maxLat != null && maxLon != null) {
        if (minLat >= maxLat || minLon >= maxLon) throw MotisToolException("Invalid argument: min must be south-west of max")
        return "(${latLon(minLat, minLon)})–(${latLon(maxLat, maxLon)})" to BoundingBox(minLat, minLon, maxLat, maxLon)
    }
    val place = string("place") ?: throw MotisToolException("Invalid argument: 'place' or the four bounds are required")
    val radius = (double("radiusKm") ?: DEFAULT_RADIUS_KM).coerceIn(0.1, MAX_RADIUS_KM)
    val resolved = gateway.resolvePlace(place, "place", language = stringList("language"))
    return "${resolved.name} (${(radius * 10).roundToInt() / 10.0} km)" to BoundingBox.around(resolved.lat, resolved.lon, radius)
}

internal fun SchemaBuilder.areaArguments() {
    string("place", "Center of the area: place name, stop name or 'lat,lon'.")
    number("radiusKm", "Radius around 'place' in km (default $DEFAULT_RADIUS_KM, max $MAX_RADIUS_KM).")
    number("minLat", "South bound (instead of place/radiusKm).")
    number("minLon", "West bound (instead of place/radiusKm).")
    number("maxLat", "North bound (instead of place/radiusKm).")
    number("maxLon", "East bound (instead of place/radiusKm).")
}

private fun AreaResult.summary(): String =
    buildString {
        appendLine("$title: $totalStops stop(s), $totalRoutes route(s)${if (zoomFiltered) " (minor routes hidden at this zoom level: reduce the radius)" else ""}.")
        if (routes.isNotEmpty()) {
            appendLine("Routes (routeIdx: mode names):")
            // no stop count: MOTIS counts the stops of a whole run, a loop run 8 times in a row by one trip has 627 of its 80 stops
            routes.take(40).forEach { appendLine("- ${it.routeIdx}: ${it.mode} ${it.names.joinToString(", ")}") }
            if (routes.size > 40) appendLine("- … ${routes.size - 40} more")
        }
        if (stops.isNotEmpty()) {
            appendLine("Main stops (stopId):")
            stops.take(20).forEach { appendLine("- ${it.name} (\"${it.stopId}\")${it.modes?.let { m -> " ${m.joinToString(",")}" } ?: ""}") }
        }
    }.trimEnd()

/** Radius around the place of a line searched by its name: a line serving a city passes within a few km of its center. */
private const val LINE_RADIUS_KM = 5.0

/**
 * The routeIdx of the line named `line` serving `place`: among the lines around the place, of the `modes` when given,
 * the one matching `line` ([matchLine]). Fails with the names of the lines around when none matches.
 */
private suspend fun findLine(gateway: MotisGateway, args: Args): Long {
    val line = args.string("line") ?: throw MotisToolException("Invalid argument: 'line' and 'place', or 'routeIdx', are required")
    val place = args.string("place") ?: throw MotisToolException("Invalid argument: 'place' is required with 'line'")
    val resolved = gateway.resolvePlace(place, "place", language = args.stringList("language"))
    val bbox = BoundingBox.around(resolved.lat, resolved.lon, LINE_RADIUS_KM)
    val lines = gateway.routes(bbox, BoundingBox.zoomFor(LINE_RADIUS_KM), args.stringList("language")).lines(args.modes("modes"))
    return matchLine(line, lines)?.routeIdx
        ?: throw MotisToolException(
            "No line \"$line\" around ${resolved.name}" +
                (if (lines.isEmpty()) "." else ": the lines there are ${lines.take(40).joinToString { "${it.mode} ${it.names.joinToString("/")}" }}.") +
                " Give another place the line serves, or use explore_area.",
        )
}

/**
 * The line named [name], case and spaces ignored: the one with this name, else with the last word of [name] as name
 * (e.g. "RER B" for the line "B", "tram T1"). Not a line whose name contains [name]: "42" is not the S42.
 */
internal fun matchLine(name: String, lines: List<RouteDto>): RouteDto? {
    fun String.key() = lowercase().filterNot(Char::isWhitespace)
    val key = name.key()
    val lastWord = name.trim().substringAfterLast(' ').key()
    return lines.firstOrNull { r -> r.names.any { it.key() == key } }
        ?: lines.firstOrNull { r -> r.names.any { it.key() == lastWord } }
}

private fun ResolvedPlace.toDto(): PlaceDto = PlaceDto(name = name, lat = lat, lon = lon, stopId = id.takeIf { isStop }, area = area)

fun Server.addAreaTools(gateway: MotisGateway, names: ToolNames = ToolNames.CURRENT) {
    motisTool(
        name = "explore_area",
        names = names,
        labels = ToolLabels("Explore an area", "🗺️ Exploring the area…", "🗺️ Area ready"),
        description =
            """
            Use this when the user asks which public transport stops and lines there are around a place, or whether
            public transport data is available somewhere. Shows the stops and lines of the area (a place and a radius,
            or bounds) on a map. Returns the 'routeIdx' of each line, for get_route, and the 'stopId' of each stop,
            for get_departures.
            Not for finding one place or stop by its name (search_places), a journey (plan_journey) nor for shared
            bikes, scooters and cars (find_rentals).
            """.trimIndent(),
        output = OutputSchema(AreaResult.serializer(), AREA_VIEW_FIELDS, AREA_MODEL_FIELDS),
        view = UiView.EXPLORER,
        schema = {
            areaArguments()
            stringArray("modes", "Only the stops and routes of these modes.", TRANSIT_MODES)
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val (title, bbox) = args.area(gateway)
        val zoom = BoundingBox.zoomFor(bbox.radiusKm)
        val language = args.stringList("language")
        val modes = args.modes("modes")
        val (stops, routes) = gateway.area(bbox, zoom, modes, language)
        // filtered here as well: MOTIS (Transitous) ignores the modes of the stops, and the routes have none
        val result = routes.toAreaResult(title, bbox, zoom, stops, modes)
        result.output(result.summary())
    }

    motisTool(
        name = "get_route",
        names = names,
        labels = ToolLabels("Show a line", "🚏 Getting the line…", "🚏 Line ready"),
        description =
            """
            Use this when the user asks about one public transport line (e.g. "show the metro line 14 in Paris", "where
            does the bus 42 of Lyon go?"): shows it on a map with its path and all its stops. Give its name in 'line'
            and a place it serves in 'place' (a city, stop or address), or its 'routeIdx' from explore_area.
            Not for the stops and times of one vehicle (get_trip), nor for the next departures of a line at a stop
            (get_departures).
            """.trimIndent(),
        output = OutputSchema(AreaResult.serializer(), AREA_VIEW_FIELDS, AREA_MODEL_FIELDS),
        view = UiView.EXPLORER,
        schema = {
            string("line", "Name of the line, as written on the vehicles (e.g. '14', 'RER B', 'T2'), with 'place'.")
            string("place", "A place the line serves, with 'line': city, stop name, address or 'lat,lon'.")
            stringArray("modes", "Mode of the line, with 'line', when its name is shared (e.g. bus 1 and tram 1).", TRANSIT_MODES)
            integer("routeIdx", "Route index returned by explore_area (instead of 'line' and 'place').", minimum = 0)
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val routeIdx = args.long("routeIdx") ?: findLine(gateway, args)
        val details = gateway.routeDetails(routeIdx, args.stringList("language"))
        val route = details.routes.firstOrNull { it.routeIdx == routeIdx } ?: details.routes.firstOrNull()
        val name = route?.let { r -> "${r.mode.serialName()} ${r.transitRoutes.joinToString(", ") { routeName(it.shortName, it.longName) }}" }
        val result = details.toAreaResult(name ?: "Route $routeIdx")
        result.output("${result.title}: ${result.stops.size} stop(s): ${result.stops.joinToString(" → ") { it.name }}")
    }

    motisTool(
        name = "get_reachable_area",
        names = names,
        labels = ToolLabels("Reachable area", "⏱️ Computing the reachable area…", "⏱️ Reachable area ready"),
        description =
            """
            Use this when the user asks how far they can go by public transport within a given time (e.g. "where can I
            go in 30 minutes from here?"), or, with arriveBy, from where a place can be reached within that time.
            Returns the reachable stops with their travel time, shown on a map colored by travel time.
            Not for a journey to a given destination (plan_journey).
            """.trimIndent(),
        output = OutputSchema(ReachabilityResult.serializer(), REACHABILITY_VIEW_FIELDS),
        view = UiView.EXPLORER,
        schema = {
            string("place", "Origin: place name, stop name, stop id or 'lat,lon'.", required = true)
            integer("maxTravelTimeMinutes", "Maximum travel time in minutes (default 30).", minimum = 1, maximum = 240)
            string("time", "Departure (or arrival) date-time, ISO-8601: with offset, or in the local time of the place. Default: now.")
            boolean("arriveBy", "true: places from which 'place' can be reached.")
            integer("maxTransfers", "Maximum number of transfers.", minimum = 0, maximum = 10)
            stringArray("modes", "Allowed transit modes (default: all).", TRANSIT_MODES)
            // MOTIS one-to-all has no language: the reachable stops keep the names of the timetable
            string("language", "Preferred language of the origin name, as ISO 639-1 code (e.g. fr, de).")
        },
    ) { args ->
        val origin = gateway.resolvePlace(args.requireString("place"), "place", language = args.stringList("language"))
        val maxTravelTime = args.int("maxTravelTimeMinutes") ?: 30
        val reachable =
            gateway.oneToAll(
                one = origin.id,
                maxTravelTimeMinutes = maxTravelTime,
                time = args.instant("time") { gateway.timeZone(origin) },
                arriveBy = args.boolean("arriveBy") ?: false,
                maxTransfers = args.int("maxTransfers"),
                transitModes = args.modes("modes"),
            )
        val result = reachable.toDto(origin.toDto(), maxTravelTime)
        val summary =
            buildString {
                appendLine("${result.totalPlaces} stop(s) reachable from ${origin.name} within $maxTravelTime min.")
                result.places.groupBy { ((it.durationMinutes ?: 0) / 10) * 10 }.toSortedMap().forEach { (bucket, places) ->
                    appendLine("- $bucket–${bucket + 9} min: ${places.size} stop(s), e.g. ${places.map { it.name }.distinct().take(5).joinToString(", ")}")
                }
            }.trimEnd()
        // the stops reached, with their coordinates, are for the map: the summary tells them to the model
        ToolOutput.of(summary, ReachabilityResult.serializer(), result, viewFields = REACHABILITY_VIEW_FIELDS)
    }
}

/** The stops reached, with their coordinates, are for the map: the summary tells them to the model. */
private val REACHABILITY_VIEW_FIELDS = setOf("places")

/** The shapes of the routes and the coordinates of the stops of an area are for the map only. */
private val AREA_VIEW_FIELDS = setOf("polylines", "stops")

/** The model keeps the names, ids and modes of the stops of an area (stopId for departures): see [output]. */
private val AREA_MODEL_FIELDS =
    mapOf(
        "stops" to
            buildJsonObject {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("name") { put("type", "string") }
                        putJsonObject("stopId") { put("type", "string") }
                        putJsonObject("modes") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                        }
                    }
                    putJsonArray("required") { add("name") }
                }
            },
    )

/**
 * Output of an area: the shapes of the routes and the coordinates of the stops are for the map only; the model keeps
 * the names, ids and modes of the stops (stopId for departures).
 */
private fun AreaResult.output(text: String): ToolOutput =
    ToolOutput.of(
        text,
        AreaResult.serializer(),
        this,
        viewFields = AREA_VIEW_FIELDS,
        modelFields =
            mapOf(
                "stops" to
                    buildJsonArray {
                        stops.forEach { stop ->
                            addJsonObject {
                                put("name", stop.name)
                                stop.stopId?.let { put("stopId", it) }
                                stop.modes?.let { modes -> putJsonArray("modes") { modes.forEach { add(it) } } }
                            }
                        }
                    },
            ),
    )
