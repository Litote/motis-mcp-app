package org.litote.motis.mcp.lambda

import io.ktor.events.Events
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.BaseApplicationEngine
import io.ktor.util.pipeline.execute
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.readByteArray
import kotlin.io.encoding.Base64

/**
 * Ktor engine running one function URL event through the Ktor pipeline. No socket is bound: [start] and [stop] only
 * raise the lifecycle events of [BaseApplicationEngine].
 */
class LambdaEngine internal constructor(
    environment: ApplicationEnvironment,
    monitor: Events,
    developmentMode: Boolean,
    private val applicationProvider: () -> Application,
) : BaseApplicationEngine(environment, monitor, developmentMode) {
    class Configuration : BaseApplicationEngine.Configuration()

    override fun start(wait: Boolean): ApplicationEngine = this

    override fun stop(gracePeriodMillis: Long, timeoutMillis: Long) {
        // no server to release
    }

    /**
     * The body is read while the pipeline writes it: a byte channel holds at most 1 MiB (CHANNEL_MAX_SIZE), and a write
     * beyond waits for a reader, e.g. forever for the view of the tools read alone.
     */
    suspend fun handle(event: FunctionUrlEvent): FunctionUrlResponse =
        coroutineScope {
            val call = LambdaApplicationCall(applicationProvider(), event, currentCoroutineContext())
            val body = async { call.response.capturedBody.readRemaining().readByteArray() }
            try {
                pipeline.execute(call)
            } finally {
                call.response.capturedBody.flushAndClose()
            }
            call.response.toFunctionUrlResponse(body.await())
        }

    companion object Factory : ApplicationEngineFactory<LambdaEngine, Configuration> {
        override fun configuration(configure: Configuration.() -> Unit): Configuration = Configuration().apply(configure)

        override fun create(
            environment: ApplicationEnvironment,
            monitor: Events,
            developmentMode: Boolean,
            configuration: Configuration,
            applicationProvider: () -> Application,
        ): LambdaEngine = LambdaEngine(environment, monitor, developmentMode, applicationProvider)
    }
}

private fun LambdaApplicationResponse.toFunctionUrlResponse(bytes: ByteArray): FunctionUrlResponse {
    val headers = capturedHeaders.entries().associate { (name, values) -> name to values.joinToString(",") }
    val text =
        headers.entries
            .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
            ?.let { ContentType.parse(it.value) }
            ?.let { it.contentType == "text" || it.contentSubtype.contains("json") || it.contentSubtype.contains("javascript") }
            ?: false
    return FunctionUrlResponse(
        statusCode = capturedStatus.value,
        headers = headers,
        body = if (bytes.isEmpty()) null else if (text) bytes.decodeToString() else Base64.encode(bytes),
        base64Encoded = bytes.isNotEmpty() && !text,
    )
}
