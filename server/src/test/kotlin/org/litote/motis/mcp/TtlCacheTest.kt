package org.litote.motis.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import org.litote.motis.mcp.cache.InMemorySharedCache
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cache.SharedTier
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class TtlCacheTest {
    private val time = TestTimeSource()
    private var loads = 0

    private suspend fun TtlCache<String, String>.get(key: String): String = getOrPut(key) { "$key${++loads}" }

    private val writes = CoroutineScope(SupervisorJob())

    @AfterTest
    fun cancelWrites() = writes.cancel()

    private suspend fun awaitWrites() = writes.coroutineContext.job.children.toList().joinAll()

    private val shared = InMemorySharedCache()

    /** A cache of an instance, its second level in [shared]: keys starting with `private` not shared, values with `x` not written. */
    private fun sharedCache(cache: SharedCache = shared) =
        TtlCache<String, String>(
            maxSize = 10,
            ttl = 5.minutes,
            time,
            shared =
                SharedTier(
                    cache,
                    ttl = 7.days,
                    String.serializer(),
                    key = { key -> key.takeUnless { it.startsWith("private") }?.let { "test:$it" } },
                    share = { !it.contains("x") },
                    writeScope = writes,
                ),
        )

    @Test
    fun `a value loaded by an instance is read from the shared cache by another one`() =
        runBlocking {
            assertEquals("a1", sharedCache().get("a"))
            awaitWrites()

            assertEquals("a1", sharedCache().get("a"))
            assertEquals(1, loads)
        }

    @Test
    fun `a key not shared is neither read nor written`() =
        runBlocking {
            sharedCache().get("private")
            awaitWrites()

            assertEquals("private2", sharedCache().get("private"))
            assertEquals(emptyList(), shared.writes)
        }

    @Test
    fun `a value not shared is not written`() =
        runBlocking {
            sharedCache().get("x")
            awaitWrites()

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
    fun `a shared cache failing is a miss`() =
        runBlocking {
            val failing =
                object : SharedCache {
                    override suspend fun get(key: String): ByteArray? = null

                    override suspend fun put(key: String, value: ByteArray, ttl: Duration) = error("unavailable")
                }

            assertEquals("a1", sharedCache(failing).get("a"))
            awaitWrites()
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
}
