package org.litote.motis.mastodon

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * What the bot keeps between two calls: the notifications already taken (by a push or by the sweep, so that a mention
 * is answered once), the last mention seen by the sweep, and the requests of each account in the current hour.
 */
interface BotStore {
    /** Takes [key] for [ttl]: false when it was already taken. */
    suspend fun claim(key: String, ttl: Duration): Boolean

    /** Gives [key] back, e.g. after a failure, so that it is tried again. */
    suspend fun release(key: String)

    /** Counts one more use of [key] (kept [ttl]) and returns the count. */
    suspend fun increment(key: String, ttl: Duration): Long

    suspend fun get(key: String): String?

    suspend fun put(key: String, value: String)
}

/** A [BotStore] in memory: tests, and a single process (the server in Docker). Expiry is not enforced. */
class InMemoryBotStore : BotStore {
    private val claims = ConcurrentHashMap.newKeySet<String>()
    private val counts = ConcurrentHashMap<String, Long>()
    private val values = ConcurrentHashMap<String, String>()

    override suspend fun claim(key: String, ttl: Duration): Boolean = claims.add(key)

    override suspend fun release(key: String) {
        claims.remove(key)
    }

    override suspend fun increment(key: String, ttl: Duration): Long = counts.merge(key, 1L, Long::plus) ?: 1L

    override suspend fun get(key: String): String? = values[key]

    override suspend fun put(key: String, value: String) {
        values[key] = value
    }
}
