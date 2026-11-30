package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import org.litote.motis.client.model.LocationType
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.dto.LocalizedNames
import org.litote.motis.mcp.dto.Coordinates
import org.litote.motis.mcp.dto.PlaceMatchDto
import org.litote.motis.mcp.dto.SearchResult
import org.litote.motis.mcp.dto.ServerInfoResult
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.toDto

private val LOCATION_TYPES = listOf("STOP", "ADDRESS", "PLACE")

internal const val LANGUAGE_DESCRIPTION =
    "Preferred language of the names, as ISO 639-1 code (e.g. fr, de). The names of the stations are translated in fr, es, en, nl, de and it (\"Gérone\" for Girona in fr)."

/** Line of a place found by search_places, with what to give to the other tools. */
private fun PlaceMatchDto.summaryLine(): String {
    // ids quoted: some end with ":" (e.g. SNCF stops), taken for punctuation and dropped by the models when not quoted;
    // only the stop ids are known by the other tools (MOTIS has no lookup of the geocoder ids, e.g. node/123)
    val use = if (type == "STOP") "id=\"$id\" (${latLon(lat, lon)})" else "use \"${latLon(lat, lon)}\""
    val lines =
        when {
            modes != null -> " modes=${modes.joinToString(",")}"
            type == "STOP" -> " no lines"
            else -> ""
        }
    return "- $name [$type] $use" + (area?.let { " — $it" } ?: "") + lines
}

/** Adds search_places, and get_server_info when [serverInfo] (not for the users of an assistant: it describes the server). */
fun Server.addPlaceTools(gateway: MotisGateway, baseUrl: String, serverInfo: Boolean = true, names: ToolNames = ToolNames.CURRENT) {
    motisTool(
        name = "search_places",
        names = names,
        labels = ToolLabels("Search places", "🔎 Searching places…", "🔎 Places found"),
        description =
            """
            Use this when the user asks for stops, stations, addresses or places themselves (e.g. "which stations are
            there in Lyon?", "what is near me?"). Searches them by name, or lists what is near a 'lat,lon'. Returns the
            id of each stop and the 'lat,lon' of the other places, which the other tools accept.
            Not needed before planning a journey or showing departures: those tools take the place names directly.
            Not for the stops and lines of an area shown on a map (explore_area).
            """.trimIndent(),
        output = OutputSchema(SearchResult.serializer()),
        schema = {
            string("text", "Name to search (e.g. 'Lyon Part-Dieu'), or 'lat,lon' for reverse geocoding.", required = true)
            stringArray("types", "Restricts the result types.", LOCATION_TYPES)
            string("near", "'lat,lon' to favor results near this position.")
            integer("limit", "Maximum number of results (default 10).", minimum = 1, maximum = 50)
            string("language", LANGUAGE_DESCRIPTION)
        },
    ) { args ->
        val text = args.requireString("text")
        val limit = args.int("limit") ?: 10
        val coordinates = MotisGateway.parseCoordinates(text)
        val matches =
            if (coordinates != null) {
                gateway.reverseGeocode(coordinates.first, coordinates.second, limit)
            } else {
                gateway.geocode(
                    text = text,
                    types =
                        args.stringList("types")?.mapNotNull { type ->
                            LocationType.entries.firstOrNull { it.name.equals(type, ignoreCase = true) && it.name in LOCATION_TYPES }
                        },
                    near = args.string("near"),
                    numResults = limit,
                    language = args.stringList("language"),
                )
            }
                // a stop without lines (e.g. a copy of a station in another feed) has no departures: after the others
                .sortedBy { it.type == LocationType.STOP && it.modes.isNullOrEmpty() }
                .take(limit)
        val search = SearchResult(query = text, matches = matches.map { it.toDto() })
        val result = LocalizedNames.of(args.stringList("language"))?.search(search) ?: search
        val summary =
            if (result.matches.isEmpty()) {
                "No place found for \"$text\"."
            } else {
                result.matches.joinToString("\n", "${result.matches.size} result(s) for \"$text\":\n") { it.summaryLine() }
            }
        ToolOutput.of(summary, SearchResult.serializer(), result)
    }

    if (!serverInfo) return
    motisTool(
        name = "get_server_info",
        names = names,
        labels = ToolLabels("Server information", "ℹ️ Reading the server information…", "ℹ️ Server information ready"),
        description =
            """
            Use this only when the user asks about the server itself: its version, whether real-time data and shared
            vehicles are available, its limits and default map position. Not needed before the other tools.
            Not for where the data comes from, its feeds, operators and licenses (list_data_sources).
            """.trimIndent(),
        output = OutputSchema(ServerInfoResult.serializer()),
    ) {
        val health = gateway.health()
        val initial = gateway.initial()
        val config = initial.serverConfig
        val result =
            ServerInfoResult(
                baseUrl = baseUrl,
                motisVersion = config.motisVersion,
                realTime = health.rt,
                gbfs = health.gbfs,
                hasElevation = config.hasElevation,
                hasStreetRouting = config.hasStreetRouting,
                maxOneToAllTravelTimeMinutes = config.maxOneToAllTravelTimeLimit,
                initialView = Coordinates(initial.lat, initial.lon),
                initialZoom = initial.zoom,
            )
        ToolOutput.of(
            """
            MOTIS ${result.motisVersion} at ${result.baseUrl}
            real-time: ${result.realTime ?: "unknown"}, shared mobility (GBFS): ${result.gbfs ?: "unknown"}
            street routing: ${result.hasStreetRouting}, elevation: ${result.hasElevation}
            max one-to-all travel time: ${result.maxOneToAllTravelTimeMinutes} min
            """.trimIndent(),
            ServerInfoResult.serializer(),
            result,
        )
    }
}
