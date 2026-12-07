package org.litote.motis.mcp

import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.cache.DynamoDbSharedCache
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cache.SharedCache
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.config
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.encodedPath
import org.litote.motis.client.client.ClientConfiguration
import org.litote.motis.client.motisClientConfiguration
import org.litote.motis.mcp.cities.CityJourneys
import org.litote.motis.mcp.cities.CityStationsStore
import org.litote.motis.mcp.cities.DynamoDbCityStationsStore
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import org.litote.motis.mcp.realtime.RealtimeOverlay
import org.litote.motis.mcp.realtime.AlertSource
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.S3FeedStore
import org.litote.motis.mcp.realtime.sncf.SNCF_FEED_BASE_URL
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher
import org.litote.motis.mcp.realtime.sncf.SncfAlerts
import org.litote.motis.mcp.realtime.sncf.SncfRealtimeOverlay
import org.litote.motis.mcp.realtime.s3Client
import org.litote.motis.mcp.reports.LogReportSink
import org.litote.motis.mcp.reports.ProblemReports
import org.litote.motis.mcp.reports.S3ReportSink
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

const val APP_NAME = "motis-mcp-app"
const val APP_URL = "https://github.com/Litote/motis-mcp-app"

/**
 * Name of the instance shown by the MCP clients (`serverInfo`): by default the project, e.g. "Errance" and its website
 * for the instance of errance.litote.org.
 */
data class ServerIdentity(
    val title: String = DEFAULT_TITLE,
    val websiteUrl: String = APP_URL,
) {
    companion object {
        const val DEFAULT_TITLE = "MOTIS explorer"
    }
}

private val logger = KotlinLogging.logger {}

/** OkHttp engine of the clients of MOTIS, with [upstreamLimits]: a request ends within [MOTIS_CALL_TIMEOUT]. */
internal val MOTIS_ENGINE: HttpClientEngineFactory<OkHttpConfig> =
    OkHttp.config { config { upstreamLimits(MOTIS_CALL_TIMEOUT) } }

/** OkHttp engine of the clients of the real-time feeds, with [upstreamLimits]: a request ends within [FEED_CALL_TIMEOUT]. */
internal val FEED_ENGINE: HttpClientEngineFactory<OkHttpConfig> =
    OkHttp.config { config { upstreamLimits(FEED_CALL_TIMEOUT) } }

/**
 * Limits of the calls to a data source:
 * - concurrent requests: [MAX_REQUESTS_PER_HOST] by host (5 by default in OkHttp), enough for the parallel calls of a
 *   few concurrent tool calls (6 stop times of data_sources, 4 journeys between cities and their shapes), the next ones
 *   queued. The limit is that of an [io.ktor.client.HttpClient]: all the MOTIS clients share the one of their
 *   [ClientConfiguration], the feeds of the SNCF that of [MotisMcpConfig.sncfHttpClient]. Its [Dispatcher] is not
 *   shared between them: Ktor shuts it down with its engine;
 * - a whole request (body included) ends within [callTimeout]: a tool error rather than a timeout of the whole call
 *   (60 s on the Lambda).
 */
internal fun OkHttpClient.Builder.upstreamLimits(callTimeout: Duration): OkHttpClient.Builder =
    apply {
        dispatcher(Dispatcher().apply { maxRequestsPerHost = MAX_REQUESTS_PER_HOST })
        callTimeout(callTimeout.toJavaDuration())
    }

/** A request to MOTIS: the slowest ones (reachability of a large area, long journeys) still answered before the Lambda timeout. */
internal val MOTIS_CALL_TIMEOUT = 50.seconds

/** A request of a real-time feed (up to 16 MB): its [org.litote.motis.mcp.realtime.CachedFeed] usually times out first. */
internal val FEED_CALL_TIMEOUT = 25.seconds

internal const val MAX_REQUESTS_PER_HOST = 16

