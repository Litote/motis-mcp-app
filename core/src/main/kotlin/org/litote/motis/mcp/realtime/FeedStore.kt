package org.litote.motis.mcp.realtime

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** A feed written by the refresh of the feeds: its content, and when it was written (the age of its data). */
class StoredFeed(val bytes: ByteArray, val writtenAt: Instant)

/**
 * Feeds refreshed out of the tool calls (e.g. by a scheduled function), read by the tool calls: a read of about
 * 1 MB in the region rather than the download and the parsing of the feed of the operator.
 */
interface FeedStore {
    /** The feed of [key], null when it was never written. */
    suspend fun read(key: String): StoredFeed?

    suspend fun write(key: String, bytes: ByteArray)
}

/** A read of a [FeedStore] without an answer in time: an error, unlike the cancellation of its caller. */
class FeedStoreTimeoutException(timeout: Duration) : Exception("no answer within $timeout")

/** Feeds in memory, written now by the [clock]: tests, and a process without another store. */
class InMemoryFeedStore(private val clock: Clock = Clock.System) : FeedStore {
    private val feeds = ConcurrentHashMap<String, StoredFeed>()

    override suspend fun read(key: String): StoredFeed? = feeds[key]

    override suspend fun write(key: String, bytes: ByteArray) {
        feeds[key] = StoredFeed(bytes, clock.now())
    }

    fun put(key: String, feed: StoredFeed) {
        feeds[key] = feed
    }
}
