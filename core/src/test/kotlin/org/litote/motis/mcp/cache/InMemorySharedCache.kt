package org.litote.motis.mcp.cache

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Shared cache in memory: it keeps every key written ([writes], [ttls]) and never evicts the expired
 * values. A process without a shared cache uses [NoSharedCache].
 */
class InMemorySharedCache(private val clock: Clock = Clock.System) : SharedCache {
    private class Entry(val value: ByteArray, val expiresAt: Instant)

    private val entries: ConcurrentHashMap<String, InMemorySharedCache.Entry> = ConcurrentHashMap<String, Entry>()

    /** Keys written, in order: tests. */
    val writes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Lifetime of the values written, by key: tests. */
    val ttls: MutableMap<String, Duration> = ConcurrentHashMap()

    override suspend fun get(key: String): SharedValue? =
        entries[key]?.let { entry -> (entry.expiresAt - clock.now()).takeIf { it.isPositive() }?.let { SharedValue(entry.value, it) } }

    override suspend fun put(key: String, value: ByteArray, ttl: Duration) {
        writes += key
        ttls[key] = ttl
        entries[key] = Entry(value, clock.now() + ttl)
    }
}
