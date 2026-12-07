package org.litote.motis.mcp.realtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class CachedFeedTest {
    private val time = TestTimeSource()
    private val loads = AtomicInteger()
    private val refreshes = CoroutineScope(SupervisorJob())

    @AfterTest
    fun cancelRefreshes() = refreshes.cancel()

    private fun feed(
        timeout: Duration = 5.seconds,
        load: suspend (Int) -> Int,
    ) = CachedFeed("test", ttl = 1.minutes, timeout = timeout, time, staleFor = 1.minutes, backgroundScope = refreshes) {
        load(loads.incrementAndGet())
    }

    private suspend fun awaitRefreshes() = refreshes.coroutineContext.job.children.toList().joinAll()

    @Test
    fun `a prefetch loads the feed in the background, served to the calls without loading it again`() =
        runBlocking {
            val feed = feed { 42 }

            feed.prefetch()
            feed.prefetch()
            awaitRefreshes()

            assertEquals(42, feed.get())
            assertEquals(1, loads.get())
            // loaded already: no other load
            feed.prefetch()
            awaitRefreshes()
            assertEquals(1, loads.get())
        }

    @Test
    fun `a call during a prefetch waits for it`() =
        runBlocking {
            val feed = feed { delay(200); 42 }

            feed.prefetch()

            assertEquals(42, feed.get())
            assertEquals(1, loads.get())
        }

    @Test
    fun `a failed prefetch does not disable the feed`() =
        runBlocking {
            val feed = feed { if (it == 1) error("unavailable") else 42 }

            feed.prefetch()
            awaitRefreshes()

            assertEquals(42, feed.get())
            assertEquals(2, loads.get())
        }

    @Test
    fun `the calls waiting for a load that times out get null, without loading the feed again`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) { awaitCancellation() }

            val results = (1..4).map { async(Dispatchers.Default) { feed.get() } }.awaitAll()

            assertEquals(listOf(null, null, null, null), results)
            assertEquals(1, loads.get())
            // disabled after the timeout
            assertEquals(null, feed.get())
            assertEquals(1, loads.get())
        }

    @Test
    fun `the concurrent calls on a stale feed start a single background load, kept when it times out`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) { if (it == 1) 1 else awaitCancellation() }
            feed.get()
            time += 1.minutes

            val results = (1..8).map { async(Dispatchers.Default) { feed.get() } }.awaitAll()
            awaitRefreshes()

            assertEquals(List(8) { 1 }, results)
            assertEquals(2, loads.get())
            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(2, loads.get())
        }

    @Test
    fun `a call waiting for a load whose call is cancelled loads the feed itself`() =
        runBlocking {
            val feed = feed { if (it == 1) awaitCancellation() else 42 }

            val first = launch(Dispatchers.Default) { feed.get() }
            while (loads.get() == 0) delay(10)
            val second = async(Dispatchers.Default) { feed.get() }
            delay(100)
            first.cancel()

            assertEquals(42, second.await())
            assertEquals(2, loads.get())
        }

    @Test
    fun `a call waiting for a background load that fails, its stale value too old, loads the feed itself`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) { if (it == 2) awaitCancellation() else it }
            feed.get()
            time += 1.minutes
            // served stale, the background load started
            assertEquals(1, feed.get())
            while (loads.get() < 2) delay(10)
            time += 1.minutes

            assertEquals(3, feed.get())
            assertEquals(3, loads.get())
        }

    @Test
    fun `the timeout of a caller cancels its load without disabling the feed`() =
        runBlocking {
            val feed = feed { if (it == 1) awaitCancellation() else 42 }

            assertEquals(null, withTimeoutOrNull(100.milliseconds) { feed.get() })

            assertEquals(42, feed.get())
            assertEquals(2, loads.get())
        }
}
