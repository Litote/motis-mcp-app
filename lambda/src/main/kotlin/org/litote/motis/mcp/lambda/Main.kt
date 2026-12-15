package org.litote.motis.mcp.lambda

import com.asyncant.platform.requireEnv
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging

// lazy: created after the level of the logs is set (applyLogLevel)
private val logger: KLogger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.Main") }

/** Level of the logs of the application (slf4j-simple), e.g. `info` to log each tool call. */
internal const val LOG_LEVEL_ENV: String = "MOTIS_APP_LOG_LEVEL"

private val LOG_LEVELS: List<String> = listOf("trace", "debug", "info", "warn", "error", "off")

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
 * The MCP server, the refresh of the feeds when the `handler` of the function ([LAMBDA_HANDLER_ENV]) is
 * [REFRESH_HANDLER], or the Mastodon bots when it is [BOT_HANDLER]: the three functions run this executable.
 */
fun main() {
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    applyLogLevel()
    when (System.getenv(LAMBDA_HANDLER_ENV)) {
        REFRESH_HANDLER -> {
            val refresh = createFeedRefreshLambda()
            logger.info { "Feed refresh Lambda started" }
            serveLambda(refresh::handle, requireEnv(RUNTIME_API_ENV))
        }
        BOT_HANDLER -> serveLambda(createBotLambda()::handle, requireEnv(RUNTIME_API_ENV))
        else -> {
            val lambda = createMcpLambda()
            logger.info { "MCP Lambda started" }
            serveLambda(lambda::handle, requireEnv(RUNTIME_API_ENV))
        }
    }
}

/** The `handler` of the function, set by the Lambda runtime (`bootstrap` for the MCP server). */
internal const val LAMBDA_HANDLER_ENV: String = "_HANDLER"
