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
 * - in the background, the stale value is kept, and loaded again after [backgroundRetryDelay] at the earliest.
 *
 * A background load (a refresh or a [prefetch]) is frozen with a Lambda instance after its response, and its timeout
 * fires as soon as the instance is called again, long after [timeout]: such a timeout, telling nothing of the feed, is
 * not a failure (neither a delay nor a disabled feed), the next call loads the feed again.
 *
 * A load may change the [ttl] of the value it returns ([LoadScope.ttl]), e.g. shorter for a value read from a store than
 * for one downloaded, or skip a [prefetch] ([LoadScope.skip]).
 *
 * Concurrent calls share a single load, started once. Those waiting for a load that fails look the feed up again: after
 * a call's load or a prefetch that failed, the feed is disabled and they get null without loading it again; after a
 * background refresh, the stale value is too old to be served and they load it. The background loads run in
 * [backgroundScope], outside the call that started them.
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
    /**
     * Scope of a load: the [ttl] of the value it returns, [CachedFeed.ttl] unless the load changes it, and whether it is a
     * [prefetch].
     */
    class LoadScope(var ttl: Duration, val prefetch: Boolean = false) {
        /** Gives up a [prefetch] (e.g. a feed it would have to download), without failing: the next call loads the feed. */
        fun skip(): Nothing = throw SkippedLoad()
    }

    /** A [LoadScope.skip]: not a failure. */
    private class SkippedLoad : Exception("prefetch skipped")

    private class Loaded<T>(val value: T, val at: TimeMark, val ttl: Duration)

    /** What [get] does, decided under [lock]. */
    private sealed interface Lookup<out T> {
        /** [value], and [refresh] the load to start in the background, already in [loading]. */
        class Serve<T>(val value: T, val refresh: CompletableDeferred<T>?) : Lookup<T>

        data object Disabled : Lookup<Nothing>

        /** Waits for the load in progress. */
        class Wait<T>(val pending: CompletableDeferred<T>) : Lookup<T>

        /** Loads the feed, [pending] being already in [loading]. */
        class Load<T>(val pending: CompletableDeferred<T>) : Lookup<T>
    }

    /** A load that did not end within [timeout]: an error, unlike the cancellation of its caller. */
    private class FeedTimeoutException(timeout: Duration) : Exception("no answer within $timeout")

    /** Name in the measures of the calls, e.g. `sncf-gtfs-rt-alerts` (one word in a log line). */
    private val slug = name.lowercase().replace(NOT_IN_SLUG, "-")

    /** Guards [loaded], [loading], [disabledUntil] and [nextBackgroundLoad]. */
    private val lock = Any()
    private var loaded: Loaded<T>? = null
    private var loading: CompletableDeferred<T>? = null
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
     * timeout after the one of the prefetch); skipped or frozen, the next call loads the feed.
     */
    fun prefetch() {
        val pending =
            synchronized(lock) {
                if (loaded != null || loading != null || disabledUntil?.hasNotPassedNow() == true) return
                CompletableDeferred<T>().also { loading = it }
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
                            CompletableDeferred<T>().also { loading = it }
                        } else {
                            null
                        }
                    Lookup.Serve(current.value, refresh)
                }
                disabledUntil?.hasNotPassedNow() == true -> Lookup.Disabled
                inProgress != null -> Lookup.Wait(inProgress)
                else -> Lookup.Load(CompletableDeferred<T>().also { loading = it })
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
            // failed load, already reported by its loader: looked up again, null when it disabled the feed
            get()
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
                } catch (e: SkippedLoad) {
                    logger.debug { "$name not prefetched" }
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
        val started = timeSource.markNow()
        try {
            val scope = LoadScope(ttl, prefetch)
            val value =
                withTimeoutOrNull(timeout) { scope.load() } ?: throw FeedTimeoutException(timeout)
            synchronized(lock) {
                loaded = Loaded(value, timeSource.markNow(), scope.ttl)
                if (loading === pending) loading = null
            }
            pending.complete(value)
            return value
        } catch (e: Throwable) {
            // a failed load delays the next one (a background refresh) or disables the feed (a call's load or a prefetch),
            // under the lock releasing it: no call starts another before. Not a failure: a skipped prefetch, and a
            // timeout fired long after its time (frozen with a Lambda instance)
            val frozen = e is FeedTimeoutException && started.elapsedNow() > timeout * 2
            val failed = e !is CancellationException && e !is SkippedLoad && !frozen
            val refresh = inBackground && !prefetch
            release(pending, e, retryInBackground = refresh && failed, disable = !refresh && failed)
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
