package org.litote.motis.mcp.cache

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}

/**
 * Second level of an in-memory cache ([org.litote.motis.mcp.TtlCache]): its values in the shared [cache] for [ttl], in
 * gzipped JSON by their [serializer], under the [key] of their key in memory, e.g. `geocode:v1:…` (a new version of the
 * format, a new key). [key] null: a value of the process only, e.g. a query with the position of a user; [share] false:
 * a value not written, e.g. the addresses found by a geocoding. The values are written in [writeScope], out of the call.
 */
internal class SharedTier<K, V>(
    private val cache: SharedCache,
    private val ttl: Duration,
    private val serializer: KSerializer<V>,
    private val key: (K) -> String?,
    private val share: (V) -> Boolean = { true },
    private val writeScope: CoroutineScope = SHARED_CACHE_WRITE_SCOPE,
) {
    /** Whether the value of [key] may be in the shared cache. */
    fun shares(key: K): Boolean = cache !== NoSharedCache && key(key) != null

    /** The value of [key] in the shared cache, null when missing or not readable (another format). */
    suspend fun read(key: K): V? {
        val sharedKey = key(key) ?: return null
        val bytes = cache.get(sharedKey) ?: return null
        return try {
            JSON.decodeFromString(serializer, GZIPInputStream(bytes.inputStream()).use { it.readBytes() }.decodeToString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Shared value of $sharedKey not readable: $e" }
            null
        }
    }

    /** Writes [value] of [key] in the background, when shared. */
    fun write(key: K, value: V) {
        val sharedKey = key(key) ?: return
        if (!share(value)) return
        writeScope.launch {
            try {
                val bytes =
                    ByteArrayOutputStream().also { out ->
                        GZIPOutputStream(out).use { it.write(JSON.encodeToString(serializer, value).encodeToByteArray()) }
                    }.toByteArray()
                cache.put(sharedKey, bytes, ttl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // a cache: the value is loaded again by the next miss
                logger.debug(e) { "Shared value of $sharedKey not written: $e" }
            }
        }
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