/**
 * Server configuration, read from the environment.
 *
 * Transitous requires a `User-Agent` containing a way of contact: [contact] is mandatory with Transitous, optional with
 * another MOTIS server (the website of the application is sent instead).
 *
 * [viewDomains] are the dedicated origins of the views requested to each host on its endpoint `/mcp/<host>`
 * (`_meta.ui.domain`, e.g. to allowlist at the tile provider): their format depends on the host (see [McpHost]).
 *
 * [allowedHosts] are the host names accepted by the HTTP server in addition to localhost (DNS rebinding protection),
 * null for localhost only.
 *
 * [sncfRealtime] adds the real time of the SNCF to its trains without real time in MOTIS, see [SncfRealtimeOverlay], and
 * the service alerts of the SNCF to its trains, see [SncfAlerts]. Their feeds are downloaded from [sncfFeedBaseUrl], or
 * read from the S3 bucket [sncfFeedsBucket] (in [awsRegion]) where they are refreshed out of the tool calls, see
 * [SncfFeedRefresher]. [s3Endpoint] replaces the endpoint of the region, e.g. a mock of S3.
 *
 * [repairShapes] replaces the detours of the shapes of the transit legs by straight lines between their stops, see
 * [org.litote.motis.mcp.dto.LegGeometry].
 *
 * [cityStationsTable] is the DynamoDB table of the stations of the journeys between cities (in [awsRegion]), null to
 * keep them in memory, see [CityJourneys]. [responseCacheTable] is the DynamoDB table of the responses of MOTIS shared
 * by the processes (in [awsRegion]), null for none, see [DynamoDbSharedCache]; [dataUpdate] is the daily switch of the
 * MOTIS server to the data it imported, until which its geocodings are kept (that of Transitous by default with it). [dynamoDbEndpoint] replaces the endpoint
 * of the region, e.g. DynamoDB Local.
 *
 * [identity] is the title and the website of the instance shown by the MCP clients.
 *
 * [reportsBucket] is the S3 bucket of the problems reported from the views and the web chat (in [awsRegion]), null to
 * write them in the logs, see [ProblemReports].
 *
 * [publicUrl] is the public origin of the web app (e.g. `https://errance.litote.org`), in the links of the pages of the
 * views (/v); null to take it from the request (its host, or the X-Forwarded-Host of a proxy).
 */
