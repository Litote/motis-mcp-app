package org.litote.motis.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import org.litote.motis.mcp.cache.InMemorySharedCache
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cache.SharedTier
import org.litote.motis.mcp.cache.SharedValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class TtlCacheTest {
    private val time: TestTimeSource = TestTimeSource()
    private var loads: Int = 0

    private suspend fun TtlCache<String, String>.get(key: String): String = getOrPut(key) { "$key${++loads}" }

    private val shared: InMemorySharedCache = InMemorySharedCache()

    /** Lifetime of the values written to [shared]. */
    private var sharedTtl: Duration = 7.days

    /** A cache of an instance, its second level in [shared]: keys starting with `private` not shared, values with `x` not written. */
    private fun sharedCache(cache: SharedCache = shared) =
        TtlCache<String, String>(
            maxSize = 10,
            ttl = 5.minutes,
            time,
            shared =
                SharedTier(
                    cache,
                    ttl = { sharedTtl },
                    String.serializer(),
                    key = { key -> key.takeUnless { it.startsWith("private") }?.let { "test:$it" } },
                    share = { !it.contains("x") },
                ),
        )

    @Test
    fun `a value loaded by an instance is read from the shared cache by another one`() =
        runBlocking {
            assertEquals("a1", sharedCache().get("a"))

            assertEquals("a1", sharedCache().get("a"))
            assertEquals(1, loads)
        }

    @Test
    fun `a value read from the shared cache is kept in memory no longer than there`() =
        runBlocking {
            val ending =
                object : SharedCache {
                    override suspend fun get(key: String): SharedValue? = shared.get(key)?.let { SharedValue(it.bytes, 1.minutes) }

                    override suspend fun put(key: String, value: ByteArray, ttl: Duration) = shared.put(key, value, ttl)
                }
            sharedCache().get("a")
            val cache = sharedCache(ending)

            assertEquals("a1", cache.get("a"))
            time += 1.minutes
            // expired in memory after a minute (not 5), read again from the shared cache
            assertEquals("a1", cache.get("a"))
            assertEquals(1, loads)
            assertEquals(listOf("test:a"), shared.writes)
        }

    @Test
    fun `a value loaded is kept in memory no longer than in the shared cache`() =
        runBlocking {
            // e.g. the next data import of the server in a minute
            sharedTtl = 1.minutes
            val cache = sharedCache()

            assertEquals("a1", cache.get("a"))
            time += 1.minutes
            assertEquals("a1", cache.get("a"))
            assertEquals(listOf("test:a"), shared.writes)
        }

    @Test
    fun `a key not shared is neither read nor written`() =
        runBlocking {
            sharedCache().get("private")

            assertEquals("private2", sharedCache().get("private"))
            assertEquals(emptyList(), shared.writes)
        }

    @Test
    fun `a value not shared is not written`() =
        runBlocking {
            sharedCache().get("x")

            assertEquals("x2", sharedCache().get("x"))
            assertEquals(emptyList(), shared.writes)
        }

    @Test
    fun `a shared value not readable is loaded again`() =
        runBlocking {
            shared.put("test:a", "not gzip".encodeToByteArray(), 1.days)

            assertEquals("a1", sharedCache().get("a"))
        }

    @Test
    fun `the calls waiting for a value do not wait for its write to the shared cache`() =
        runBlocking {
            val writing = CompletableDeferred<Unit>()
            val slow =
                object : SharedCache {
                    override suspend fun get(key: String): SharedValue? = null

                    override suspend fun put(key: String, value: ByteArray, ttl: Duration) {
                        writing.complete(Unit)
                        awaitCancellation()
                    }
                }
            val cache = sharedCache(slow)
            val loaded = CompletableDeferred<Unit>()

            val first = async { cache.getOrPut("a") { loaded.await(); "a1" } }
            yield()
            val second = async { cache.getOrPut("a") { "a2" } }
            yield()
            loaded.complete(Unit)
            writing.await()

            assertTrue(second.isCompleted)
            assertEquals("a1", second.await())
            assertEquals("a1", first.await())
        }

    @Test
    fun `a shared cache failing is a miss`() =
        runBlocking {
            val failing =
                object : SharedCache {
                    override suspend fun get(key: String): SharedValue? = error("unavailable")

                    override suspend fun put(key: String, value: ByteArray, ttl: Duration) = error("unavailable")
                }

            assertEquals("a1", sharedCache(failing).get("a"))
            assertEquals("a2", sharedCache(failing).get("a"))
        }

    @Test
    fun `values are kept until they expire`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time)

            assertEquals("a1", cache.get("a"))
            time += 4.minutes
            assertEquals("a1", cache.get("a"))
            time += 1.minutes
            assertEquals("a2", cache.get("a"))
        }

    @Test
    fun `the least recently used values are evicted beyond the max weight`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time, maxWeight = 5, weight = { it.length.toLong() })

            cache.get("a") // a1: 2
            cache.get("b") // b2: 2
            cache.get("a")
            assertEquals(4, cache.weightKept)
            cache.get("c") // c3: 2, b2 evicted
            assertEquals(4, cache.weightKept)
            assertEquals("a1", cache.get("a"))
            assertEquals("c3", cache.get("c"))
            assertEquals("b4", cache.get("b"))
        }

    @Test
    fun `a value heavier than the max weight is not kept`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time, maxWeight = 3, weight = { it.length.toLong() })

            cache.get("a")
            assertEquals("long2", cache.getOrPut("long") { "long${++loads}" })
            assertEquals("a1", cache.get("a"))
            assertEquals("long3", cache.getOrPut("long") { "long${++loads}" })
            assertEquals(2, cache.weightKept)
        }

    @Test
    fun `an expired value no longer weighs`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time, maxWeight = 5, weight = { it.length.toLong() })

            cache.get("a")
            time += 5.minutes
            assertEquals("a2", cache.get("a"))
            assertEquals(2, cache.weightKept)
        }

    @Test
    fun `the least recently used value is evicted`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 2, ttl = 5.minutes, time)

            cache.get("a")
            cache.get("b")
            cache.get("a")
            cache.get("c")

            assertEquals("a1", cache.get("a"))
            assertEquals("b4", cache.get("b"))
        }

    @Test
    fun `failures are not cached`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time)

            assertFailsWith<MotisToolException> { cache.getOrPut("a") { throw MotisToolException("down") } }
            assertEquals("a1", cache.get("a"))
        }

    @Test
    fun `concurrent misses share a single load`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time)
            val gate = CompletableDeferred<Unit>()

            val values =
                List(3) {
                    async {
                        cache.getOrPut("a") {
                            gate.await()
                            "a${++loads}"
                        }
                    }
                }
            yield()
            gate.complete(Unit)

            assertEquals(listOf("a1", "a1", "a1"), values.awaitAll())
            assertEquals(1, loads)
        }

    @Test
    fun `a cancelled load is retried by the other callers`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time)
            val started = CompletableDeferred<Unit>()

            val first = async { cache.getOrPut("a") { started.complete(Unit); CompletableDeferred<String>().await() } }
            started.await()
            val second = async { cache.get("a") }
            yield()
            first.cancel()

            assertEquals("a1", second.await())
        }

    @Test
    fun `a value is kept the time given for it, shorter than the one of the cache, also in the shared cache`() =
        runBlocking {
            val cache = sharedCache()
            // a value of a minute (not shared): loaded again after it, not before
            assertEquals("private1", cache.getOrPut("private", ttlOf = { 1.minutes }) { "private${++loads}" })
            time += 59.seconds
            assertEquals("private1", cache.getOrPut("private", ttlOf = { 1.minutes }) { "private${++loads}" })
            time += 2.seconds
            assertEquals("private2", cache.getOrPut("private", ttlOf = { 1.minutes }) { "private${++loads}" })
            // written to the shared cache for its time, or for the one of the shared cache when longer
            cache.getOrPut("a", ttlOf = { 1.minutes }) { "a" }
            cache.getOrPut("b", ttlOf = { 30.days }) { "b" }
            assertEquals(1.minutes, shared.ttls["test:a"])
            assertEquals(sharedTtl, shared.ttls["test:b"])
            // a time longer than the one of the cache: the one of the cache in memory
            assertEquals("private3", cache.getOrPut("private-long", ttlOf = { 1.days }) { "private${++loads}" })
            time += 5.minutes
            assertEquals("private4", cache.getOrPut("private-long", ttlOf = { 1.days }) { "private${++loads}" })
        }

    @Test
    fun `the time of a value not kept is not asked`() =
        runBlocking {
            val cache = TtlCache<String, String>(maxSize = 10, ttl = 5.minutes, time, keep = { !it.startsWith("error") })
            // the time of an error result cannot be read from it (no data): not asked, and the error returned
            val ttlOf = { value: String -> if (value.startsWith("error")) throw IllegalStateException("no data in $value") else 1.minutes }

            assertEquals("error1", cache.getOrPut("a", ttlOf) { "error${++loads}" })
            assertEquals("error2", cache.getOrPut("a", ttlOf) { "error${++loads}" })
        }
}
