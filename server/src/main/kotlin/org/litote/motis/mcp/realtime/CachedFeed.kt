package org.litote.motis.mcp.realtime

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.litote.motis.mcp.recordCacheLookup
import org.litote.motis.mcp.recordUpstream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * Feed loaded at most once a [ttl], then served stale for [staleFor] while it is loaded again in the background: once
 * loaded, the calls do not wait for its download (up to 16 MB), but the first one after [ttl] + [staleFor] without calls.
 *
 * When a load fails or does not end within [timeout]:
 * - without a value to serve, the feed is not used for [retryDelay] ([get] returns null);
 * - in the background, the stale value is kept, and loaded again after [backgroundRetryDelay] at the earliest.
 *
 * Concurrent calls share a single load. The background loads run in [backgroundScope], outside the call that started
 * them (on a Lambda, an instance frozen after its response finishes them when it is called again).
 */
internal class CachedFeed<T : Any>(
    private val name: String,
    private val ttl: Duration,
    private val timeout: Duration,
    private val timeSource: TimeSource,
    private val staleFor: Duration = ttl,
    private val retryDelay: Duration = 5.minutes,
    private val backgroundRetryDelay: Duration = 30.seconds,
    private val backgroundScope: CoroutineScope = FEED_REFRESH_SCOPE,
    private val load: suspend () -> T,
) {
    private class Loaded<T>(val value: T, val at: TimeMark)

    /** What [get] does, decided under [lock]. */
    private sealed interface Lookup<out T> {
        class Serve<T>(val value: T, val refresh: Boolean) : Lookup<T>

        data object Disabled : Lookup<Nothing>

        data object Load : Lookup<Nothing>
    }

    /** Name in the measures of the calls, e.g. `sncf-gtfs-rt-alerts` (one word in a log line). */
    private val slug = name.lowercase().replace(NOT_IN_SLUG, "-")

    /** Guards [loaded], [loading], [disabledUntil] and [nextBackgroundLoad]. */
    private val lock = Any()
    private var loaded: Loaded<T>? = null
    private var loading: CompletableDeferred<T>? = null
    private var disabledUntil: TimeMark? = null
    private var nextBackgroundLoad: TimeMark? = null

    /** The last background load, for the tests. */
    @Volatile
    internal var backgroundLoad: Job? = null
        private set

    suspend fun get(): T? {
        val lookup =
            synchronized(lock) {
                val current = loaded
                val age = current?.at?.elapsedNow()
                when {
                    current != null && age != null && age < ttl -> Lookup.Serve(current.value, refresh = false)
                    current != null && age != null && age < ttl + staleFor ->
                        Lookup.Serve(current.value, refresh = loading == null && nextBackgroundLoad?.hasNotPassedNow() != true)
                    disabledUntil?.hasNotPassedNow() == true -> Lookup.Disabled
                    else -> Lookup.Load
                }
            }
        return when (lookup) {
            is Lookup.Serve -> {
                recordCacheLookup(slug, hit = true)
                if (lookup.refresh) backgroundLoad = backgroundScope.launch { loadInBackground() }
                lookup.value
            }
            Lookup.Disabled -> null
            Lookup.Load ->
                try {
                    loadShared(inBackground = false)
                } catch (e: TimeoutCancellationException) {
                    disable("no answer within $timeout")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    disable(e.toString())
                }
        }
    }

    private suspend fun loadInBackground() {
        try {
            loadShared(inBackground = true)
        } catch (e: TimeoutCancellationException) {
            failedInBackground("no answer within $timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failedInBackground(e.toString())
        }
    }

    /** Loads the feed, or waits for the load in progress. */
    private suspend fun loadShared(inBackground: Boolean): T {
        val (pending, loader) =
            synchronized(lock) {
                loading?.let { it to false } ?: (CompletableDeferred<T>().also { loading = it } to true)
            }
        if (!loader) {
            if (!inBackground) recordCacheLookup(slug, hit = true)
            return try {
                pending.await()
            } catch (e: CancellationException) {
                // the loader was cancelled, not this caller: it loads the feed itself
                currentCoroutineContext().ensureActive()
                loadShared(inBackground)
            }
        }
        if (!inBackground) recordCacheLookup(slug, hit = false)
        val start = TimeSource.Monotonic.markNow()
        try {
            val value = withTimeout(timeout) { load() }
            synchronized(lock) {
                loaded = Loaded(value, timeSource.markNow())
                loading = null
            }
            pending.complete(value)
            return value
        } catch (e: Throwable) {
            synchronized(lock) { loading = null }
            pending.completeExceptionally(e)
            throw e
        } finally {
            // the whole load (download and parsing, unlike its request), in the measures of the call waiting for it
            if (!inBackground) recordUpstream("$slug-load", start.elapsedNow())
        }
    }

    private fun failedInBackground(reason: String) {
        logger.warn { "$name not refreshed ($reason): stale value kept, loaded again in $backgroundRetryDelay at the earliest" }
        synchronized(lock) { nextBackgroundLoad = timeSource.markNow() + backgroundRetryDelay }
    }

    private fun disable(reason: String): Nothing? {
        logger.warn { "$name unavailable ($reason): disabled for $retryDelay" }
        synchronized(lock) { disabledUntil = timeSource.markNow() + retryDelay }
        return null
    }
}

/** Characters replaced in the name of a feed in the measures. */
private val NOT_IN_SLUG = Regex("[^a-z0-9]+")

/** Background loads of the feeds, for the life of the process: a failure does not cancel the others. */
internal val FEED_REFRESH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("feed refresh"))
