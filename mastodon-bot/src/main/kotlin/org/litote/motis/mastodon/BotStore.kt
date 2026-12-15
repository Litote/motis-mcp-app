package org.litote.motis.mastodon

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What the bot keeps between two calls: the notifications already taken (by a push or by the sweep, so that a mention
 * is answered once), the requests of each account in the current hour, the images of the bot in the current window, and
 * the accounts that asked replies without images.
 */
interface BotStore {
    /** Takes [key] for [ttl]: false when it was already taken. */
    suspend fun claim(key: String, ttl: Duration): Boolean

    /** True when [key] is taken (see [claim], [put]) and not expired. */
    suspend fun exists(key: String): Boolean

    /** Takes [key] for [ttl], taken already or not. */
    suspend fun put(key: String, ttl: Duration)

    /** Gives [key] back, e.g. after a failure, so that it is tried again. */
    suspend fun release(key: String)

    /** Adds [delta] uses of [key] (kept [ttl]), one by default, and returns the count. */
    suspend fun increment(key: String, ttl: Duration, delta: Long = 1): Long
}

/**
 * A [BotStore] in memory, for a single process (the server in Docker) and the tests: lost when the process stops. A key
 * expired is as absent; [purge] forgets them, for a process running long.
 */
class InMemoryBotStore(private val clock: Clock = Clock.systemUTC()) : BotStore {
    /** A key: its count ([increment]), and when it expires. */
    private class Entry(val count: Long, val expiresAt: Instant)

    private val entries: ConcurrentHashMap<String, Entry> = ConcurrentHashMap()

    private fun live(entry: Entry?): Entry? = entry?.takeIf { it.expiresAt.isAfter(clock.instant()) }

    override suspend fun claim(key: String, ttl: Duration): Boolean {
        var claimed = false
        entries.compute(key) { _, entry ->
            live(entry) ?: Entry(0, clock.instant().plus(ttl)).also { claimed = true }
        }
        return claimed
    }

    override suspend fun exists(key: String): Boolean = live(entries[key]) != null

    override suspend fun put(key: String, ttl: Duration) {
        entries[key] = Entry(0, clock.instant().plus(ttl))
    }

    override suspend fun release(key: String) {
        entries.remove(key)
    }

    override suspend fun increment(key: String, ttl: Duration, delta: Long): Long =
        checkNotNull(entries.compute(key) { _, entry -> Entry((live(entry)?.count ?: 0) + delta, clock.instant().plus(ttl)) }).count

    /** Forgets the keys expired. */
    fun purge() {
        val now = clock.instant()
        entries.entries.removeIf { !it.value.expiresAt.isAfter(now) }
    }
}
