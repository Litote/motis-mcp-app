package org.litote.motis.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Icon
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import org.litote.motis.mcp.apps.UiView
import org.litote.motis.mcp.apps.addAppResources
import org.litote.motis.mcp.cities.CityJourneys
import org.litote.motis.mcp.cities.CityStationsStore
import org.litote.motis.mcp.tools.ToolNames
import org.litote.motis.mcp.tools.addAreaTools
import org.litote.motis.mcp.tools.addPlaceTools
import org.litote.motis.mcp.tools.addRentalTools
import org.litote.motis.mcp.tools.addRoutingTools
import org.litote.motis.mcp.tools.addSourceTools
import org.litote.motis.mcp.tools.addTimetableTools
import java.util.Base64

/** Logo of the app (copied from web/public), inline as data: URIs: shown by self-hosted instances too, stdio included. */
internal val ICONS: List<Icon> =
    listOfNotNull(
        logoIcon("logo.svg", "image/svg+xml", "any"),
        logoIcon("logo-128.png", "image/png", "128x128"),
    )

private fun logoIcon(file: String, mimeType: String, size: String): Icon? =
    Icon::class.java.getResourceAsStream("/logo/$file")?.use { it.readBytes() }?.let { bytes ->
        Icon(
            src = "data:$mimeType;base64,${Base64.getEncoder().encodeToString(bytes)}",
            mimeType = mimeType,
            sizes = listOf(size),
        )
    }

/** Instructions of the server, listing get_server_info when [serverInfo], naming the tools by their [names]. */
private fun instructions(serverInfo: Boolean, names: ToolNames): String =
    listOfNotNull(
        "Public transport information worldwide, from the open data of the transport operators (timetables, real time,",
        "shared vehicles), through a MOTIS server: by default Transitous, which aggregates it.",
        "- plan_journey: itineraries between two places by public transport.",
        "- get_departures: next departures or arrivals of a stop; get_trip: all the stops of one of them.",
        "- explore_area: stops and lines around a place, on a map; get_route: one line, by its name or from explore_area.",
        "- get_reachable_area: how far one can go by public transport within a given time.",
        "- find_rentals: shared bikes, scooters and cars available now around a place (real-time stations and vehicles).",
        "- search_places: stops, stations and addresses, by name or near a position.",
        "- list_data_sources: where the data comes from: feeds, operators and shared mobility providers of a place, licenses.",
        "- get_server_info: version and capabilities of the server.".takeIf { serverInfo },
        "Give the places as the user said them: the tools search them, the best match is used. Call the tool answering",
        "the question directly (e.g. plan_journey for a journey), without search_places or explore_area first.",
        "Dates are ISO-8601, with offset or in the local time of the place; default is now.",
    ).joinToString("\n").let(names::text)

/**
 * Creates the MCP server: tools calling MOTIS, and the MCP App views as `ui://` resources.
 *
 * @param config the MOTIS server ([MotisMcpConfig.baseUrl]), the tiles of the maps and the identity of the instance
 * @param views HTML of the views ([org.litote.motis.mcp.apps.loadViews]), loaded once and shared by every server instance
 * @param cityStations stations of the journeys between cities, shared by every server instance (see [CityJourneys])
 * @param viewDomain dedicated origin of the views (`_meta.ui.domain`), null: the default of the host
 * @param rediscoverStations tells the journeys between known cities searching their stations again (see [CityJourneys])
 * @param host the assistant of a dedicated endpoint (`/mcp/<host>`), null for the generic one: its users get no
 *   get_server_info, which describes the server, and the first names of the tools, which its connector knows ([ToolNames])
 */
fun createMotisMcpServer(
    gateway: MotisGateway,
    config: MotisMcpConfig,
    views: Map<UiView, String>,
    cityStations: CityStationsStore,
    viewDomain: String? = null,
    rediscoverStations: () -> Boolean = CityJourneys.ONE_IN_100,
    host: McpHost? = null,
): Server =
    Server(
        serverInfo =
            Implementation(
                name = APP_NAME,
                version = APP_VERSION,
                title = config.identity.title,
                websiteUrl = config.identity.websiteUrl,
                icons = ICONS,
            ),
        options =
            ServerOptions(
                capabilities =
                    ServerCapabilities(
                        tools = ServerCapabilities.Tools(listChanged = false),
                        resources = ServerCapabilities.Resources(listChanged = false, subscribe = false),
                    ),
            ),
        instructions = instructions(serverInfo = host == null, names = ToolNames.of(host)),
    ).apply {
        val names = ToolNames.of(host)
        addAppResources(config.tiles, viewDomain) { names.view(views.getValue(it)) }
        addPlaceTools(gateway, config.baseUrl, serverInfo = host == null, names = names)
        addAreaTools(gateway, names)
        addTimetableTools(gateway, names)
        addRoutingTools(gateway, CityJourneys(gateway, cityStations, rediscover = rediscoverStations), names)
        addRentalTools(gateway, names)
        addSourceTools(gateway, config, names)
    }
