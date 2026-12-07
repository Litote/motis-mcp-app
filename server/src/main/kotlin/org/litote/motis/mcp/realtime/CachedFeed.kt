package org.litote.motis.mcp.realtime

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
 * - in the background, the stale value is kept, and loaded again after [backgroundRetryDelay] at the earliest, or by the
 *   next call after a timeout: on a Lambda, a background load frozen with the instance after its response times out as
 *   soon as the instance is called again, without the feed being slow.
 *
 * A load may change the [ttl] of the value it returns ([LoadScope.ttl]), e.g. shorter for a value read from a store than
 * for one downloaded.
 *
 * Concurrent calls share a single load, started once: those waiting for a call's load that fails get null, without
 * loading the feed again (only the cancellation of the call loading it makes another one load it); those waiting for a
 * background load that fails look the feed up again, the stale value being too old to be served. The background loads
 * run in [backgroundScope], outside the call that started them (on a Lambda, an instance frozen after its response
 * finishes them when it is called again).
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
    private val load: suspend LoadScope.() -> T,
) {
    /** Scope of a load: the [ttl] of the value it returns, [CachedFeed.ttl] unless the load changes it. */
    class LoadScope(var ttl: Duration)

    private class Loaded<T>(val value: T, val at: TimeMark, val ttl: Duration)

    /** What [get] does, decided under [lock]. */
    private sealed interface Lookup<out T> {
        /** [value], and [refresh] the load to start in the background, already in [loading]. */
        class Serve<T>(val value: T, val refresh: CompletableDeferred<T>?) : Lookup<T>

        data object Disabled : Lookup<Nothing>

        /** Waits for the load in progress, a background one if [inBackground]. */
        class Wait<T>(val pending: CompletableDeferred<T>, val inBackground: Boolean) : Lookup<T>

        /** Loads the feed, [pending] being already in [loading]. */
        class Load<T>(val pending: CompletableDeferred<T>) : Lookup<T>
    }

    /** A load that did not end within [timeout]: an error, unlike the cancellation of its caller. */
    private class FeedTimeoutException(timeout: Duration) : Exception("no answer within $timeout")

    /** Name in the measures of the calls, e.g. `sncf-gtfs-rt-alerts` (one word in a log line). */
    private val slug = name.lowercase().replace(NOT_IN_SLUG, "-")

    /** Guards [loaded], [loading], [loadingInBackground], [disabledUntil] and [nextBackgroundLoad]. */
    private val lock = Any()
    private var loaded: Loaded<T>? = null
    private var loading: CompletableDeferred<T>? = null

    /** True when [loading] is a background load. */
    private var loadingInBackground = false
    private var disabledUntil: TimeMark? = null
    private var nextBackgroundLoad: TimeMark? = null

    suspend fun get(): T? =
        when (val lookup = lookup()) {
            is Lookup.Serve -> {
                recordCacheLookup(slug, hit = true)
                lookup.refresh?.let(::startInBackground)
                lookup.value
            }
            Lookup.Disabled -> null
            is Lookup.Wait -> await(lookup)
            is Lookup.Load -> {
                recordCacheLookup(slug, hit = false)
                try {
                    loadFor(lookup.pending, inBackground = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // disabled by loadFor, under the lock releasing the load
                    null
                }
            }
        }

    /**
     * Starts a background load when the feed has no value and none is loading, e.g. when a Lambda instance starts: the
     * first call waits for it rather than loading the feed itself, or gets it already loaded. It fails as a call's load:
     * the calls waiting for it get null, and the feed is not used for [retryDelay] (a call does not wait for a second
     * timeout after the one of the prefetch).
     */
    fun prefetch() {
        val pending =
            synchronized(lock) {
                if (loaded != null || loading != null || disabledUntil?.hasNotPassedNow() == true) return
                CompletableDeferred<T>().also {
                    loading = it
                    // waited for as a call's load
                    loadingInBackground = false
                }
            }
        startInBackground(pending, prefetch = true)
    }

    /** What a call does, chosen under the lock: a background load or a call's one started at most once. */
    private fun lookup(): Lookup<T> =
        synchronized(lock) {
            val current = loaded
            val age = current?.at?.elapsedNow()
            val inProgress = loading
            when {
                current != null && age != null && age < current.ttl -> Lookup.Serve(current.value, refresh = null)
                current != null && age != null && age < current.ttl + staleFor -> {
                    // the background load is started here, under the lock: a single one for the concurrent calls
                    val refresh =
                        if (inProgress == null && nextBackgroundLoad?.hasNotPassedNow() != true) {
                            CompletableDeferred<T>().also {
                                loading = it
                                loadingInBackground = true
                            }
                        } else {
                            null
                        }
                    Lookup.Serve(current.value, refresh)
                }
                disabledUntil?.hasNotPassedNow() == true -> Lookup.Disabled
                inProgress != null -> Lookup.Wait(inProgress, loadingInBackground)
                else ->
                    Lookup.Load(
                        CompletableDeferred<T>().also {
                            loading = it
                            loadingInBackground = false
                        },
                    )
            }
        }

    /** Waits for the load of another call or the background one: a miss, measured apart from the loads of the calls. */
    private suspend fun await(lookup: Lookup.Wait<T>): T? {
        recordCacheLookup(slug, hit = false)
        val start = TimeSource.Monotonic.markNow()
        return try {
            lookup.pending.await()
        } catch (e: CancellationException) {
            // the call that loaded the feed was cancelled, not this one: looked up again
            currentCoroutineContext().ensureActive()
            get()
        } catch (e: Exception) {
            // failed load, already reported by its loader: a call's one is not loaded again by its waiting
            // calls, a background one (which does not disable the feed) is
            if (lookup.inBackground) get() else null
        } finally {
            recordUpstream("$slug-wait", start.elapsedNow())
        }
    }

    /** Loads the feed in [backgroundScope]: a [prefetch] (failing as a call's load), or a refresh of a stale value. */
    private fun startInBackground(
        pending: CompletableDeferred<T>,
        prefetch: Boolean = false,
    ) {
        backgroundScope
            .launch {
                try {
                    loadFor(pending, inBackground = true, prefetch = prefetch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // a failed prefetch is logged by release, disabling the feed
                    if (!prefetch) logger.warn { "$name not refreshed ($e): stale value kept" }
                }
            }.invokeOnCompletion { cause ->
                // cancelled before it started: the load is released
                if (cause != null) release(pending, cause)
            }
    }

    /**
     * Loads the feed for [pending], the load in [loading]: its timeout is a [FeedTimeoutException], unlike the timeout of
     * a caller, which cancels it.
     */
    private suspend fun loadFor(
        pending: CompletableDeferred<T>,
        inBackground: Boolean,
        prefetch: Boolean = false,
    ): T {
        val start = TimeSource.Monotonic.markNow()
        try {
            val scope = LoadScope(ttl)
            val value =
                withTimeoutOrNull(timeout) { scope.load() } ?: throw FeedTimeoutException(timeout)
            synchronized(lock) {
                loaded = Loaded(value, timeSource.markNow(), scope.ttl)
                if (loading === pending) loading = null
            }
            pending.complete(value)
            return value
        } catch (e: Throwable) {
            // a failed load delays the next one (a background refresh, unless it timed out) or disables the feed (a call's
            // load or a prefetch), under the lock releasing it: no call starts another before
            val failed = e !is CancellationException
            val refresh = inBackground && !prefetch
            release(pending, e, retryInBackground = refresh && failed && e !is FeedTimeoutException, disable = !refresh && failed)
            throw e
        } finally {
            // the whole load (download and parsing, unlike its request), in the measures of the call waiting for it
            if (!inBackground) recordUpstream("$slug-load", start.elapsedNow())
        }
    }

    /**
     * Ends [pending] with [cause] unless it is already done, and makes way for another load: a background one after
     * [backgroundRetryDelay] at the earliest if [retryInBackground], none for [retryDelay] if [disable].
     */
    private fun release(
        pending: CompletableDeferred<T>,
        cause: Throwable,
        retryInBackground: Boolean = false,
        disable: Boolean = false,
    ) {
        if (disable) logger.warn { "$name unavailable ($cause): disabled for $retryDelay" }
        synchronized(lock) {
            if (retryInBackground) nextBackgroundLoad = timeSource.markNow() + backgroundRetryDelay
            if (disable) disabledUntil = timeSource.markNow() + retryDelay
            if (loading === pending) loading = null
        }
        pending.completeExceptionally(cause)
    }
}

/** Characters replaced in the name of a feed in the measures. */
private val NOT_IN_SLUG = Regex("[^a-z0-9]+")

/** Background loads of the feeds, for the life of the process: a failure does not cancel the others. */
internal val FEED_REFRESH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("feed refresh"))
