package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KLogger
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
import org.litote.motis.mcp.realtime.RealtimeOverlay
import org.litote.motis.mcp.realtime.RenfeRealtimeOverlay
import org.litote.motis.mcp.realtime.TrenitaliaRealtimeOverlay
import org.litote.motis.mcp.realtime.AlertSource
import org.litote.motis.mcp.realtime.sncf.SNCF_FEED_BASE_URL
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher
import org.litote.motis.mcp.realtime.sncf.SncfTrainPublisher
import org.litote.motis.mcp.realtime.sncf.SncfTrainStore
import org.litote.motis.mcp.realtime.sncf.SncfAlerts
import org.litote.motis.mcp.realtime.sncf.SncfRealtimeOverlay
import org.litote.motis.mcp.realtime.sncf.SncfTrainAlerts
import org.litote.motis.mcp.realtime.sncf.SncfTrainReader
import org.litote.motis.mcp.realtime.sncf.SncfTrainRealtimeOverlay
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

const val APP_NAME: String = "motis-mcp-app"
const val APP_URL: String = "https://github.com/Litote/motis-mcp-app"

/**
 * Name of the instance shown by the MCP clients (`serverInfo`): by default the project, e.g. "Errance" and its website
 * for the instance of errance.litote.org.
 */
data class ServerIdentity(
    val title: String = DEFAULT_TITLE,
    val websiteUrl: String = APP_URL,
) {
    companion object {
        const val DEFAULT_TITLE: String = "MOTIS explorer"
    }
}

private val logger: KLogger = KotlinLogging.logger {}

/**
 * OkHttp engine of the clients of MOTIS, with [upstreamLimits]: a request ends within [MOTIS_CALL_TIMEOUT], its server
 * silent until then (MOTIS answers once its search is done, the slowest ones beyond the 10 s of OkHttp).
 */
internal val MOTIS_ENGINE: HttpClientEngineFactory<OkHttpConfig> =
    OkHttp.config { config { upstreamLimits(MOTIS_CALL_TIMEOUT, MOTIS_CALL_TIMEOUT) } }

/**
 * OkHttp engine of the clients of the real-time feeds, with [upstreamLimits]: a request ends within [FEED_CALL_TIMEOUT],
 * its server silent for [FEED_READ_TIMEOUT] at most.
 */
internal val FEED_ENGINE: HttpClientEngineFactory<OkHttpConfig> =
    OkHttp.config { config { upstreamLimits(FEED_CALL_TIMEOUT, FEED_READ_TIMEOUT) } }

/**
 * Limits of the calls to a data source:
 * - concurrent requests: [MAX_REQUESTS_PER_HOST] by host (5 by default in OkHttp), enough for the parallel calls of a
 *   few concurrent tool calls (6 stop times of data_sources, 4 journeys between cities and their shapes), the next ones
 *   queued. The limit is that of an [io.ktor.client.HttpClient]: all the MOTIS clients share the one of their
 *   [ClientConfiguration], the feeds of the SNCF that of [MotisMcpConfig.sncfHttpClient]. Its [Dispatcher] is not
 *   shared between them: Ktor shuts it down with its engine;
 * - a whole request (body included) ends within [callTimeout]: a tool error rather than a timeout of the whole call
 *   (60 s on the Lambda);
 * - the server silent for [readTimeout] at most, waiting for the response or between two parts of its body (10 s by
 *   default in OkHttp).
 */
internal fun OkHttpClient.Builder.upstreamLimits(callTimeout: Duration, readTimeout: Duration? = null): OkHttpClient.Builder =
    apply {
        dispatcher(Dispatcher().apply { maxRequestsPerHost = MAX_REQUESTS_PER_HOST })
        callTimeout(callTimeout.toJavaDuration())
        readTimeout?.let { readTimeout(it.toJavaDuration()) }
    }

/**
 * A request to MOTIS: the slowest ones (reachability of a large area, long journeys) still answered before the Lambda
 * timeout. Also the time MOTIS may take to answer ([MOTIS_ENGINE]): its response comes at the end of its search.
 */
internal val MOTIS_CALL_TIMEOUT: Duration = 50.seconds

/** A request of a real-time feed (up to 16 MB): its [org.litote.motis.mcp.realtime.CachedFeed] usually times out first. */
internal val FEED_CALL_TIMEOUT: Duration = 25.seconds

/**
 * Silence of the server of a real-time feed before its request fails: the SIRI Lite feed of the SNCF, usually read in
 * 2 s, stalls in the middle of its body now and then (0.6 % of the downloads in December 2026) and does not resume, even
 * after 20 s. Short enough for the refresh of the feed to download it again (see
 * [org.litote.motis.mcp.realtime.sncf.SNCF_FEED_RETRY_MINIMUM]).
 */
internal val FEED_READ_TIMEOUT: Duration = 6.seconds

