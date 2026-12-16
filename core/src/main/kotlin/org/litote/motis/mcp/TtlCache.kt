package org.litote.motis.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.litote.motis.mcp.cache.SharedTier
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * In-memory cache of the MOTIS responses that do not depend on real time, shared by the requests of a process (or
 * of a warm Lambda instance): values are kept [ttl], at most [maxSize] of them and at most [maxWeight] in total by their
 * [weight], e.g. points of shapes (the least recently used are evicted; a value heavier than [maxWeight] alone is not kept).
 *
 * Failures are not cached (the exception of [getOrPut] loader propagates), nor the values rejected by [keep].
 * Concurrent misses of a key share a single load, e.g. the lines of a station asked by several clients (5 MOTIS calls).
 *
 * With a [shared] tier, a miss reads the shared cache (see [ServerStores.sharedCache]) before loading the value, and a
 * value loaded is written to it by the call that loaded it, once the calls waiting for it got it, when [keep] keeps it.
 *
 * With a [name], the lookups are counted in the measures of the tool call ([CallStats]): a hit when the value is cached
 * or loaded by another call, a miss when this call loads it; those of the [shared] tier as `<name>-shared`.
 */
internal class TtlCache<K : Any, V : Any>(
    private val maxSize: Int,
    private val ttl: Duration,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val name: String? = null,
    private val maxWeight: Long = Long.MAX_VALUE,
    private val weight: (V) -> Long = { 0 },
    private val keep: (V) -> Boolean = { true },
    private val shared: SharedTier<K, V>? = null,
) {
    private class Entry<V>(val value: V, val expiry: TimeMark, val weight: Long)

    // access order: the first entry is the least recently used
    private val entries: LinkedHashMap<K, TtlCache.Entry<V>> = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    /** Sum of the weights of the [entries], guarded by them. */
    private var totalWeight: Long = 0L

    /** Total weight of the values kept. */
    internal val weightKept: Long get() = synchronized(entries) { totalWeight }

    private fun remove(key: K) {
        entries.remove(key)?.let { totalWeight -= it.weight }
    }

    /**
     * Keeps [value] under [key] for [ttl] at most (a value of the [shared] tier, as long as it is still kept there),
     * evicting the least recently used entries beyond [maxSize] or [maxWeight].
     */
    private fun put(key: K, value: V, maxTtl: Duration = ttl) {
        val valueWeight = weight(value)
        remove(key)
        if (valueWeight > maxWeight) return
        entries[key] = Entry(value, timeSource.markNow() + minOf(ttl, maxTtl), valueWeight)
        totalWeight += valueWeight
        val eldest = entries.entries.iterator()
        while (entries.size > maxSize || totalWeight > maxWeight) {
            totalWeight -= eldest.next().value.weight
            eldest.remove()
        }
    }

    /** The value of [key] in the [shared] tier, null without one. */
    private suspend fun readShared(key: K): SharedTier.Shared<V>? {
        val tier = shared?.takeIf { it.shares(key) } ?: return null
        return tier.read(key).also { value -> name?.let { recordCacheLookup("$it-shared", hit = value != null) } }
    }

    /** Loads in progress, guarded by [entries]. */
    private val loads: MutableMap<K, CompletableDeferred<V>> = mutableMapOf()

    /**
     * The value of [key], else loaded by [load] and kept: [ttlOf] the value, when given, keeps it less than [ttl], e.g. a
     * result whose freshness depends on what it holds (the time zone of its place); not called for a value not kept ([keep]).
     */
    suspend fun getOrPut(key: K, ttlOf: ((V) -> Duration)? = null, load: suspend () -> V): V {
        val cached: V?
        val pending: CompletableDeferred<V>?
        val loader: Boolean
        synchronized(entries) {
            val entry = entries[key]
            if (entry != null && entry.expiry.hasNotPassedNow()) {
                cached = entry.value
                pending = null
                loader = false
            } else {
                if (entry != null) remove(key)
                cached = null
                val inProgress = loads[key]
                pending = inProgress ?: CompletableDeferred<V>().also { loads[key] = it }
                loader = inProgress == null
            }
        }
        name?.let { recordCacheLookup(it, hit = !loader) }
        if (cached != null) return cached
        checkNotNull(pending)
        if (!loader) {
            return try {
                pending.await()
            } catch (e: CancellationException) {
                // the loader was cancelled, not this caller: it loads the value itself
                currentCoroutineContext().ensureActive()
                getOrPut(key, ttlOf, load)
            }
        }
        return loadFor(key, pending, ttlOf, load)
    }

    /** Loads the value of [key] for the calls waiting for [pending]: from the [shared] tier, else by [load]. */
    private suspend fun loadFor(key: K, pending: CompletableDeferred<V>, ttlOf: ((V) -> Duration)?, load: suspend () -> V): V {
        val fromShared: SharedTier.Shared<V>?
        val value: V
        val valueTtl: Duration?
        try {
            fromShared = readShared(key)
            value = fromShared?.value ?: load()
            // only for a value kept: [ttlOf] may not read another one (the error of a tool, without the data of its result)
            valueTtl = if (keep(value)) ttlOf?.invoke(value) else null
            synchronized(entries) {
                // a value of the shared tier kept in memory no longer than there (e.g. until the next data import)
                if (keep(value)) put(key, value, minOf(fromShared?.ttl ?: shared?.ttl() ?: ttl, valueTtl ?: ttl))
                loads.remove(key)
            }
            pending.complete(value)
        } catch (e: Throwable) {
            synchronized(entries) { if (loads[key] === pending) loads.remove(key) }
            pending.completeExceptionally(e)
            throw e
        }
        // after the calls waiting for it got the value, by this call (not in the background: see SharedTier)
        if (fromShared == null && keep(value)) shared?.write(key, value, valueTtl)
        return value
    }
}
