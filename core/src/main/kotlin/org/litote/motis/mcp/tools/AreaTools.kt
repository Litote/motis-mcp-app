package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject
import org.litote.motis.mcp.BoundingBox
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.dto.AreaResult
import org.litote.motis.mcp.dto.LocalizedNames
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.ReachabilityResult
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.routeName
import org.litote.motis.mcp.dto.toAreaResult
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.dto.withTrains
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

private const val DEFAULT_RADIUS_KM: Double = 1.5
private const val MAX_RADIUS_KM: Double = 50.0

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
    val name = (LocalizedNames.of(stringList("language"))?.place(resolved.toDto()) ?: resolved.toDto()).name
    return "$name (${(radius * 10).roundToInt() / 10.0} km)" to BoundingBox.around(resolved.lat, resolved.lon, radius)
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

private fun ResolvedPlace.toDto(): PlaceDto = PlaceDto(name = name, lat = lat, lon = lon, stopId = id.takeIf { isStop }, area = area)

fun Server.addAreaTools(gateway: MotisGateway, view: AppView) {
    motisTool(
        name = "explore_area",
        labels = ToolLabels("Explore an area", "🗺️ Exploring the area…", "🗺️ Area ready"),
        description =
            """
            Use this when the user asks which public transport stops and lines there are around a place, or whether
            public transport data is available somewhere. Shows the stops and lines of the area (a place and a radius,
            or bounds) on a map. Returns the 'routeIdx' of each line, for route_details, and the 'stopId' of each stop,
            for departures.
            Not for a journey (plan_journey) nor for shared bikes, scooters and cars (rentals).
            """.trimIndent(),
        output = OutputSchema(AreaResult.serializer(), AREA_VIEW_FIELDS, AREA_MODEL_FIELDS),
        view = view,
        schema = {
            areaArguments()
            stringArray("modes", "Only the stops and routes of these modes.", TRANSIT_MODES)
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val [title, bbox] = args.area(gateway)
        val zoom = BoundingBox.zoomFor(bbox.radiusKm)
        val language = args.stringList("language")
        // RAIL: the rail network, its metros included
        val modes = args.modes("modes", railIsTrains = false)
        val [stops, routes] = gateway.area(bbox, zoom, modes, language)
        // filtered here as well: the routes of MOTIS have no filter on the modes
        val area = routes.toAreaResult(title, bbox, zoom, stops, modes)
        val result = LocalizedNames.of(language)?.area(area) ?: area
        result.output(result.summary())
    }

    motisTool(
        name = "route_details",
        labels = ToolLabels("Show a line", "🚏 Getting the line…", "🚏 Line ready"),
        description =
            """
            Use this when the user asks about a line found by explore_area: shows it on a map with its path and all its
            stops. 'routeIdx' comes from explore_area.
            """.trimIndent(),
        output = OutputSchema(AreaResult.serializer(), AREA_VIEW_FIELDS, AREA_MODEL_FIELDS),
        view = view,
        schema = {
            integer("routeIdx", "Route index returned by explore_area.", required = true, minimum = 0)
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val routeIdx = args.long("routeIdx") ?: throw MotisToolException("Invalid argument: 'routeIdx' is required")
        val language = args.stringList("language")
        val details = gateway.routeDetails(routeIdx, language)
        val route = details.routes.firstOrNull { it.routeIdx == routeIdx } ?: details.routes.firstOrNull()
        val name = route?.let { r -> "${r.mode.serialName()} ${r.transitRoutes.joinToString(", ") { routeName(it.shortName, it.longName) }}" }
        val line = details.toAreaResult(name ?: "Route $routeIdx")
        val result = LocalizedNames.of(language)?.area(line) ?: line
        result.output("${result.title}: ${result.stops.size} stop(s): ${result.stops.joinToString(" → ") { it.name }}")
    }

    motisTool(
        name = "reachability",
        labels = ToolLabels("Reachable area", "⏱️ Computing the reachable area…", "⏱️ Reachable area ready"),
        description =
            """
            Use this when the user asks how far they can go by public transport within a given time (e.g. "where can I
            go in 30 minutes from here?"), or, with arriveBy, from where a place can be reached within that time.
            Returns the reachable stops with their travel time, shown on a map colored by travel time.
            Not for a journey to a given destination (plan_journey).
            """.trimIndent(),
        output = OutputSchema(ReachabilityResult.serializer(), REACHABILITY_VIEW_FIELDS),
        view = view,
        schema = {
            string("place", "Origin: place name, stop name, stop id or 'lat,lon'.", required = true)
            integer("maxTravelTimeMinutes", "Maximum travel time in minutes (default 30).", minimum = 1, maximum = 240)
            string("time", "Departure (or arrival) date-time, ISO-8601: with offset, or in the local time of the place. Default: now.")
            boolean("arriveBy", "true: places from which 'place' can be reached.")
            integer("maxTransfers", "Maximum number of transfers.", minimum = 0, maximum = 10)
            stringArray("modes", "Allowed transit modes (default: all).", TRANSIT_MODES)
            // MOTIS one-to-all has no language: only the names of the cities are translated in the reachable stops
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val language = args.stringList("language")
        val origin = gateway.resolvePlace(args.requireString("place"), "place", language = language)
        val maxTravelTime = args.int("maxTravelTimeMinutes") ?: 30
        val time = args.instant("time") { gateway.timeZone(origin) }
        val reachable =
            gateway.oneToAll(
                one = origin.id,
                maxTravelTimeMinutes = maxTravelTime,
                time = time,
                arriveBy = args.boolean("arriveBy") ?: false,
                maxTransfers = args.int("maxTransfers"),
                transitModes = args.modes("modes"),
            )
        // only the stops within a walk (no ride): no vehicle at this time, or a time without timetables
        if (time != null && reachable.all.orEmpty().none { (it.k ?: 0) > 0 }) gateway.checkTimetable(origin.id, time)
        val reached = reachable.toDto(origin.toDto(), maxTravelTime)
        val result = LocalizedNames.of(language)?.reachability(reached) ?: reached
        val from = (LocalizedNames.of(language)?.place(origin.toDto()) ?: origin.toDto()).name
        val summary =
            buildString {
                appendLine("${result.totalPlaces} stop(s) reachable from $from within $maxTravelTime min.")
                result.places.groupBy { ((it.durationMinutes ?: 0) / 10) * 10 }.toSortedMap().forEach { (bucket, places) ->
                    appendLine("- $bucket–${bucket + 9} min: ${places.size} stop(s), e.g. ${places.map { it.name }.distinct().take(5).joinToString(", ")}")
                }
            }.trimEnd()
        // the stops reached, with their coordinates, are for the map: the summary tells them to the model
        ToolOutput.of(summary, ReachabilityResult.serializer(), result, viewFields = REACHABILITY_VIEW_FIELDS)
    }
}

/** The stops reached, with their coordinates, are for the map: the summary tells them to the model. */
private val REACHABILITY_VIEW_FIELDS: Set<String> = setOf("places")

/** The shapes of the routes and the coordinates of the stops of an area are for the map only. */
private val AREA_VIEW_FIELDS: Set<String> = setOf("polylines", "stops")

/** The model keeps the names, ids and modes of the stops of an area (stopId for departures): see [output]. */
private val AREA_MODEL_FIELDS: Map<String, JsonObject> =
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
        withTrains(),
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
