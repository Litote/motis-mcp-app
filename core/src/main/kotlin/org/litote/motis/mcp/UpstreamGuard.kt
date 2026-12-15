package org.litote.motis.mcp

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.currentCoroutineContext
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val logger: KLogger = KotlinLogging.logger {}

/** Markers of the log lines counted by the CloudWatch metric filters of the alarms (infra/alerts.tf). */
internal const val UPSTREAM_ERROR_MARKER: String = "UPSTREAM_ERROR"
internal const val UPSTREAM_PAUSED_MARKER: String = "UPSTREAM_PAUSED"

/** Pause of the calls after a 503 with a `Retry-After` of 0. */
internal val DEFAULT_UPSTREAM_PAUSE: Duration = 30.seconds

/**
 * Pause of the requests to an endpoint after a 429 without a `Retry-After` (Transitous sends none): a limit of the
 * requests of a moment (e.g. the journeys between the stations of two cities asked at once), not a server down.
 */
internal val DEFAULT_RATE_LIMIT_PAUSE: Duration = 10.seconds

/** Longest pause of the calls, whatever the `Retry-After` asks: the server is tried again by then. */
internal val MAX_UPSTREAM_PAUSE: Duration = 10.minutes

/** A failure of a request seen by an [UpstreamGuard], already logged by it. */
sealed class UpstreamGuardException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** A request not sent: the server asked to slow down, the calls are paused for [retryAfterSeconds]. */
class UpstreamPausedException(val server: String, val retryAfterSeconds: Long) :
    UpstreamGuardException("$server calls paused for $retryAfterSeconds s: the server asked to slow down")

/** The longest pause met by the requests of the current tool call, in seconds, recorded in its [CallStats]. */
internal suspend fun upstreamPauseMet(): Long? = currentCoroutineContext()[CallStats]?.pausedSeconds

/** A request without response (network error, timeout), its exception as [cause]. */
class UpstreamUnansweredException(server: String, endpoint: String, cause: Exception) :
    UpstreamGuardException("$server $endpoint: no response ($cause)", cause)

/** Statuses of a server unavailable or overloaded, counted as failures: not its other errors (a 500 of MOTIS answers a request it cannot handle). */
private val FAILURE_STATUSES: Set<Int> = setOf(429, 502, 503, 504)

/**
 * Circuit breaker of the calls to a server ([server], e.g. MOTIS): when it asks to slow down, its calls are paused for
 * the time of its `Retry-After` (seconds or HTTP date, at most [maxPause]): the requests of the pause fail at once with
 * an [UpstreamPausedException], without being sent, the pause recorded in the [CallStats] of the tool call (see
 * [upstreamPauseMet]). It asks to slow down:
 * - by a 429 (rate limit): the requests to the same endpoint only are paused ([rateLimitPause] without `Retry-After`
 *   or with 0): the journeys (`plan`, costly) may be limited while the departures (`stoptimes`) are not;
 * - by a 503 with a `Retry-After` (overloaded): all its calls are paused ([defaultPause] when 0 or in the past).
 *
 * A 503 without `Retry-After` is a failure of a moment, like a 502, which does not stop the other calls (an optional
 * request failed, e.g. a reverse geocoding, does not fail the next tool calls). The server is not retried by this
 * client: a tool call fails, and the model or the user retries later.
 *
 * The pause is in memory, per process (per Lambda instance): each instance learns it from its own next request. The
 * concurrent requests are bounded by the engine (see [upstreamLimits]).
 *
 * Logged with a marker counted by an alarm (no argument of the request, only its [endpoint]):
 * - [UPSTREAM_ERROR_MARKER]: each failed request (429, 502, 503, 504, no response, thrown as an
 *   [UpstreamUnansweredException]);
 * - [UPSTREAM_PAUSED_MARKER]: each start of a pause.
 */
internal class UpstreamGuard(
    private val server: String,
    private val endpoint: (HttpRequestBuilder) -> String,
    private val defaultPause: Duration = DEFAULT_UPSTREAM_PAUSE,
    private val rateLimitPause: Duration = DEFAULT_RATE_LIMIT_PAUSE,
    private val maxPause: Duration = MAX_UPSTREAM_PAUSE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { message -> logger.warn { message } },
) {
    /** End of the pause of all the calls (epoch milliseconds), in the past when they are not paused. */
    private val pausedUntil: AtomicLong = AtomicLong(0)

    /** End of the pause of the calls by endpoint, after a 429. */
    private val endpointPausedUntil: ConcurrentHashMap<String, AtomicLong> = ConcurrentHashMap()

    /** Installs the guard on [client], before the interceptors installed later (a request not sent is not measured). */
    fun install(client: HttpClient): HttpClient =
        client.apply {
            plugin(HttpSend).intercept { request ->
                val name = endpoint(request)
                checkNotPaused(name)
                val call =
                    try {
                        execute(request)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("$UPSTREAM_ERROR_MARKER: $server $name: no response (${e::class.simpleName})")
                        throw UpstreamUnansweredException(server, name, e)
                    }
                answered(name, call.response.status.value, call.response.headers[HttpHeaders.RetryAfter])
                call
            }
        }

    private suspend fun checkNotPaused(name: String) {
        val now = clock()
        val until = maxOf(pausedUntil.get(), endpointPausedUntil[name]?.get() ?: 0)
        if (now < until) {
            val seconds = (until - now + 999) / 1000
            currentCoroutineContext()[CallStats]?.paused(seconds)
            throw UpstreamPausedException(server, seconds)
        }
    }

    private fun answered(name: String, status: Int, retryAfter: String?) {
        if (status !in FAILURE_STATUSES) return
        log("$UPSTREAM_ERROR_MARKER: $server $name: HTTP status $status")
        when {
            status == 429 -> pause(name, status, retryAfter, rateLimitPause, endpointPausedUntil.computeIfAbsent(name) { AtomicLong(0) }, "$name calls")
            status == 503 && retryAfter != null -> pause(name, status, retryAfter, defaultPause, pausedUntil, "calls")
        }
    }

    private fun pause(name: String, status: Int, retryAfter: String?, default: Duration, until: AtomicLong, paused: String) {
        val now = clock()
        val asked = retryAfter?.let { retryAfterMillis(it, now) }?.takeIf { it > 0 } ?: default.inWholeMilliseconds
        val pause = asked.coerceAtMost(maxPause.inWholeMilliseconds)
        val previous = until.getAndAccumulate(now + pause, ::maxOf)
        // logged once per pause: the concurrent requests answered the same are in the same pause
        if (previous <= now) log("$UPSTREAM_PAUSED_MARKER: $server $name answered HTTP status $status: $paused paused for ${(pause + 999) / 1000} s")
    }

    companion object {
        /** The delay of a `Retry-After` (seconds, or an HTTP date) from [now], null when unreadable. */
        internal fun retryAfterMillis(value: String, now: Long): Long? {
            val text = value.trim()
            // bounded before the conversion: a huge value does not overflow to a short pause
            text.toLongOrNull()?.let { return if (it >= 0) it.coerceAtMost(Long.MAX_VALUE / 1000) * 1000 else null }
            return runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now }
                .getOrNull()
                ?.coerceAtLeast(0)
        }
    }
}