data class MotisMcpConfig(
    val contact: String?,
    val baseUrl: String = DEFAULT_BASE_URL,
    val logLevel: LogLevel = LogLevel.NONE,
    val tiles: MapTiles = MapTiles(),
    val viewDomains: Map<McpHost, String> = emptyMap(),
    val allowedHosts: List<String>? = null,
    val sncfRealtime: Boolean = true,
    val repairShapes: Boolean = true,
    val cityStationsTable: String? = null,
    val responseCacheTable: String? = null,
    val dataUpdate: DataUpdate? = null,
    val awsRegion: String? = null,
    val dynamoDbEndpoint: String? = null,
    val identity: ServerIdentity = ServerIdentity(),
    val sncfFeedsBucket: String? = null,
    val sncfFeedBaseUrl: String = SNCF_FEED_BASE_URL,
    val s3Endpoint: String? = null,
    val reportsBucket: String? = null,
    val publicUrl: String? = null,
) {
    init {
        // checked here, with the other settings: a usage error rather than a failure of the first tool call
        require(cityStationsTable == null || awsRegion != null) { "AWS_REGION is required with MOTIS_CITY_STATIONS_TABLE" }
        require(responseCacheTable == null || awsRegion != null) { "AWS_REGION is required with MOTIS_RESPONSE_CACHE_TABLE" }
        require(contact != null || !isTransitous(baseUrl)) {
            "MOTIS_APP_CONTACT is required with Transitous (e-mail address or website URL, sent in the User-Agent)"
        }
    }

    /** The clients catch their exceptions (returned as a 500 status): they are logged here rather than printed. */
    fun clientConfiguration(engine: HttpClientEngineFactory<*> = MOTIS_ENGINE): ClientConfiguration {
        val base = baseClientConfiguration(engine)
        return ClientConfiguration(
            baseUrl = base.baseUrl,
            logLevel = base.logLevel,
            userAgent = base.userAgent,
            engine = engine,
            json = base.json,
            client = base.client.measured(::motisEndpoint),
            exceptionLogger = { logger.warn(this) { "MOTIS API call failed: $this" } },
        )
    }

    /**
     * The `User-Agent` of the MOTIS clients, without keeping a client (e.g. the refresh of the feeds, which does not call
     * MOTIS): the library builds it only with its client, closed here at once.
     */
    fun userAgent(): String? = baseClientConfiguration(MOTIS_ENGINE).let { it.client.close(); it.userAgent }

    private fun baseClientConfiguration(engine: HttpClientEngineFactory<*>): ClientConfiguration =
        motisClientConfiguration(
            applicationName = APP_NAME,
            applicationVersion = APP_VERSION,
            contact = contact ?: APP_URL,
            baseUrl = baseUrl,
            logLevel = logLevel,
            engine = engine,
        )

    /** Store of the stations of the journeys between cities: created once, shared by the server instances. */
    fun cityStationsStore(): CityStationsStore =
        cityStationsTable?.let { table ->
            DynamoDbCityStationsStore.create(
                table,
                requireNotNull(awsRegion) { "AWS_REGION is required with MOTIS_CITY_STATIONS_TABLE" },
                dynamoDbEndpoint,
            )
        } ?: InMemoryCityStationsStore()

    /** Second level of the caches of the responses of MOTIS ([responseCacheTable]): created once, shared by the server instances. */
    fun sharedCache(): SharedCache = sharedCacheInstance

    private val sharedCacheInstance: SharedCache by lazy {
        responseCacheTable?.let { table ->
            DynamoDbSharedCache.create(
                table,
                namespace = baseUrl,
                region = requireNotNull(awsRegion) { "AWS_REGION is required with MOTIS_RESPONSE_CACHE_TABLE" },
                endpoint = dynamoDbEndpoint,
            )
        } ?: NoSharedCache
    }

    /** Real-time overlays of the stop times (see [MotisGateway]), sending the [userAgent] of the MOTIS clients. */
    fun realtimeOverlays(userAgent: String?, engine: HttpClientEngineFactory<*> = FEED_ENGINE): List<RealtimeOverlay> =
        if (sncfRealtime) {
            listOf(
                SncfRealtimeOverlay(
                    sncfHttpClient(engine),
                    userAgent,
                    url = SncfFeed.TRIP_UPDATES.url(sncfFeedBaseUrl),
                    tracksUrl = SncfFeed.TRACKS.url(sncfFeedBaseUrl),
                    store = sncfFeedStore,
                ),
            )
        } else {
            emptyList()
        }

    /** Sources of service alerts (see [MotisGateway]), sending the [userAgent] of the MOTIS clients. */
    fun alertSources(userAgent: String?, engine: HttpClientEngineFactory<*> = FEED_ENGINE): List<AlertSource> =
        if (sncfRealtime) {
            listOf(SncfAlerts(sncfHttpClient(engine), userAgent, url = SncfFeed.ALERTS.url(sncfFeedBaseUrl), store = sncfFeedStore))
        } else {
            emptyList()
        }

    /** Refresh of the feeds of the SNCF into [sncfFeedsBucket], sending the [userAgent] of the MOTIS clients. */
    fun sncfFeedRefresher(userAgent: String?, engine: HttpClientEngineFactory<*> = FEED_ENGINE): SncfFeedRefresher {
        // the store checked before the client is created (and kept)
        val store = requireNotNull(sncfFeedStore) { "MOTIS_SNCF_FEEDS_BUCKET is required to refresh the SNCF feeds" }
        return SncfFeedRefresher(sncfHttpClient(engine), userAgent, store, sncfFeedBaseUrl)
    }

    /** Store of the feeds of the SNCF, null without [sncfFeedsBucket]: created once, shared by the overlays. */
    private val sncfFeedStore: FeedStore? by lazy {
        sncfFeedsBucket?.let { bucket ->
            S3FeedStore.create(bucket, requireNotNull(awsRegion) { "AWS_REGION is required with MOTIS_SNCF_FEEDS_BUCKET" }, s3Endpoint)
        }
    }

    /** The problems reported, in [reportsBucket] or the logs: created once, shared by the server instances. */
    val problemReports: ProblemReports by lazy {
        ProblemReports(
            reportsBucket?.let { bucket ->
                S3ReportSink(s3Client(requireNotNull(awsRegion) { "AWS_REGION is required with MOTIS_REPORTS_BUCKET" }, s3Endpoint), bucket)
            } ?: LogReportSink,
        )
    }

    /** Clients of the open data of the SNCF, by engine: one for the real time and the alerts, with one connection pool. */
    private val sncfHttpClients = ConcurrentHashMap<HttpClientEngineFactory<*>, HttpClient>()

    /** Client of the open data of the SNCF (same server for all its feeds), kept for the life of the process. */
    internal fun sncfHttpClient(engine: HttpClientEngineFactory<*>): HttpClient = sncfHttpClients.computeIfAbsent(engine) { HttpClient(it).measured(::sncfEndpoint) }

    companion object {
        /** Name of a feed of the SNCF in the measures, e.g. `sncf-gtfs-rt-trip-updates`. */
        private fun sncfEndpoint(request: HttpRequestBuilder): String = request.url.encodedPath.substringAfterLast('/')

        const val DEFAULT_BASE_URL = "https://api.transitous.org/"

        /** True for the Transitous API (usage policy: a way of contact in the `User-Agent`). */
        fun isTransitous(baseUrl: String): Boolean {
            val host = Regex("""^https?://([^/:]+)""").find(baseUrl)?.groupValues?.get(1)?.lowercase() ?: return false
            return host == "transitous.org" || host.endsWith(".transitous.org")
        }

        fun fromEnv(env: Map<String, String> = System.getenv()): MotisMcpConfig =
            MotisMcpConfig(
                contact = env["MOTIS_APP_CONTACT"]?.takeIf { it.isNotBlank() },
                baseUrl = env["MOTIS_BASE_URL"]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL,
                logLevel = env["MOTIS_LOG_LEVEL"]?.takeIf { it.isNotBlank() }?.let(::parseLogLevel) ?: LogLevel.NONE,
                tiles =
                    MapTiles(
                        url = env["MOTIS_TILE_URL"]?.takeIf { it.isNotBlank() } ?: MapTiles.OSM_URL,
                        attribution = env["MOTIS_TILE_ATTRIBUTION"]?.takeIf { it.isNotBlank() } ?: MapTiles.OSM_ATTRIBUTION,
                        vectorUrl = env["MOTIS_VECTOR_TILE_URL"]?.takeIf { it.isNotBlank() },
                        vectorAttribution =
                            env["MOTIS_VECTOR_TILE_ATTRIBUTION"]?.takeIf { it.isNotBlank() } ?: MapTiles.PROTOMAPS_ATTRIBUTION,
                        railOverlays = env["MOTIS_RAIL_OVERLAY"]?.let(::parseRailOverlays).orEmpty(),
                    ),
                viewDomains =
                    McpHost.entries
                        .mapNotNull { host -> env[host.envName]?.takeIf { it.isNotBlank() }?.let { host to it } }
                        .toMap(),
                allowedHosts =
                    env["MCP_ALLOWED_HOSTS"]
                        ?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.ifEmpty { null },
                sncfRealtime = env.boolean("MOTIS_SNCF_REALTIME") ?: true,
                repairShapes = env.boolean("MOTIS_REPAIR_SHAPES") ?: true,
                cityStationsTable = env["MOTIS_CITY_STATIONS_TABLE"]?.takeIf { it.isNotBlank() },
                responseCacheTable = env["MOTIS_RESPONSE_CACHE_TABLE"]?.takeIf { it.isNotBlank() },
                dataUpdate =
                    env["MOTIS_DATA_UPDATE_TIME"]?.takeIf { it.isNotBlank() }?.let(DataUpdate::parse)
                        ?: DataUpdate.TRANSITOUS.takeIf { isTransitous(env["MOTIS_BASE_URL"]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL) },
                awsRegion = (env["AWS_REGION"] ?: env["AWS_DEFAULT_REGION"])?.takeIf { it.isNotBlank() },
                dynamoDbEndpoint = env["AWS_ENDPOINT_URL_DYNAMODB"]?.takeIf { it.isNotBlank() },
                identity =
                    ServerIdentity(
                        title = env["MOTIS_APP_TITLE"]?.takeIf { it.isNotBlank() } ?: ServerIdentity.DEFAULT_TITLE,
                        websiteUrl = env["MOTIS_APP_WEBSITE_URL"]?.takeIf { it.isNotBlank() } ?: APP_URL,
                    ),
                sncfFeedsBucket = env["MOTIS_SNCF_FEEDS_BUCKET"]?.takeIf { it.isNotBlank() },
                sncfFeedBaseUrl = env["MOTIS_SNCF_FEED_BASE_URL"]?.takeIf { it.isNotBlank() } ?: SNCF_FEED_BASE_URL,
                s3Endpoint = env["AWS_ENDPOINT_URL_S3"]?.takeIf { it.isNotBlank() },
                reportsBucket = env["MOTIS_REPORTS_BUCKET"]?.takeIf { it.isNotBlank() },
                publicUrl = env["MOTIS_PUBLIC_URL"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() },
            )

        private fun Map<String, String>.boolean(name: String): Boolean? =
            this[name]?.takeIf { it.isNotBlank() }?.let { value ->
                requireNotNull(value.trim().lowercase().toBooleanStrictOrNull()) { "$name must be true or false: \"$value\"" }
            }

        private fun parseRailOverlays(value: String): List<RailOverlay> =
            value
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { id ->
                    requireNotNull(RailOverlay.entries.firstOrNull { it.id == id.lowercase() }) {
                        "MOTIS_RAIL_OVERLAY must be a comma-separated list of ${RailOverlay.entries.joinToString { it.id }}: \"$value\""
                    }
                }.distinct()

        private fun parseLogLevel(value: String): LogLevel =
            requireNotNull(LogLevel.entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }) {
                "MOTIS_LOG_LEVEL must be one of ${LogLevel.entries.joinToString()}: \"$value\""
            }
    }
}

