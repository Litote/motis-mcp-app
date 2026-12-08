package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.cors.routing.CORS
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import org.litote.motis.mcp.apps.loadViews
import org.litote.motis.mcp.render.Resvg
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.render.ViewPages
import org.litote.motis.mcp.render.sharedImages
import org.litote.motis.mcp.render.viewPages
import kotlin.system.exitProcess

// lazy: the logging library must be configured before its first use (see main)
private val logger by lazy { KotlinLogging.logger {} }

private const val USAGE =
    """
Usage: motis-mcp-app [--stdio | --http [--port <port>] [--host <host>]]

  --stdio          MCP over stdin/stdout (default)
  --http           MCP over Streamable HTTP, endpoint /mcp (and /mcp/chatgpt, /mcp/claude), and the images of the
                   results at /img (e.g. /img/departures.png?stop=Lyon+Part-Dieu), and the pages of the views without an
                   assistant at /v, served with the web app (its script /viewer/viewer.js: see docs/EMBED.md)
  --port <port>    HTTP port (default 3001)
  --host <host>    HTTP bind address (default 127.0.0.1)

Environment:
  MOTIS_APP_CONTACT    e-mail address or website URL sent in the User-Agent: required with Transitous (usage policy)
  MOTIS_BASE_URL       MOTIS API (default https://api.transitous.org/)
  MOTIS_LOG_LEVEL      Ktor client log level: NONE (default), INFO, HEADERS, BODY, ALL
  MOTIS_TILE_URL       raster tiles of the maps (default https://tile.openstreetmap.org/{z}/{x}/{y}.png)
  MOTIS_TILE_ATTRIBUTION  attribution of the tiles (HTML)
  MOTIS_VECTOR_TILE_URL  vector tiles of the Protomaps basemap (.../{z}/{x}/{y}.mvt), replacing the raster tiles
  MOTIS_VECTOR_TILE_ATTRIBUTION  attribution of the vector tiles (HTML, default Protomaps and OpenStreetMap)
  MOTIS_RAIL_OVERLAY   railways drawn over the maps, comma-separated (default: none): ign (France),
                       openrailwaymap (the world; elsewhere than France with ign)
  MOTIS_VIEW_DOMAIN_<HOST>  dedicated origin of the views (_meta.ui.domain) on the endpoint /mcp/<host> of a host:
                       CHATGPT, CLAUDE (default: computed from the endpoint URL)
  MCP_ALLOWED_HOSTS    comma-separated host names accepted in HTTP mode (default: localhost only)
  MOTIS_SNCF_REALTIME  true (default): real time of the SNCF GTFS-RT feed for the SNCF trains without real time in MOTIS,
                       and service alerts of the SNCF trains
  MOTIS_RESVG_LIBRARY  path of the resvg library rendering the images (default: libresvg.so in the library path);
                       without it, no image
  MOTIS_PUBLIC_URL     public origin of the web app, in the links of the pages /v (default: the host of the request, or
                       the X-Forwarded-Host of a proxy)
"""

/** Options of the command line. */
internal data class CliOptions(val http: Boolean = false, val port: Int = DEFAULT_PORT, val host: String = DEFAULT_HOST) {
    companion object {
        const val DEFAULT_PORT = 3001
        const val DEFAULT_HOST = "127.0.0.1"
    }
}

/** Invalid command line, reported with the usage. */
internal class UsageException(message: String) : IllegalArgumentException(message)

internal fun parseArguments(args: Array<String>): CliOptions {
    /** Value of the option [name], an error when it has none. */
    fun option(name: String): String? =
        args.indexOf(name).takeIf { it >= 0 }?.let {
            args.getOrNull(it + 1)?.takeUnless { value -> value.startsWith("--") } ?: throw UsageException("$name requires a value")
        }

    val port =
        option("--port")?.let { it.toIntOrNull()?.takeIf { port -> port in 1..65535 } ?: throw UsageException("invalid port \"$it\"") }
    return CliOptions(http = "--http" in args, port = port ?: CliOptions.DEFAULT_PORT, host = option("--host") ?: CliOptions.DEFAULT_HOST)
}

fun main(args: Array<String>) = start(args, System.getenv(), System.`in`.asSource().buffered(), System.out.asSink().buffered())

/** Runs the command line [args] with the environment [env], [input]/[output] being the stdio of the MCP protocol. */
internal fun start(args: Array<String>, env: Map<String, String>, input: Source, output: Sink) {
    // kotlin-logging prints a startup message on stdout, which carries the MCP protocol in stdio mode
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    if ("--help" in args || "-h" in args) {
        println(USAGE.trimIndent())
        return
    }
    val (options, config) =
        try {
            parseArguments(args) to MotisMcpConfig.fromEnv(env)
        } catch (e: IllegalArgumentException) {
            usageError(e.message ?: "invalid arguments")
        }
    ignoredLambdaSettings(env).takeIf { it.isNotEmpty() }?.let { ignored ->
        logger.warn {
            "${ignored.joinToString()} ignored: read by the AWS Lambda only (docs/AWS-DEPLOYMENT.md), this server keeps " +
                "everything in memory or in its logs"
        }
    }
    serve(options, config, input, output)
}

