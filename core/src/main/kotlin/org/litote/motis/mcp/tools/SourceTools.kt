package org.litote.motis.mcp.tools

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.litote.motis.client.model.Place
import org.litote.motis.mcp.BoundingBox
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.StopTimesQuery
import org.litote.motis.mcp.dto.DataSourceDto
import org.litote.motis.mcp.dto.DataSourcesResult
import org.litote.motis.mcp.dto.FeedDto
import org.litote.motis.mcp.dto.OperatorDto
import org.litote.motis.mcp.dto.SourceProviderDto

private val logger: KLogger = KotlinLogging.logger {}

/** Feeds whose departures are read for their operators: one call per feed. */
private const val SAMPLED_FEEDS: Int = 6

/** Departures read at the main stop of each sampled feed. */
private const val SAMPLED_DEPARTURES: Int = 30

private const val LISTED_FEEDS: Int = 30

private const val TRANSITOUS_SOURCES: String = "https://transitous.org/sources/"
private const val TRANSPORT_DATA_GOUV: String = "https://transport.data.gouv.fr/"
private const val OSM_COPYRIGHT: String = "https://www.openstreetmap.org/copyright"
private const val ODBL: String = "ODbL"

/**
 * Feed of a MOTIS id: the name of its dataset before the first `_` (`fr-lyon-tcl_302` is in `fr-lyon-tcl`), null when
 * the id has none (MOTIS prefixes the stop and route ids, not the ids of the lines of the map).
 */
internal fun feedOf(id: String?): String? = id?.substringBefore('_', "")?.takeIf { it.isNotEmpty() }

