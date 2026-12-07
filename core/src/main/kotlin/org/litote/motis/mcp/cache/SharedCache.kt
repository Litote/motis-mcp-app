package org.litote.motis.mcp.cache

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** A value of a [SharedCache], and how long it is still to be kept: an in-memory copy is not kept longer. */
class SharedValue(val bytes: ByteArray, val ttl: Duration)

/**
 * Responses of the data sources shared by the processes (e.g. by the Lambda instances, see
 * [org.litote.motis.mcp.ServerStores]): the second level of the in-memory caches ([org.litote.motis.mcp.TtlCache]),
 * read after their miss. A cold instance gets there what another one loaded. Its reads and writes never fail: a failure, or an answer too slow, is a miss.
 */
interface SharedCache {
    /** The value of [key], null when missing, expired or not read in time. */
    suspend fun get(key: String): SharedValue?

    /** Keeps [value] under [key] for [ttl]. */
    suspend fun put(key: String, value: ByteArray, ttl: Duration)

    /**
     * Opens its connection, e.g. when a Lambda instance starts: the first read of a new client (DNS, TLS) would be slower
     * than the bound of a read, a miss.
     */
    suspend fun warmUp() = Unit
}

/** No shared cache: the in-memory caches only. */
object NoSharedCache : SharedCache {
    override suspend fun get(key: String): SharedValue? = null

    override suspend fun put(key: String, value: ByteArray, ttl: Duration) = Unit
}

/** Shared cache of the process: tests, and a process without another one. */
class InMemorySharedCache(private val clock: Clock = Clock.System) : SharedCache {
    private class Entry(val value: ByteArray, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<String, Entry>()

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

/** Requests to the shared cache, ending out of the tool calls that stopped waiting for them. */
val SHARED_CACHE_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("shared cache"))