/**
 * Tiles of the maps of the views, and the [railOverlays] drawn over them.
 *
 * The raster tiles ([url], Leaflet URL template, e.g. `https://{s}.tile.example.org/{z}/{x}/{y}.png`) are replaced by
 * the vector tiles of [vectorUrl] when set: Protomaps basemap schema, `…/{z}/{x}/{y}.mvt` (e.g. the Protomaps hosted
 * API, `https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=…`, or a PMTiles deployment), drawn in the theme of the
 * host.
 * The default OpenStreetMap tiles are subject to the [tile usage policy](https://operations.osmfoundation.org/policies/tiles/).
 */
data class MapTiles(
    val url: String = OSM_URL,
    val attribution: String = OSM_ATTRIBUTION,
    val railOverlays: List<RailOverlay> = emptyList(),
    val vectorUrl: String? = null,
    val vectorAttribution: String = PROTOMAPS_ATTRIBUTION,
) {
    /** Origins of the tiles used and of the overlays, for the CSP of the views (`{s}` subdomains become a wildcard). */
    val origins: List<String>
        get() = (listOf(vectorUrl ?: url) + railOverlays.map { it.url }).map(::origin).distinct()

    companion object {
        const val OSM_URL = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        const val OSM_ATTRIBUTION = "&copy; <a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a> contributors"
        const val PROTOMAPS_ATTRIBUTION =
            "<a href=\"https://protomaps.com\">Protomaps</a> &copy; <a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a>"

        private fun origin(url: String): String {
            val match = Regex("""^(https?://[^/?]+)""").find(url) ?: error("Invalid tile URL: $url")
            return match.value.replace(Regex("""\{[a-z]}"""), "*")
        }
    }
}

