package org.litote.motis.mcp.realtime

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.litote.motis.mcp.TtlCache
import org.litote.motis.mcp.recordUpstream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * Feed loaded at most once a [ttl]. When it fails or does not load within [timeout], it is not used for [retryDelay]:
 * [get] returns null.
 */
internal class CachedFeed<T : Any>(
    private val name: String,
    ttl: Duration,
    private val timeout: Duration,
    private val timeSource: TimeSource,
    private val retryDelay: Duration = 5.minutes,
    private val load: suspend () -> T,
) {
    private val slug = name.lowercase().replace(NOT_IN_SLUG, "-")
    private val cache = TtlCache<Unit, T>(maxSize = 1, ttl = ttl, timeSource, name = slug)

    @Volatile
    private var disabledUntil: TimeMark? = null

    suspend fun get(): T? {
        if (disabledUntil?.hasNotPassedNow() == true) return null
        return try {
            cache.getOrPut(Unit) { measuredLoad() }
        } catch (e: TimeoutCancellationException) {
            disable("no answer within $timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            disable(e.toString())
        }
    }

    /** Loads the feed, its whole duration in the measures of the call (download and parsing, unlike its request). */
    private suspend fun measuredLoad(): T {
        val start = TimeSource.Monotonic.markNow()
        try {
            return withTimeout(timeout) { load() }
        } finally {
            recordUpstream("$slug-load", start.elapsedNow())
        }
    }

    private fun disable(reason: String): Nothing? {
        logger.warn { "$name unavailable ($reason): disabled for $retryDelay" }
        disabledUntil = timeSource.markNow() + retryDelay
        return null
    }
}

/** Characters replaced in the name of the cache in the measures, e.g. `sncf-gtfs-rt-alerts` (one word in a log line). */
private val NOT_IN_SLUG = Regex("[^a-z0-9]+")