/** Settings of the storage of the AWS Lambda, not read by this server (see `AwsConfig` in lambda/). */
private val LAMBDA_SETTINGS =
    listOf(
        "MOTIS_CITY_STATIONS_TABLE",
        "MOTIS_RESPONSE_CACHE_TABLE",
        "MOTIS_DATA_UPDATE_TIME",
        "MOTIS_SNCF_FEEDS_BUCKET",
        "MOTIS_REPORTS_BUCKET",
    )

/** The settings of the Lambda set in [env]: ignored, a self-hosted server set up before they were Lambda only. */
internal fun ignoredLambdaSettings(env: Map<String, String>): List<String> = LAMBDA_SETTINGS.filter { !env[it].isNullOrBlank() }

/**
 * Serves the MCP server of [config], over HTTP or on [input]/[output] (stdio), until it stops. What outlives a tool call
 * is kept in the process ([stores]).
 */
internal fun serve(options: CliOptions, config: MotisMcpConfig, input: Source, output: Sink, stores: ServerStores = ServerStores()) {
    val motis = config.clientConfiguration()
    val gateway = MotisGateway(
        motis,
        overlays = config.realtimeOverlays(motis.userAgent, stores.sncfFeeds, trains = stores.sncfTrains),
        alertSources = config.alertSources(motis.userAgent, stores.sncfFeeds, trains = stores.sncfTrains),
        repairShapes = config.repairShapes,
        sharedCache = stores.sharedCache,
        dataUpdate = stores.dataUpdate,
    )
    // the connection to the shared cache opened before the first tool call; the feeds by a long-running HTTP server only
    gateway.warmUp(feeds = options.http)
    val views = loadViews(config.tiles, config.publicUrl)
    val create = { viewDomain: String?, host: McpHost? -> createMotisMcpServer(gateway, config, views, stores, viewDomain, host = host) }

    if (options.http) {
        val (_, port, host) = options
        logger.info { "MCP server listening on http://$host:$port$MCP_PATH (MOTIS: ${config.baseUrl})" }
        embeddedServer(CIO, host = host, port = port) {
            install(CORS) {
                anyHost()
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Post)
                allowMethod(HttpMethod.Delete)
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
                allowHeader("Mcp-Protocol-Version")
                // sent by some clients on the SSE GET (Ktor SSE, as the MCP Kotlin SDK in a browser)
                allowHeader(HttpHeaders.CacheControl)
            }
            // the views (ui:// resources: ~500 kB of HTML, with the texts of every language) shrink by 3 to 4 on the wire;
            // text/event-stream is not compressed by default, the SSE responses stay streamed. The Lambda is behind
            // CloudFront, which compresses
            install(Compression) {
                gzip { minimumSize(1024) }
            }
            rejectUnknownMcpHosts()
            // stateless, as the Lambda: the tools keep no state, and the SDK never expires the idle sessions of the
            // stateful mode (a long-running server would keep those of every client in memory)
            mcpStatelessStreamableHttp(path = MCP_ROUTE, allowedHosts = config.allowedHosts?.plus(listOf("localhost", "127.0.0.1"))) {
                create(viewDomain(config), mcpHost())
            }
            val images = SharedImages.of(create(null, null), Resvg.load(), config)
            sharedImages(images)
            viewPages(ViewPages(config.identity.title, images.drawsImages, images.source, config.publicUrl))
        }.start(wait = true)
    } else {
        runBlocking { serveStdio(create(null, null), config.baseUrl, input, output) }
    }
}

/**
 * Serves [server] on [input]/[output] until the end of [input] (client gone). The end is awaited on the transport,
 * registered before the session starts reading: a short input (the AOT training of the Dockerfile) can reach its end
 * and close the session before createSession returns, a callback added to the session then is never called.
 */
internal suspend fun serveStdio(server: Server, motisBaseUrl: String, input: Source, output: Sink) {
    val transport = StdioServerTransport(input = input, output = output)
    val closed = CompletableDeferred<Unit>()
    transport.onClose { closed.complete(Unit) }
    server.createSession(transport)
    logger.info { "MCP server running on stdio (MOTIS: $motisBaseUrl)" }
    closed.await()
}

/** Invalid arguments or configuration: reported on stderr (stdout carries the MCP protocol in stdio mode). */
private fun usageError(message: String): Nothing {
    System.err.println("Error: $message")
    System.err.println(USAGE.trimIndent())
    exitProcess(2)
}