private val LINK: Regex = Regex("""<a\s[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
private val TAG: Regex = Regex("<[^>]+>")

/** Plain text of an HTML attribution, its links as `text (url)`. */
internal fun attributionText(html: String): String =
    html
        .replace(LINK) { "${it.groupValues[2]} (${it.groupValues[1]})" }
        .replace(TAG, "")
        .replace("&copy;", "©")
        .replace("&amp;", "&")
        .replace(Regex("\\s+"), " ")
        .trim()

/** Sources of every answer: the MOTIS server, its geocoding, the real-time additions and the maps of the views. */
private fun globalSources(config: MotisMcpConfig): List<DataSourceDto> =
    buildList {
        if (MotisMcpConfig.isTransitous(config.baseUrl)) {
            add(
                DataSourceDto(
                    name = "Transitous",
                    role =
                        "timetables, real time, journeys and shared mobility: open data of the transport operators " +
                            "(GTFS, GTFS-RT, GBFS feeds) aggregated by Transitous on a MOTIS server",
                    url = TRANSITOUS_SOURCES,
                    license = "license of each feed, listed on $TRANSITOUS_SOURCES",
                ),
            )
        } else {
            add(DataSourceDto(name = "MOTIS server", role = "timetables, real time, journeys and shared mobility", url = config.baseUrl))
        }
        add(DataSourceDto(name = "OpenStreetMap", role = "places and addresses (geocoding of the MOTIS server), street routing", url = OSM_COPYRIGHT, license = ODBL))
        if (config.sncfRealtime) {
            add(
                DataSourceDto(
                    name = "SNCF open data (transport.data.gouv.fr)",
                    role = "real time of the SNCF trains missing in MOTIS, their tracks and their service alerts",
                    url = TRANSPORT_DATA_GOUV,
                    license = ODBL,
                ),
            )
        }
        if (config.trenitaliaRealtime) {
            add(
                DataSourceDto(
                    name = "Trenitalia France open data (transport.data.gouv.fr)",
                    role = "real time of the Trenitalia trains in France missing in MOTIS",
                    url = "${TRANSPORT_DATA_GOUV}datasets/horaires-des-trains-trenitalia-france",
                    license = "etalab-2.0",
                ),
            )
        }
        if (config.renfeRealtime) {
            add(
                DataSourceDto(
                    name = "Renfe Data",
                    role = "real time of the high speed and long distance trains of Renfe missing in MOTIS",
                    url = "https://data.renfe.com/dataset/horarios-viaje-alta-velocidad-larga-media-distancia",
                    license = "CC-BY-4.0",
                ),
            )
        }
        val tiles = config.tiles
        add(DataSourceDto(name = attributionText(if (tiles.vectorUrl != null) tiles.vectorAttribution else tiles.attribution), role = "map background of the views"))
        tiles.railOverlays.forEach { add(DataSourceDto(name = attributionText(it.attribution), role = "railways drawn over the maps")) }
    }

/** Main stop of each feed: the one with the most modes. */
private fun mainStops(stops: List<Place>): Map<String, Place> =
    stops
        .filter { feedOf(it.stopId) != null }
        .groupBy { feedOf(it.stopId)!! }
        .mapValues { (_, feedStops) -> feedStops.maxBy { it.modes?.size ?: 0 } }

private fun feeds(stops: List<Place>): List<FeedDto> =
    stops
        .mapNotNull { stop -> feedOf(stop.stopId)?.let { it to stop } }
        .groupBy({ it.first }, { it.second })
        .map { (feed, feedStops) ->
            FeedDto(feed, feedStops.size, feedStops.flatMap { it.modes.orEmpty() }.distinct().map { it.serialName() })
        }.sortedByDescending { it.stops }

/** Operators of the departures of [stopId], with the feed of their line; none when MOTIS fails. */
private suspend fun operators(gateway: MotisGateway, stopId: String): List<OperatorDto> =
    try {
        gateway
            .stopTimes(StopTimesQuery(stopId = stopId, n = SAMPLED_DEPARTURES, fetchStops = false))
            .body.stopTimes
            .map { OperatorDto(it.agencyName, it.agencyUrl.takeIf(String::isNotBlank), feedOf(it.routeId)) }
    } catch (e: MotisToolException) {
        logger.debug { "No operators at $stopId: ${e.message}" }
        emptyList()
    }

private suspend fun rentalProviders(gateway: MotisGateway, bbox: BoundingBox): List<SourceProviderDto> =
    try {
        if (gateway.health().gbfs != true) {
            emptyList()
        } else {
            gateway
                .rentals(bbox, withStations = false, withVehicles = false)
                .providers
                .map { SourceProviderDto(it.name, it.operator?.takeIf(String::isNotBlank), it.url?.takeIf(String::isNotBlank)) }
                .distinct()
        }
    } catch (e: MotisToolException) {
        logger.debug { "No rental providers: ${e.message}" }
        emptyList()
    }

private suspend fun areaSources(gateway: MotisGateway, area: String, bbox: BoundingBox, sources: List<DataSourceDto>): DataSourcesResult =
    coroutineScope {
        val rentals = async { rentalProviders(gateway, bbox) }
        val stops = gateway.stops(bbox)
        val feeds = feeds(stops)
        val main = mainStops(stops)
        val operators =
            feeds
                .take(SAMPLED_FEEDS)
                .mapNotNull { main[it.id]?.stopId }
                .map { async { operators(gateway, it) } }
                .awaitAll()
                .flatten()
                .distinctBy { it.name.lowercase() to it.feed }
        // the SNCF real time only matters where the SNCF runs trains
        val sncf = feeds.any { "sncf" in it.id } || operators.any { it.name.contains("SNCF", ignoreCase = true) }
        DataSourcesResult(
            area = area,
            sources = sources.filter { sncf || !it.name.startsWith("SNCF") },
            feeds = feeds.take(LISTED_FEEDS),
            operators = operators,
            rentalProviders = rentals.await(),
        )
    }

private fun DataSourcesResult.summary(): String =
    buildString {
        appendLine(if (area == null) "Data sources of the server:" else "Data sources around $area:")
        sources.forEach { appendLine("- ${it.name}: ${it.role}" + (it.url?.let { u -> " ($u)" } ?: "") + (it.license?.let { l -> ", license: $l" } ?: "")) }
        if (area == null) {
            appendLine("Give a place to know the feeds and operators covering it.")
            return@buildString
        }
        if (feeds.isEmpty()) {
            appendLine("No public transport feed covers this area.")
        } else {
            appendLine("Transit feeds (id: stops, modes):")
            feeds.forEach { appendLine("- ${it.id}: ${it.stops} stop(s), ${it.modes.joinToString(",").ifEmpty { "no lines" }}") }
        }
        if (operators.isNotEmpty()) {
            appendLine("Operators (from the departures of the main stop of each feed, not exhaustive):")
            operators.forEach { appendLine("- ${it.name}" + (it.url?.let { u -> " ($u)" } ?: "") + (it.feed?.let { f -> ", feed $f" } ?: "")) }
        }
        if (rentalProviders.isNotEmpty()) {
            appendLine("Shared mobility providers (GBFS):")
            rentalProviders.forEach { appendLine("- ${it.name}" + (it.operator?.let { o -> " by $o" } ?: "") + (it.url?.let { u -> " ($u)" } ?: "")) }
        }
        append("The coverage and the real time depend on what the operators publish as open data.")
    }.trimEnd()

/** Adds data_sources: where the data of the tools comes from, for every host (unlike server_info). */
fun Server.addSourceTools(gateway: MotisGateway, config: MotisMcpConfig) {
    motisTool(
        name = "data_sources",
        labels = ToolLabels("Data sources", "📚 Looking for the data sources…", "📚 Data sources found"),
        description =
            """
            Use this when the user asks where the data comes from: which open data feeds and transport operators cover
            a place, who provides the shared vehicles there, or the licenses and attributions of the data and maps.
            Without a place, lists the sources of the server; with a place, also the feeds, operators and shared
            mobility providers of the area.
            Not for the lines or stops themselves (explore_area).
            """.trimIndent(),
        output = OutputSchema(DataSourcesResult.serializer()),
        schema = { areaArguments() },
    ) { args ->
        val sources = globalSources(config)
        val result =
            if (args.string("place") == null && args.double("minLat") == null) {
                DataSourcesResult(sources = sources)
            } else {
                val (area, bbox) = args.area(gateway)
                areaSources(gateway, area, bbox, sources)
            }
        ToolOutput.of(result.summary(), DataSourcesResult.serializer(), result)
    }
}
