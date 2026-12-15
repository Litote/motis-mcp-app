package org.litote.motis.mastodon

import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InMemoryBotStoreTest {
    /** A clock moved by the tests. */
    private class MovingClock(var now: Instant = Instant.parse("2026-12-16T10:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private val clock: MovingClock = MovingClock()
    private val store: InMemoryBotStore = InMemoryBotStore(clock)
    private val hour: Duration = Duration.ofHours(1)

    @Test
    fun `a key is claimed once until it expires or is released`() =
        runBlocking {
            assertTrue(store.claim("a", hour))
            assertFalse(store.claim("a", hour))
            store.release("a")
            assertTrue(store.claim("a", hour))
            clock.now = clock.now.plus(hour)
            assertTrue(store.claim("a", hour))
        }

    @Test
    fun `a key put exists until it expires`() =
        runBlocking {
            store.put("p", hour)
            assertTrue(store.exists("p"))
            clock.now = clock.now.plusSeconds(3599)
            assertTrue(store.exists("p"))
            clock.now = clock.now.plusSeconds(1)
            assertFalse(store.exists("p"))
        }

    @Test
    fun `a count starts again once expired`() =
        runBlocking {
            assertEquals(1, store.increment("n", hour))
            assertEquals(3, store.increment("n", hour, 2))
            assertEquals(2, store.increment("n", hour, -1))
            clock.now = clock.now.plus(hour)
            assertEquals(1, store.increment("n", hour))
        }

    @Test
    fun `the purge forgets the keys expired only`() =
        runBlocking {
            store.put("old", Duration.ofMinutes(1))
            store.put("new", hour)
            clock.now = clock.now.plus(Duration.ofMinutes(2))
            store.purge()
            assertTrue(store.claim("old", hour))
            assertTrue(store.exists("new"))
        }
}
