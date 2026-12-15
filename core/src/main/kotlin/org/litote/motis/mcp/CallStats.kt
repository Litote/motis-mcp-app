package org.litote.motis.mcp

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.encodedPath
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Measures of a tool call, in its coroutine context: the calls to the data sources (MOTIS, real-time feeds) by
 * endpoint, and the hits and misses of the caches by name. Summarized in one log line per call, without the arguments
 * of the call, to see where the time goes and which caches are worth it.
 *
 * The calls made by a coroutine waiting for the load of another call (a cache miss shared by concurrent calls) are
 * counted in the call that loads.
 */
internal class CallStats : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CallStats>

    private class Upstream {
        val count: AtomicInteger = AtomicInteger()
        val totalMs: AtomicLong = AtomicLong()
        val maxMs: AtomicLong = AtomicLong()
    }

    private class Cache {
        val hits: AtomicInteger = AtomicInteger()
        val misses: AtomicInteger = AtomicInteger()
    }

    private val upstream: ConcurrentHashMap<String, CallStats.Upstream> = ConcurrentHashMap<String, Upstream>()
    private val caches: ConcurrentHashMap<String, CallStats.Cache> = ConcurrentHashMap<String, Cache>()
    private val paused: AtomicLong = AtomicLong(0)

    /** The longest pause of the requests not sent ([UpstreamGuard]), in seconds; null when none was paused. */
    val pausedSeconds: Long? get() = paused.get().takeIf { it > 0 }

    /** A request not sent: the calls to its server are paused for [seconds] more. */
    fun paused(seconds: Long) {
        paused.accumulateAndGet(seconds, ::maxOf)
    }

    fun upstream(endpoint: String, duration: Duration) {
        val ms = duration.inWholeMilliseconds
        upstream.computeIfAbsent(endpoint) { Upstream() }.apply {
            count.incrementAndGet()
            totalMs.addAndGet(ms)
            maxMs.accumulateAndGet(ms, ::maxOf)
        }
    }

    fun cache(name: String, hit: Boolean) {
        caches.computeIfAbsent(name) { Cache() }.apply { if (hit) hits.incrementAndGet() else misses.incrementAndGet() }
    }

    /**
     * E.g. `upstream=4 [stoptimes 3×610ms max 700ms, geocode 1×120ms] cache [geocode 1/1, stationLines 0/1]`: by
     * endpoint, the number of calls, their average and longest duration (in parallel, the sum is not the elapsed
     * time); by cache, the hits over the lookups.
     */
    fun summary(): String {
        val calls = upstream.entries.sortedByDescending { it.value.totalMs.get() }
        val total = calls.sumOf { it.value.count.get() }
        val endpoints =
            calls.joinToString(", ", " [", "]") { (endpoint, u) ->
                val n = u.count.get()
                val average = u.totalMs.get() / n
                if (n == 1) "$endpoint ${average}ms" else "$endpoint $n×${average}ms max ${u.maxMs.get()}ms"
            }
        val lookups =
            caches.entries.sortedBy { it.key }.joinToString(", ", " cache [", "]") { (name, c) ->
                "$name ${c.hits.get()}/${c.hits.get() + c.misses.get()}"
            }
        return "upstream=$total" + (if (total > 0) endpoints else "") + (pausedSeconds?.let { " paused=${it}s" } ?: "") +
            (if (caches.isEmpty()) "" else lookups)
    }

    /**
     * One line by endpoint, e.g. `stoptimes for departures: 3 calls 1830 ms max 700 ms`: the number of calls, their
     * total and longest duration, for the counts and durations by endpoint of the dashboard (infra/dashboard.tf).
     */
    fun endpointLines(tool: String): List<String> =
        upstream.entries.sortedBy { it.key }.map { (endpoint, u) ->
            "$endpoint for $tool: ${u.count.get()} calls ${u.totalMs.get()} ms max ${u.maxMs.get()} ms"
        }
}

/** Counts a call to the data source [endpoint] in the measures of the current tool call, if any. */
internal suspend fun recordUpstream(endpoint: String, duration: Duration) {
    currentCoroutineContext()[CallStats]?.upstream(endpoint, duration)
}

/** Counts a lookup in the cache [name] in the measures of the current tool call, if any. */
internal suspend fun recordCacheLookup(name: String, hit: Boolean) {
    currentCoroutineContext()[CallStats]?.cache(name, hit)
}

/**
 * Measures each request of this client in the measures of the current tool call, if any, under the name given by
 * [endpoint] (failed requests included): until its response headers, the time of the server (the download of the body
 * and its parsing are not included).
 */
internal fun HttpClient.measured(endpoint: (HttpRequestBuilder) -> String): HttpClient =
    apply {
        plugin(HttpSend).intercept { request ->
            val stats = currentCoroutineContext()[CallStats] ?: return@intercept execute(request)
            val start = TimeSource.Monotonic.markNow()
            try {
                execute(request)
            } finally {
                stats.upstream(endpoint(request), start.elapsedNow())
            }
        }
    }

/** Name of a MOTIS endpoint: its path without the API version, e.g. `stoptimes` or `map/routes`. */
internal fun motisEndpoint(request: HttpRequestBuilder): String =
    request.url.encodedPath.trim('/').replace(MOTIS_API_PREFIX, "").ifEmpty { "motis" }

private val MOTIS_API_PREFIX: Regex = Regex("""^(.*/)?api/[^/]+/""")
