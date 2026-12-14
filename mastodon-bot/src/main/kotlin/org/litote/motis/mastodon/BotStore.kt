package org.litote.motis.mastodon

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * What the bot keeps between two calls: the notifications already taken (by a push or by the sweep, so that a mention
 * is answered once), the requests of each account in the current hour and the images of the bot in the current window.
 */
interface BotStore {
    /** Takes [key] for [ttl]: false when it was already taken. */
    suspend fun claim(key: String, ttl: Duration): Boolean

    /** Gives [key] back, e.g. after a failure, so that it is tried again. */
    suspend fun release(key: String)

    /** Adds [delta] uses of [key] (kept [ttl]), one by default, and returns the count. */
    suspend fun increment(key: String, ttl: Duration, delta: Long = 1): Long
}

/** A [BotStore] in memory: tests, and a single process (the server in Docker). Expiry is not enforced. */
class InMemoryBotStore : BotStore {
    private val claims = ConcurrentHashMap.newKeySet<String>()
    private val counts = ConcurrentHashMap<String, Long>()

    override suspend fun claim(key: String, ttl: Duration): Boolean = claims.add(key)

    override suspend fun release(key: String) {
        claims.remove(key)
    }

    override suspend fun increment(key: String, ttl: Duration, delta: Long): Long = counts.merge(key, delta, Long::plus) ?: delta
}
