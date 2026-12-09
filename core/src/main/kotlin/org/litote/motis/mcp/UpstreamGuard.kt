package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** Markers of the log lines counted by the CloudWatch metric filters of the alarms (infra/alerts.tf). */
internal const val UPSTREAM_ERROR_MARKER = "UPSTREAM_ERROR"
internal const val UPSTREAM_PAUSED_MARKER = "UPSTREAM_PAUSED"

/** Pause of the calls after a 429 or a 503 without a `Retry-After`. */
internal val DEFAULT_UPSTREAM_PAUSE = 30.seconds

/** Longest pause of the calls, whatever the `Retry-After` asks: the server is tried again by then. */
internal val MAX_UPSTREAM_PAUSE = 10.minutes

/** A request not sent: the server asked to slow down, the calls are paused for [retryAfterSeconds]. */
class UpstreamPausedException(val server: String, val retryAfterSeconds: Long) :
    RuntimeException("$server calls paused for $retryAfterSeconds s: the server asked to slow down")

/**
 * Circuit breaker of the calls to a server ([server], e.g. MOTIS): when it answers 429 (rate limit) or 503 (overloaded),
 * its calls are paused for the time of its `Retry-After` (seconds or HTTP date), [defaultPause] without one, at most
 * [maxPause]: the requests of the pause fail at once with an [UpstreamPausedException], without being sent. The server
 * is not retried by this client: a tool call fails, and the model or the user retries later.
 *
 * The pause is in memory, per process (per Lambda instance): each instance learns it from its own next request. The
 * concurrent requests are bounded by the engine (see [upstreamLimits]).
 *
 * Logged with a marker counted by an alarm (no argument of the request, only its [endpoint]):
 * - [UPSTREAM_ERROR_MARKER]: each failed request (429, 5xx, no response);
 * - [UPSTREAM_PAUSED_MARKER]: each start of a pause.
 */
internal class UpstreamGuard(
    private val server: String,
    private val endpoint: (HttpRequestBuilder) -> String,
    private val defaultPause: Duration = DEFAULT_UPSTREAM_PAUSE,
    private val maxPause: Duration = MAX_UPSTREAM_PAUSE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { message -> logger.warn { message } },
) {
    /** End of the pause (epoch milliseconds), in the past when the calls are not paused. */
    private val pausedUntil = AtomicLong(0)

    /** Installs the guard on [client], before the interceptors installed later (a request not sent is not measured). */
    fun install(client: HttpClient): HttpClient =
        client.apply {
            plugin(HttpSend).intercept { request ->
                val now = clock()
                val until = pausedUntil.get()
                if (now < until) throw UpstreamPausedException(server, (until - now + 999) / 1000)
                val name = endpoint(request)
                val call =
                    try {
                        execute(request)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("$UPSTREAM_ERROR_MARKER: $server $name: no response (${e::class.simpleName})")
                        throw e
                    }
                val response = call.response
                val status = response.status.value
                if (status == 429 || status >= 500) log("$UPSTREAM_ERROR_MARKER: $server $name: HTTP status $status")
                if (status == 429 || status == 503) pause(name, status, response.headers[HttpHeaders.RetryAfter])
                call
            }
        }

    private fun pause(name: String, status: Int, retryAfter: String?) {
        val now = clock()
        val pause = (retryAfter?.let { retryAfterMillis(it, now) } ?: defaultPause.inWholeMilliseconds).coerceIn(0, maxPause.inWholeMilliseconds)
        val until = now + pause
        val previous = pausedUntil.getAndAccumulate(until, ::maxOf)
        // logged once per pause: the concurrent requests answered the same are in the same pause
        if (previous <= now) log("$UPSTREAM_PAUSED_MARKER: $server $name answered HTTP status $status: calls paused for ${(pause + 999) / 1000} s")
    }

    companion object {
        /** The delay of a `Retry-After` (seconds, or an HTTP date) from [now], null when unreadable. */
        internal fun retryAfterMillis(value: String, now: Long): Long? {
            val text = value.trim()
            text.toLongOrNull()?.let { return if (it >= 0) it * 1000 else null }
            return runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now }
                .getOrNull()
                ?.coerceAtLeast(0)
        }
    }
}
