package org.litote.motis.mcp.lambda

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

// lazy: created after the level of the logs is set by the launcher (lambda/Main.kt)
private val logger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.McpLambda") }

/** One line per request ([requestLine]), always logged like the timing of the tool calls, for the dashboard. */
private val requestLogger by lazy { KotlinLogging.logger("org.litote.motis.mcp.requests") }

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
        overlays = config.realtimeOverlays(motis.userAgent, trains = stores.sncfTrains),
        alertSources = config.alertSources(motis.userAgent, trains = stores.sncfTrains),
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
