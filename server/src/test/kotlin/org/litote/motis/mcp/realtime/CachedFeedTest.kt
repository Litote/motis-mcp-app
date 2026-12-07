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
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class CachedFeedTest {
    private val time = TestTimeSource()
    private val loads = AtomicInteger()
    private val refreshes = CoroutineScope(SupervisorJob())
    private val freezes = InstanceFreezes()

    @AfterTest
    fun cancelRefreshes() = refreshes.cancel()

    private fun feed(
        timeout: Duration = 5.seconds,
        load: suspend (Int) -> Int,
    ) = CachedFeed("test", ttl = 1.minutes, timeout = timeout, time, staleFor = 1.minutes, backgroundScope = refreshes, freezes = freezes) {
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
    fun `a prefetch that times out is not waited for twice, without disabling the feed`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) { if (it == 1) awaitCancellation() else 42 }

            feed.prefetch()

            // the call waiting for it: no second timeout
            assertEquals(null, feed.get())
            assertEquals(1, loads.get())
            // the next one loads it
            assertEquals(42, feed.get())
        }

    @Test
    fun `a prefetch frozen with a Lambda instance is loaded again by the call waiting for it`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) {
                if (it == 1) {
                    // frozen after the init: the timeout fires long after its time
                    freezes.mayFreeze()
                    time += 1.seconds
                    awaitCancellation()
                } else {
                    42
                }
            }

            feed.prefetch()

            assertEquals(42, feed.get())
            assertEquals(2, loads.get())
        }

    @Test
    fun `a skipped prefetch leaves the load to the call waiting for it`() =
        runBlocking {
            val feed =
                CachedFeed("test", ttl = 1.minutes, timeout = 5.seconds, time, backgroundScope = refreshes) {
                    if (inBackground) {
                        delay(100)
                        skip()
                    }
                    loads.incrementAndGet()
                }

            feed.prefetch()

            assertEquals(1, feed.get())
            assertEquals(1, loads.get())
        }

    @Test
    fun `a skipped refresh keeps the stale value until the retry delay`() =
        runBlocking {
            val feed =
                CachedFeed("test", ttl = 1.minutes, timeout = 5.seconds, time, staleFor = 1.minutes, backgroundScope = refreshes) {
                    if (inBackground) skip()
                    loads.incrementAndGet()
                }
            feed.get()
            time += 1.minutes

            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(1, feed.get())
            assertEquals(1, loads.get())
            // too old to be served: loaded by the call
            time += 1.minutes
            assertEquals(2, feed.get())
        }

    @Test
    fun `a background refresh that fails is started again after the retry delay, frozen by the next call`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) {
                when (it) {
                    1 -> 1
                    2 -> error("unavailable")
                    3 -> {
                        // frozen after a response of the Lambda instance: the timeout fires long after its time
                        freezes.mayFreeze()
                        time += 1.seconds
                        awaitCancellation()
                    }
                    else -> it
                }
            }
            feed.get()
            time += 1.minutes

            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(2, loads.get())
            // failed: not before 30 s
            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(2, loads.get())
            time += 30.seconds
            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(3, loads.get())
            // frozen: started again by the next call
            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(4, loads.get())
            assertEquals(4, feed.get())
        }

    @Test
    fun `a refresh timing out on time across a response is a failure, delayed`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) {
                if (it == 1) {
                    1
                } else {
                    // the response of the call that started it, the instance running
                    freezes.mayFreeze()
                    awaitCancellation()
                }
            }
            feed.get()
            time += 1.minutes

            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(1, feed.get())
            awaitRefreshes()
            assertEquals(2, loads.get())
        }

    @Test
    fun `a call's load failing with an error is released, the feed disabled`() =
        runBlocking {
            val feed = feed { if (it == 1) throw StackOverflowError() else 42 }

            assertFailsWith<StackOverflowError> { feed.get() }
            assertEquals(null, feed.get())
            time += 5.minutes
            assertEquals(42, feed.get())
        }

    @Test
    fun `a call's load that times out disables the feed, even after a response of the Lambda instance`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) {
                freezes.mayFreeze()
                awaitCancellation()
            }

            assertEquals(null, feed.get())
            assertEquals(null, feed.get())
            assertEquals(1, loads.get())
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
    fun `the concurrent calls on a stale feed start a single background load, the stale value kept when it times out`() =
        runBlocking {
            val feed = feed(timeout = 300.milliseconds) { if (it == 1) 1 else awaitCancellation() }
            feed.get()
            time += 1.minutes

            val results = (1..8).map { async(Dispatchers.Default) { feed.get() } }.awaitAll()
            awaitRefreshes()

            assertEquals(List(8) { 1 }, results)
            assertEquals(2, loads.get())
            // not loaded again before the retry delay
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
