package org.litote.motis.mcp

import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CacheScope
import io.modelcontextprotocol.kotlin.sdk.types.Icon
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.apps.AppViews
import org.litote.motis.mcp.apps.addAppResources
import org.litote.motis.mcp.cities.CityJourneys
import org.litote.motis.mcp.tools.addAreaTools
import org.litote.motis.mcp.tools.addErrorReportTool
import org.litote.motis.mcp.tools.addPlaceTools
import org.litote.motis.mcp.tools.addRentalTools
import org.litote.motis.mcp.tools.addReportTools
import org.litote.motis.mcp.tools.addRoutingTools
import org.litote.motis.mcp.tools.addSourceTools
import org.litote.motis.mcp.tools.addTimetableTools
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * How long the clients of the stateless protocol (2026-07-28) may keep the answer to `server/discover`, the same for
 * everyone: they need not ask it again before each request.
 */
private val DISCOVER_TTL: Duration = 1.hours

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

/** Instructions of the server, listing server_info when [serverInfo]. */
private fun instructions(serverInfo: Boolean): String =
    listOfNotNull(
        "Public transport information worldwide, from the open data of the transport operators (timetables, real time,",
        "shared vehicles), through a MOTIS server: by default Transitous, which aggregates it.",
        "- plan_journey: itineraries between two places by public transport.",
        "- departures: next departures or arrivals of a stop; trip_details: all the stops of one of them.",
        "- explore_area: stops and lines around a place, on a map; route_details: one of these lines.",
        "- reachability: how far one can go by public transport within a given time.",
        "- rentals: shared bikes, scooters and cars available now around a place (real-time stations and vehicles).",
        "- search_places: stops, stations and addresses, by name or near a position.",
        "- data_sources: where the data comes from: feeds, operators and shared mobility providers of a place, licenses.",
        "- server_info: version and capabilities of the server.".takeIf { serverInfo },
        "Give the places as the user said them: the tools search them, the best match is used. Call the tool answering",
        "the question directly (e.g. plan_journey for a journey), without search_places or explore_area first.",
        "Dates are ISO-8601, with offset or in the local time of the place; default is now.",
    ).joinToString("\n")

/** What the server offers, also told by the pages `/v` to their viewer ([org.litote.motis.mcp.render.PageServer]). */
internal val SERVER_CAPABILITIES: ServerCapabilities =
    ServerCapabilities(
        tools = ServerCapabilities.Tools(listChanged = false),
        resources = ServerCapabilities.Resources(listChanged = false, subscribe = false),
    )

/**
 * Creates the MCP server: tools calling MOTIS, and the MCP App view as a `ui://` resource.
 *
 * @param config the MOTIS server ([MotisMcpConfig.baseUrl]), the tiles of the maps and the identity of the instance
 * @param view HTML of the view for the [host] ([org.litote.motis.mcp.apps.AppViews]), loaded once and shared by every
 *   server instance
 * @param stores the stations of the journeys between cities (see [CityJourneys]) and the problems reported, shared by
 *   every server instance (see [ServerStores])
 * @param viewDomain dedicated origin of the views (`_meta.ui.domain`), null: the default of the host
 * @param rediscoverStations tells the journeys between known cities searching their stations again (see [CityJourneys])
 * @param host the assistant of a dedicated endpoint (`/mcp/<host>`), null for the generic one: its users get no
 *   server_info, which describes the server
 */
@OptIn(ExperimentalMcpApi::class)
fun createMotisMcpServer(
    gateway: MotisGateway,
    config: MotisMcpConfig,
    view: AppView,
    stores: ServerStores,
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
                capabilities = SERVER_CAPABILITIES,
                discoverTtlMs = DISCOVER_TTL.inWholeMilliseconds,
                discoverCacheScope = CacheScope.Public,
            ),
        instructions = instructions(serverInfo = host == null),
    ).apply {
        addAppResources(config.tiles, viewDomain, view)
        addPlaceTools(gateway, config.baseUrl, serverInfo = host == null)
        addAreaTools(gateway, view)
        addTimetableTools(gateway, view)
        addRoutingTools(gateway, CityJourneys(gateway, stores.cityStations, rediscover = rediscoverStations), view)
        addRentalTools(gateway, view)
        addSourceTools(gateway, config)
        addReportTools(stores.problemReports, config.baseUrl)
        addErrorReportTool()
    }

/** The MCP server of the endpoint of the request (`/mcp`, `/mcp/<host>`): the view, its origin and the tools of its host. */
fun RoutingContext.createEndpointServer(gateway: MotisGateway, config: MotisMcpConfig, views: AppViews, stores: ServerStores): Server {
    val host = mcpHost()
    return createMotisMcpServer(gateway, config, views[host], stores, viewDomain(config), host = host)
}
