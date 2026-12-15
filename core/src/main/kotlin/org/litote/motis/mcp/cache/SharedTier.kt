package org.litote.motis.mcp.cache

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.litote.motis.mcp.recordUpstream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Second level of an in-memory cache ([org.litote.motis.mcp.TtlCache]): its values in the shared [cache] for [ttl] (from
 * now, e.g. until the next switch of the server to newly imported data, see [DataUpdate]), in
 * gzipped JSON by their [serializer], under the [key] of their key in memory, e.g. `geocode:v1:…` (a new version of the
 * format, a new key). [key] null: a value of the process only, e.g. a query with the position of a user; [share] false:
 * a value not written, e.g. the addresses found by a geocoding. The values are written by the call that loaded them,
 * within [writeTimeout]: on a Lambda, a write in the background could be frozen with the instance after its response, and
 * lost.
 */
internal class SharedTier<K, V>(
    private val cache: SharedCache,
    private val ttl: () -> Duration,
    private val serializer: KSerializer<V>,
    private val key: (K) -> String?,
    private val share: (V) -> Boolean = { true },
    private val writeTimeout: Duration = WRITE_TIMEOUT,
) {
    /** Whether the value of [key] may be in the shared cache. */
    fun shares(key: K): Boolean = cache !== NoSharedCache && key(key) != null

    /** How long a value loaded now is kept in the shared cache: not longer in memory. */
    fun ttl(): Duration = ttl.invoke()

    /** A value read from the shared cache, and how long it is still to be kept there. */
    class Shared<V>(val value: V, val ttl: Duration)

    /** The value of [key] in the shared cache, null when missing or not readable (another format). */
    suspend fun read(key: K): Shared<V>? {
        val sharedKey = key(key) ?: return null
        return try {
            // a failure of the shared cache is a miss: the data source is called instead
            val start = TimeSource.Monotonic.markNow()
            val stored = cache.get(sharedKey).also { recordUpstream("shared-read", start.elapsedNow()) } ?: return null
            val json = GZIPInputStream(stored.bytes.inputStream()).use { it.readBytes() }.decodeToString()
            Shared(JSON.decodeFromString(serializer, json), stored.ttl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Shared value of $sharedKey not readable: $e" }
            null
        }
    }

    /**
     * Writes [value] of [key] for [valueTtl] when given, else [ttl], when shared: a failure, or no answer within
     * [writeTimeout], is ignored.
     */
    suspend fun write(key: K, value: V, valueTtl: Duration? = null) {
        if (cache === NoSharedCache) return
        val sharedKey = key(key) ?: return
        if (!share(value)) return
        try {
            val bytes =
                ByteArrayOutputStream().also { out ->
                    GZIPOutputStream(out).use { it.write(JSON.encodeToString(serializer, value).encodeToByteArray()) }
                }.toByteArray()
            val start = TimeSource.Monotonic.markNow()
            withTimeoutOrNull(writeTimeout) { cache.put(sharedKey, bytes, valueTtl?.let { minOf(it, ttl()) } ?: ttl()) }
            recordUpstream("shared-write", start.elapsedNow())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // a cache: the value is loaded again by the next miss
            logger.debug(e) { "Shared value of $sharedKey not written: $e" }
        }
    }

    private companion object {
        val JSON: Json = Json { ignoreUnknownKeys = true }

        /** Bound of a write, in the region: about 10 ms when warm. */
        val WRITE_TIMEOUT: Duration = 300.milliseconds
    }
}
