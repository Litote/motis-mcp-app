package org.litote.motis.mcp.lambda

import com.asyncant.aws.lambda.runtime.AwsLambdaRuntimeHttp11Client
import com.asyncant.aws.lambda.runtime.LambdaClient

/** The environment variable giving the address of the Lambda runtime API (`host:port`). */
internal const val RUNTIME_API_ENV = "AWS_LAMBDA_RUNTIME_API"

/**
 * Serves the invocations of the Lambda runtime API at [runtimeApi] (in [RUNTIME_API_ENV]) with [handler], one after
 * the other, for the life of the process.
 *
 * As `runLambda` of the runtime library, an exception of the [handler] fails its invocation (its message sent as the
 * error, counted in the `Errors` of the function); but the next invocations are served, where `runLambda` stops its
 * loop: the process, kept alive by the threads of its clients, then never asked for the next invocation, and each failed
 * one ended at the timeout of the function (a refresh of the feeds failing after 10 s billed 60 s), its instance then
 * killed (a cold start for the next one).
 */
internal fun serveLambda(handler: (String) -> String, runtimeApi: String) {
    val client = LambdaClient(AwsLambdaRuntimeHttp11Client(runtimeApi))
    while (true) {
        // fails when the runtime API does not give an invocation: the process exits, and Lambda starts another one
        val event = client.retrieveNextEvent()
        try {
            client.sendResponse(event.context, handler(event.data.decodeToString()).encodeToByteArray())
        } catch (e: Exception) {
            // logged by the handler
            client.sendError(event.context, e::class.simpleName ?: "UnhandledException", e.message ?: e.toString())
        }
    }
}