/** Area covered by a [RailOverlay]: the views use the French one in France, the world one elsewhere. */
enum class OverlayArea(val id: String) { FRANCE("france"), WORLD("world") }

/**
 * Transparent raster tiles of the railways, drawn over the map (`MOTIS_RAIL_OVERLAY`), from [minZoom] to
 * [maxNativeZoom] (zoomed in beyond).
 */
enum class RailOverlay(
    val id: String,
    val url: String,
    val attribution: String,
    val area: OverlayArea,
    val minZoom: Int,
    val maxNativeZoom: Int,
) {
    /** Railways of the BD TOPO, open data of the IGN (Géoplateforme, no key): France only, zoom 6 to 18. */
    IGN(
        "ign",
        "https://data.geopf.fr/wmts?SERVICE=WMTS&VERSION=1.0.0&REQUEST=GetTile&STYLE=normal&TILEMATRIXSET=PM" +
            "&FORMAT=image/png&LAYER=TRANSPORTNETWORKS.RAILWAYS&TILEMATRIX={z}&TILEROW={y}&TILECOL={x}",
        "&copy; <a href=\"https://www.ign.fr/\">IGN</a>",
        OverlayArea.FRANCE,
        minZoom = 6,
        maxNativeZoom = 18,
    ),

    /**
     * OpenRailwayMap (volunteer servers, [usage policy](https://wiki.openstreetmap.org/wiki/OpenRailwayMap/API): light
     * use by public free applications): the world.
     */
    OPENRAILWAYMAP(
        "openrailwaymap",
        "https://tiles.openrailwaymap.org/standard/{z}/{x}/{y}.png",
        "Data &copy; <a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a> contributors, " +
            "Style: <a href=\"https://creativecommons.org/licenses/by-sa/2.0/\">CC-BY-SA 2.0</a> " +
            "<a href=\"https://www.openrailwaymap.org/\">OpenRailwayMap</a>",
        OverlayArea.WORLD,
        minZoom = 0,
        maxNativeZoom = 19,
    ),
}
