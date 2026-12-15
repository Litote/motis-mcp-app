package org.litote.motis.mcp.cache

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration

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

/** Requests to the shared cache, ending out of the tool calls that stopped waiting for them. */
val SHARED_CACHE_SCOPE: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("shared cache"))
