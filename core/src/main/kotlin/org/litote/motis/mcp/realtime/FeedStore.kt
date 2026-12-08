package org.litote.motis.mcp.realtime

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** An object written by the refresh of the feeds: its content, and when it was written. */
class StoredFeed(val bytes: ByteArray, val writtenAt: Instant)

/**
 * Objects kept by the refresh of the feeds between its runs (e.g. a scheduled function): the state of the trains written
 * (see [org.litote.motis.mcp.realtime.sncf.SncfTrainPublisher]).
 */
interface FeedStore {
    /** The object of [key], null when it was never written. */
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
