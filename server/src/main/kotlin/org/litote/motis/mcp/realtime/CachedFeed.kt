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
 * - a call's load: the feed is not used for [retryDelay] ([get] returns null);
 * - a background refresh: the stale value is kept, and loaded again after [backgroundRetryDelay] at the earliest;
 * - a [prefetch]: the calls waiting for it get null, without waiting for a second timeout, and the next ones load it.
 *
 * A background load (a refresh or a [prefetch]) may be frozen with a Lambda instance after a response (see
 * [InstanceFreezes]): its timeout then fires as soon as the instance is called again, well after its time, telling
 * nothing of the feed. Such a load, like a skipped one ([LoadScope.skip]), is not a failure: the calls waiting for it, and the next ones, load the
 * feed again.
 *
 * A load may change the [ttl] of the value it returns ([LoadScope.ttl]), e.g. shorter for a value read from a store than
 * for one downloaded. A value is as old as the start of its load: one read before a freeze is not taken as fresh.
 *
 * Concurrent calls share a single load, started once: those waiting for a call's load that fails get null, without
 * loading the feed again (only the cancellation of the call loading it makes another one load it); those waiting for a
 * refresh that fails look the feed up again, the stale value being too old to be served. The background loads run in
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
    private val freezes: InstanceFreezes = InstanceFreezes,
    private val load: suspend LoadScope.() -> T,
) {
    /**
     * Scope of a load: the [ttl] of the value it returns, [CachedFeed.ttl] unless the load changes it, and whether it
     * runs [inBackground] (a refresh or a [prefetch]), out of any call.
     */
    class LoadScope(var ttl: Duration, val inBackground: Boolean = false) {
        /**
         * Gives up a background load (e.g. a feed it would have to download, possibly frozen with a Lambda instance), without
         * a value: the stale value is kept, and a call without one loads the feed itself.
         */
        fun skip(): Nothing = throw SkippedLoad()
    }

    private class Loaded<T>(val value: T, val at: TimeMark, val ttl: Duration)

    /** What a background load is. */
    private enum class Kind { CALL, REFRESH, PREFETCH }

    /** What [get] does, decided under [lock]. */
    private sealed interface Lookup<out T> {
        /** [value], and [refresh] the load to start in the background, already in [loading]. */
        class Serve<T>(val value: T, val refresh: CompletableDeferred<T>?) : Lookup<T>

        data object Disabled : Lookup<Nothing>

        /** Waits for the load in progress, of [kind]. */
        class Wait<T>(val pending: CompletableDeferred<T>, val kind: Kind) : Lookup<T>

        /** Loads the feed, [pending] being already in [loading]. */
        class Load<T>(val pending: CompletableDeferred<T>) : Lookup<T>
    }

    /** A load that did not end within [timeout]: an error, unlike the cancellation of its caller. */
    private class FeedTimeoutException(timeout: Duration) : Exception("no answer within $timeout")

    /** A [LoadScope.skip]. */
    private class SkippedLoad : Exception("skipped")

    /** A background load that is not a failure (skipped, or possibly frozen): its waiting calls load the feed again. */
    private class NotLoaded(cause: Exception) : Exception(cause.message, cause)

    /** Name in the measures of the calls, e.g. `sncf-gtfs-rt-alerts` (one word in a log line). */
    private val slug = name.lowercase().replace(NOT_IN_SLUG, "-")

    /** Guards [loaded], [loading], [loadingKind], [disabledUntil] and [nextBackgroundLoad]. */
    private val lock = Any()
    private var loaded: Loaded<T>? = null
    private var loading: CompletableDeferred<T>? = null
    private var loadingKind = Kind.CALL
    private var disabledUntil: TimeMark? = null
    private var nextBackgroundLoad: TimeMark? = null

    suspend fun get(): T? =
        when (val lookup = lookup()) {
            is Lookup.Serve -> {
                recordCacheLookup(slug, hit = true)
                lookup.refresh?.let { startInBackground(it, Kind.REFRESH) }
                lookup.value
            }
            Lookup.Disabled -> null
            is Lookup.Wait -> await(lookup)
            is Lookup.Load -> {
                recordCacheLookup(slug, hit = false)
                try {
                    loadFor(lookup.pending, Kind.CALL)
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
     * first call waits for it rather than loading the feed itself, or gets it already loaded.
     */
    fun prefetch() {
        val pending =
            synchronized(lock) {
                if (loaded != null || loading != null || disabledUntil?.hasNotPassedNow() == true) return
                CompletableDeferred<T>().also {
                    loading = it
                    loadingKind = Kind.PREFETCH
                }
            }
        startInBackground(pending, Kind.PREFETCH)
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
                                loadingKind = Kind.REFRESH
                            }
                        } else {
                            null
                        }
                    Lookup.Serve(current.value, refresh)
                }
                disabledUntil?.hasNotPassedNow() == true -> Lookup.Disabled
                inProgress != null -> Lookup.Wait(inProgress, loadingKind)
                else ->
                    Lookup.Load(
                        CompletableDeferred<T>().also {
                            loading = it
                            loadingKind = Kind.CALL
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
        } catch (e: NotLoaded) {
            get()
        } catch (e: Exception) {
            // failed load, already reported by its loader: a refresh (not disabling the feed) is loaded again by its
            // waiting calls, a call's load (disabling it) or a prefetch (one timeout waited for already) is not
            if (lookup.kind == Kind.REFRESH) get() else null
        } finally {
            recordUpstream("$slug-wait", start.elapsedNow())
        }
    }

    /** Loads the feed in [backgroundScope]: a [Kind.REFRESH] of a stale value or a [Kind.PREFETCH]. */
    private fun startInBackground(
        pending: CompletableDeferred<T>,
        kind: Kind,
    ) {
        backgroundScope
            .launch {
                try {
                    loadFor(pending, kind)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NotLoaded) {
                    logger.debug { "$name not loaded in the background (${e.cause})" }
                } catch (e: Exception) {
                    logger.warn { "$name not loaded in the background ($e)" + if (kind == Kind.REFRESH) ": stale value kept" else "" }
                }
            }.invokeOnCompletion { cause ->
                // cancelled before it started: the load is released
                if (cause != null) release(pending, cause)
            }
    }

    /**
     * Loads the feed for [pending], the load in [loading]: its timeout is a [FeedTimeoutException], unlike the timeout of
     * a caller, which cancels it; a background load skipped or possibly frozen fails with [NotLoaded].
     */
    private suspend fun loadFor(
        pending: CompletableDeferred<T>,
        kind: Kind,
    ): T {
        val start = TimeSource.Monotonic.markNow()
        val startedAt = timeSource.markNow()
        val freezesAtStart = freezes.count
        try {
            val scope = LoadScope(ttl, inBackground = kind != Kind.CALL)
            val value =
                withTimeoutOrNull(timeout) { scope.load() } ?: throw FeedTimeoutException(timeout)
            synchronized(lock) {
                loaded = Loaded(value, startedAt, scope.ttl)
                if (loading === pending) loading = null
            }
            pending.complete(value)
            return value
        } catch (e: CancellationException) {
            release(pending, e)
            throw e
        } catch (e: Exception) {
            // a timeout fired well after its time, across a possible freeze: a timeout of a running instance fires on
            // time (each refresh runs across the response of the call that started it)
            val frozen =
                kind != Kind.CALL &&
                    e is FeedTimeoutException &&
                    freezes.count != freezesAtStart &&
                    startedAt.elapsedNow() > timeout * 3 / 2
            // not a failure: a background load possibly frozen, or skipped (a refresh delayed all the same, its
            // stale value kept rather than read again by each call)
            if (frozen || e is SkippedLoad) {
                val notLoaded = NotLoaded(e)
                release(pending, notLoaded, retryInBackground = kind == Kind.REFRESH && e is SkippedLoad)
                throw notLoaded
            }
            // a failed load delays the next one (a refresh) or disables the feed (a call's load), under the lock
            // releasing it: no call starts another before
            release(pending, e, retryInBackground = kind == Kind.REFRESH, disable = kind == Kind.CALL)
            throw e
        } catch (e: Throwable) {
            // an error (e.g. out of memory): the load released all the same, or the calls would wait for it forever
            release(pending, e, disable = kind == Kind.CALL)
            throw e
        } finally {
            // the whole load (download and parsing, unlike its request), in the measures of the call waiting for it
            if (kind == Kind.CALL) recordUpstream("$slug-load", start.elapsedNow())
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

/**
 * The points after which a Lambda instance may be frozen until its next invocation ([mayFreeze], called by the Lambda
 * after its init, an instance being initialized ahead of its first invocation, and after each response): a background
 * load running across one of them may have been frozen. Without a Lambda, never incremented.
 */
open class InstanceFreezes {
    @Volatile
    var count: Long = 0
        private set

    /** The instance may be frozen from now until it is invoked again. */
    fun mayFreeze() {
        count++
    }

    /** The instance of the process. */
    companion object Process : InstanceFreezes()
}

/** Characters replaced in the name of a feed in the measures. */
private val NOT_IN_SLUG = Regex("[^a-z0-9]+")

/** Background loads of the feeds, for the life of the process: a failure does not cancel the others. */
internal val FEED_REFRESH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("feed refresh"))
