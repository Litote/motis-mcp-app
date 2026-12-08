package org.litote.motis.mcp.lambda

import org.litote.motis.mcp.realtime.InstanceFreezes
import com.asyncant.platform.requireEnv
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.MCP_ROUTE
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.lambda.aws.AwsConfig
import org.litote.motis.mcp.apps.loadViews
import org.litote.motis.mcp.render.Resvg
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.render.ViewPages
import org.litote.motis.mcp.render.sharedImages
import org.litote.motis.mcp.render.viewPages
import org.litote.motis.mcp.rejectUnknownMcpHosts
import org.litote.motis.mcp.mcpHost
import org.litote.motis.mcp.viewDomain
import kotlin.time.TimeSource

// lazy: created after the level of the logs is set (applyLogLevel)
private val logger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.Main") }

/** One line per request ([requestLine]), always logged like the timing of the tool calls, for the dashboard. */
private val requestLogger by lazy { KotlinLogging.logger("org.litote.motis.mcp.requests") }

/** Level of the logs of the application (slf4j-simple), e.g. `info` to log each tool call. */
internal const val LOG_LEVEL_ENV = "MOTIS_APP_LOG_LEVEL"

private val LOG_LEVELS = listOf("trace", "debug", "info", "warn", "error", "off")

/**
 * The level of the `org.litote` logs given by [LOG_LEVEL_ENV] (`warn` in simplelogger.properties when not set), or null.
 * Set by the workflow `lambda-log-level.yml`, without deploy.
 */
internal fun logLevel(env: Map<String, String>): String? =
    env[LOG_LEVEL_ENV]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.also {
        require(it in LOG_LEVELS) { "$LOG_LEVEL_ENV must be one of ${LOG_LEVELS.joinToString()}: \"$it\"" }
    }

/** Before the first logger: slf4j-simple reads the level of a logger when it is created (system properties first). */
private fun applyLogLevel() {
    logLevel(System.getenv())?.let { System.setProperty("org.slf4j.simpleLogger.log.org.litote", it) }
}

/**
 * MCP endpoints `/mcp` and `/mcp/<host>` of the Lambda, in stateless Streamable HTTP mode: successive requests of a client may reach
 * different Lambda instances, so no session is kept in memory. Every request is answered in JSON (no SSE stream).
 *
 * The DNS rebinding protection is disabled: it protects servers listening on localhost, this endpoint is public. The
 * [guard] rejects the requests that do not come through CloudFront, and limits the tool calls of each client.
 * The Ktor application is built once per Lambda instance and reused by its invocations.
 */
class McpLambda internal constructor(
    private val guard: RequestGuard?,
    images: SharedImages?,
    pages: ViewPages? = null,
    createServer: RoutingContext.() -> Server,
) {
    constructor(createServer: RoutingContext.() -> Server) : this(null, null, null, createServer)

    private val server: EmbeddedServer<LambdaEngine, LambdaEngine.Configuration> =
        embeddedServer(LambdaEngine) {
            rejectUnknownMcpHosts()
            mcpStatelessStreamableHttp(path = MCP_ROUTE, enableDnsRebindingProtection = false) { createServer() }
            images?.let { sharedImages(it) }
            pages?.let { viewPages(it) }
        }.apply { start(wait = false) }

    suspend fun handle(event: FunctionUrlEvent): FunctionUrlResponse {
        val start = TimeSource.Monotonic.markNow()
        var statusCode = 500
        try {
            return (guard?.check(event) ?: server.engine.handle(event)).also { statusCode = it.statusCode }
        } finally {
            requestLogger.info { requestLine(event, statusCode, start.elapsedNow().inWholeMilliseconds) }
        }
    }

    /** Handles a function URL event serialized in JSON. */
    fun handle(event: String): String {
        val response =
            try {
                runBlocking { handle(lambdaJson.decodeFromString<FunctionUrlEvent>(event)) }
            } catch (e: Exception) {
                logger.error(e) { "Technical error: ${e.message}" }
                FunctionUrlResponse(statusCode = 500)
            }
        // the instance may be frozen once the response is returned, until its next invocation
        InstanceFreezes.mayFreeze()
        return lambdaJson.encodeToString(response)
    }
}

/** MCP server of the Lambda, configured from the environment (see the README). */
fun createMcpLambda(): McpLambda {
    val config = MotisMcpConfig.fromEnv()
    val stores = AwsConfig.fromEnv().stores(config.baseUrl)
    val motis = config.clientConfiguration()
    val gateway = MotisGateway(
        motis,
        overlays = config.realtimeOverlays(motis.userAgent, stores.sncfFeeds, trains = stores.sncfTrains),
        alertSources = config.alertSources(motis.userAgent, stores.sncfFeeds, trains = stores.sncfTrains),
        repairShapes = config.repairShapes,
        sharedCache = stores.sharedCache,
        dataUpdate = stores.dataUpdate,
    )
    // during the init of the instance and its first request: most instances serve only a few tool calls
    gateway.warmUp()
    val views = loadViews(config.tiles, config.publicUrl)
    val images = SharedImages.of(createMotisMcpServer(gateway, config, views, stores), Resvg.load(), config)
    return McpLambda(RequestGuard.fromEnv(System.getenv()), images, ViewPages(config.identity.title, images.drawsImages, images.source, config.publicUrl)) {
        createMotisMcpServer(gateway, config, views, stores, viewDomain(config), host = mcpHost())
    }
}

/**
 * The MCP server, or the refresh of the feeds when the `handler` of the function ([LAMBDA_HANDLER_ENV]) is
 * [REFRESH_HANDLER]: both functions run this executable.
 */
fun main() {
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    applyLogLevel()
    if (System.getenv(LAMBDA_HANDLER_ENV) == REFRESH_HANDLER) {
        val refresh = createFeedRefreshLambda()
        logger.info { "Feed refresh Lambda started" }
        serveLambda(refresh::handle, requireEnv(RUNTIME_API_ENV))
    } else {
        val lambda = createMcpLambda()
        // an instance initialized ahead of its first invocation is frozen until it: its prefetch with it
        InstanceFreezes.mayFreeze()
        logger.info { "MCP Lambda started" }
        serveLambda(lambda::handle, requireEnv(RUNTIME_API_ENV))
    }
}

/** The `handler` of the function, set by the Lambda runtime (`bootstrap` for the MCP server). */
internal const val LAMBDA_HANDLER_ENV = "_HANDLER"