internal const val MAX_REQUESTS_PER_HOST: Int = 16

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
 * refreshed out of the tool calls train by train into a [SncfTrainStore], see [SncfFeedRefresher],
 * the trains then read by the tool calls, see [SncfTrainReader].
 *
 * [trenitaliaRealtime] and [renfeRealtime] add the real time of the Trenitalia trains in France and of the long distance
 * trains of Renfe without real time in MOTIS, see [TrenitaliaRealtimeOverlay] and [RenfeRealtimeOverlay].
 *
 * [repairShapes] replaces the detours of the shapes of the transit legs by straight lines between their stops, see
 * [org.litote.motis.mcp.dto.LegGeometry].
 *
 * [identity] is the title and the website of the instance shown by the MCP clients.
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
    val identity: ServerIdentity = ServerIdentity(),
    val sncfFeedBaseUrl: String = SNCF_FEED_BASE_URL,
    val publicUrl: String? = null,
    val trenitaliaRealtime: Boolean = true,
    val renfeRealtime: Boolean = true,
) {
    init {
        // checked here, with the other settings: a usage error rather than a failure of the first tool call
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
            // the guard first: a request it does not send is not measured
            client = upstreamGuard.install(base.client).measured(::motisEndpoint),
            exceptionLogger = {
                // already logged by the guard: a request without response, or not sent (paused)
                if (this is UpstreamGuardException) logger.debug(this) { message } else logger.warn(this) { "MOTIS API call failed: $this" }
            },
        )
    }

    /** Pause of the calls to MOTIS when it asks to slow down, shared by the clients of [clientConfiguration]. */
    private val upstreamGuard: UpstreamGuard = UpstreamGuard("MOTIS", ::motisEndpoint)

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

    /**
     * Real-time overlays of the stop times (see [MotisGateway]), sending the [userAgent] of the MOTIS clients to download
     * their feeds, or reading their trains from [trains] when given (see [ServerStores.sncfTrains]).
     */
    fun realtimeOverlays(
        userAgent: String?,
        engine: HttpClientEngineFactory<*> = FEED_ENGINE,
        trains: SncfTrainReader? = null,
    ): List<RealtimeOverlay> =
        sncfRealtimeOverlays(userAgent, engine, trains) +
            listOfNotNull(
                if (trenitaliaRealtime) TrenitaliaRealtimeOverlay(HttpClient(engine).measured { "trenitalia-gtfs-rt" }, userAgent) else null,
                if (renfeRealtime) RenfeRealtimeOverlay(HttpClient(engine).measured { "renfe-gtfs-rt" }, userAgent) else null,
            )

    private fun sncfRealtimeOverlays(
        userAgent: String?,
        engine: HttpClientEngineFactory<*>,
        trains: SncfTrainReader?,
    ): List<RealtimeOverlay> =
        if (sncfRealtime && trains != null) {
            listOf(SncfTrainRealtimeOverlay(trains))
        } else if (sncfRealtime) {
            listOf(
                SncfRealtimeOverlay(
                    sncfHttpClient(engine),
                    userAgent,
                    url = SncfFeed.TRIP_UPDATES.url(sncfFeedBaseUrl),
                    tracksUrl = SncfFeed.TRACKS.url(sncfFeedBaseUrl),
                ),
            )
        } else {
            emptyList()
        }

    /**
     * Sources of service alerts (see [MotisGateway]), sending the [userAgent] of the MOTIS clients to download their
     * feed, or reading their trains from [trains] when given (see [ServerStores.sncfTrains]).
     */
    fun alertSources(
        userAgent: String?,
        engine: HttpClientEngineFactory<*> = FEED_ENGINE,
        trains: SncfTrainReader? = null,
    ): List<AlertSource> =
        if (sncfRealtime && trains != null) {
            listOf(SncfTrainAlerts(trains))
        } else if (sncfRealtime) {
            listOf(SncfAlerts(sncfHttpClient(engine), userAgent, url = SncfFeed.ALERTS.url(sncfFeedBaseUrl)))
        } else {
            emptyList()
        }

    /**
     * Refresh of the real time of the SNCF train by train into [trains], sending the [userAgent] of the MOTIS clients, the
     * state of the trains written kept there too (see [SncfTrainPublisher]).
     */
    fun sncfFeedRefresher(
        userAgent: String?,
        trains: SncfTrainStore,
        engine: HttpClientEngineFactory<*> = FEED_ENGINE,
    ): SncfFeedRefresher = SncfFeedRefresher(sncfHttpClient(engine), userAgent, SncfTrainPublisher(trains), sncfFeedBaseUrl)

    /** Clients of the open data of the SNCF, by engine: one for the real time and the alerts, with one connection pool. */
    private val sncfHttpClients: ConcurrentHashMap<HttpClientEngineFactory<*>, HttpClient> = ConcurrentHashMap()

    /** Client of the open data of the SNCF (same server for all its feeds), kept for the life of the process. */
    internal fun sncfHttpClient(engine: HttpClientEngineFactory<*>): HttpClient = sncfHttpClients.computeIfAbsent(engine) { HttpClient(it).measured(::sncfEndpoint) }

    companion object {
        /** Name of a feed of the SNCF in the measures, e.g. `sncf-gtfs-rt-trip-updates`. */
        private fun sncfEndpoint(request: HttpRequestBuilder): String = request.url.encodedPath.substringAfterLast('/')

        const val DEFAULT_BASE_URL: String = "https://api.transitous.org/"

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
                trenitaliaRealtime = env.boolean("MOTIS_TRENITALIA_REALTIME") ?: true,
                renfeRealtime = env.boolean("MOTIS_RENFE_REALTIME") ?: true,
                repairShapes = env.boolean("MOTIS_REPAIR_SHAPES") ?: true,
                identity =
                    ServerIdentity(
                        title = env["MOTIS_APP_TITLE"]?.takeIf { it.isNotBlank() } ?: ServerIdentity.DEFAULT_TITLE,
                        websiteUrl = env["MOTIS_APP_WEBSITE_URL"]?.takeIf { it.isNotBlank() } ?: APP_URL,
                    ),
                sncfFeedBaseUrl = env["MOTIS_SNCF_FEED_BASE_URL"]?.takeIf { it.isNotBlank() } ?: SNCF_FEED_BASE_URL,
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
        const val OSM_URL: String = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        const val OSM_ATTRIBUTION: String = "&copy; <a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a> contributors"
        const val PROTOMAPS_ATTRIBUTION: String =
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
    /**
     * Railways of the IGN, open data (Géoplateforme, no key), zoom 6 to 18: Europe up to zoom 12 (EuroGlobalMap), France
     * only beyond (BD TOPO).
     */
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
