@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.litote.motis.mcp.realtime.FeedEntity
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.GtfsAlert
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/** The first 8 bytes of the SHA-256 of [bytes]. */
internal fun hashOf(bytes: ByteArray): Long = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes)).long

/** The [attribute] of the item [key] of a [SncfTrainStore], e.g. the trip updates (`tu`) of the train `train#6201`. */
data class SncfTrainAttribute(val key: String, val attribute: String)

/** A write of a [SncfTrainStore]: the attributes [failed], to write again, the capacity [units] consumed, an [error]. */
class SncfTrainWrite(val failed: Set<SncfTrainAttribute> = emptySet(), val units: Double = 0.0, val error: String? = null)

/**
 * The real time of the SNCF train by train, written by the refresh of the feeds (see [SncfTrainPublisher]), so that a
 * tool call reads its trains rather than a whole feed: items keyed by train number, each feed in an attribute of its own
 * (see [SncfTrainItems]), and an item `meta` with the time of each feed.
 */
interface SncfTrainStore {
    /**
     * Sets the attributes of [set], kept until [expiresAt], and removes those of [removed], each one alone: never fails,
     * the attributes not written being returned.
     */
    suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite

    /**
     * Sets the time of the feed in [attribute] of the item `meta`, once all its trains are written, unless a later one is
     * there already (two refreshes of a feed overlapping): it never goes back. Fails when not written.
     */
    suspend fun writeFeedTime(attribute: String, time: Instant)
}

/** Trains in memory: tests. */
class InMemorySncfTrainStore : SncfTrainStore {
    val attributes = ConcurrentHashMap<SncfTrainAttribute, ByteArray>()
    val feedTimes = ConcurrentHashMap<String, Instant>()

    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
        attributes.putAll(set)
        removed.forEach(attributes::remove)
        return SncfTrainWrite(units = (set.size + removed.size).toDouble())
    }

    override suspend fun writeFeedTime(attribute: String, time: Instant) {
        feedTimes.merge(attribute, time, ::maxOf)
    }
}

/**
 * The attributes of the trains of each feed, by train number (the key of [TrainIndex], [TrackIndex] and
 * [SncfAlertIndex]): the same content gives the same bytes, a train not changed is not written again.
 */
internal object SncfTrainItems {
    /** Trip updates of a train: a [FeedMessage] of its entities only, read as the whole feed is. */
    const val TRIP_UPDATES = "tu"

    /** Tracks of a train: a [TrackIndex] of its journeys only, without time. */
    const val TRACKS = "tr"

    /** Alerts of a train: their ids ([AlertIds]), each one an item `alert#<id>` of its own. */
    const val ALERT_IDS = "al"

    /** An alert: a [GtfsAlert], in the item `alert#<id>`. */
    const val ALERT = "a"

    /** Item `meta`: the time of each feed, in `<attribute>At`, e.g. `tuAt`. */
    const val META = "meta"

    fun trainKey(number: String): String = "train#$number"

    fun alertKey(id: String): String = "alert#$id"

    /** The attribute of the trains of [feed] (the alerts of the trains, the alerts themselves being others). */
    fun attribute(feed: SncfFeed): String =
        when (feed) {
            SncfFeed.TRIP_UPDATES -> TRIP_UPDATES
            SncfFeed.TRACKS -> TRACKS
            SncfFeed.ALERTS -> ALERT_IDS
        }

    /** The trip updates of each train of [feed], its entities in the order of their ids. */
    fun tripUpdates(feed: FeedMessage): Map<SncfTrainAttribute, ByteArray> =
        feed.entity
            .mapNotNull { e -> e.tripUpdate?.let { SncfTrains.feedNumber(it.trip.tripId) }?.let { it to e } }
            .groupBy({ it.first }, { it.second })
            .map { (number, entities) ->
                SncfTrainAttribute(trainKey(number), TRIP_UPDATES) to
                    ProtoBuf.encodeToByteArray(FeedMessage.serializer(), FeedMessage(entity = entities.sortedBy(FeedEntity::id)))
            }.toMap()

    /** The tracks of each train of [index] with a track known: a train without any is not written. */
    fun tracks(index: TrackIndex): Map<SncfTrainAttribute, ByteArray> =
        index.byTrain().map { (number, train) -> SncfTrainAttribute(trainKey(number), TRACKS) to train.encode() }.toMap()

    /**
     * The alerts of [feed] informing a train, each one by its id (an alert without one, or sharing it with another one,
     * by the hash of its content), and the ids of the alerts of each train they inform.
     */
    fun alerts(feed: FeedMessage): Map<SncfTrainAttribute, ByteArray> {
        val entities = feed.entity.mapNotNull { e -> e.alert?.let { e.id to it } }
        val counts = entities.groupingBy { it.first }.eachCount()
        val alerts =
            entities.map { (id, alert) ->
                val bytes = ProtoBuf.encodeToByteArray(GtfsAlert.serializer(), alert)
                val unique = if (id.isNotEmpty() && counts.getValue(id) == 1) id else "$id~${"%016x".format(hashOf(bytes))}"
                Triple(unique, alert, bytes)
            }
        val byTrain =
            alerts
                .flatMap { (id, alert, _) -> alert.informedEntity.mapNotNull { s -> s.trip?.let { SncfTrains.feedNumber(it.tripId) } }.distinct().map { it to id } }
                .groupBy({ it.first }, { it.second })
        val informing = byTrain.values.flatten().toSet()
        return alerts.filter { it.first in informing }.associate { (id, _, bytes) -> SncfTrainAttribute(alertKey(id), ALERT) to bytes } +
            byTrain.map { (number, ids) ->
                SncfTrainAttribute(trainKey(number), ALERT_IDS) to ProtoBuf.encodeToByteArray(AlertIds.serializer(), AlertIds(ids.distinct().sorted()))
            }
    }

    /** The ids of the alerts of a train. */
    @Serializable
    class AlertIds(@ProtoNumber(1) val ids: List<String> = emptyList())
}

/**
 * Writes the trains of each feed refreshed to the [trains], only those changed since the last write: the attributes
 * written ([Written]: their hash and when) are kept in the [feeds] store with the feeds. An attribute is written again
 * after [rewriteAfter], before the [ttl] of its item ends.
 *
 * The writes go by [batch], within [budget] and [maxWrites] by refresh: the removals first (a train gone from the feed
 * must not be served), then the attributes never written, then the oldest ones. An attribute not written (failed, or
 * beyond the budget) keeps its previous state, if any, and is written again by the next refresh.
 *
 * Only when all the trains are written, the time of the feed in the item `meta`: a call ignores the trains of a feed too
 * old by it, so a feed written in part ages there until a refresh writes all of it.
 *
 * The state of the attributes written unreadable (S3 failing), nothing is written: the removals would be lost. Unreadable
 * because not decoded (a change of its format), it is replaced, the trains removed since its write left to the TTL.
 */
class SncfTrainPublisher(
    private val trains: SncfTrainStore,
    private val feeds: FeedStore,
    private val clock: Clock = Clock.System,
    private val ttl: Duration = 24.hours,
    private val rewriteAfter: Duration = 12.hours,
    private val maxWrites: Int = MAX_WRITES,
    private val batch: Int = BATCH,
    private val budget: Duration = BUDGET,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** The hashes of the attributes of a feed written, and when (epoch seconds). */
    @Serializable
    private class Written(@ProtoNumber(1) val entries: List<WrittenEntry> = emptyList())

    @Serializable
    private class WrittenEntry(
        @ProtoNumber(1) val key: String,
        @ProtoNumber(2) val attribute: String,
        @ProtoNumber(3) val hash: Long,
        @ProtoNumber(4) val at: Long,
    )

    private class State(val hash: Long, val at: Instant)

    /** A state of the attributes written not read: none written. */
    private class StateNotRead(cause: Exception) : Exception(cause.toString(), cause)

    /** What the trains of [feed] were changed by [items], of the feed of [feedTime]: a line for the logs. */
    internal suspend fun publish(feed: SncfFeed, items: Map<SncfTrainAttribute, ByteArray>, feedTime: Instant): String {
        val start = timeSource.markNow()
        val now = clock.now()
        val written =
            try {
                read(feed)
            } catch (e: StateNotRead) {
                return "not written, the trains written unknown (${e.message})"
            }
        val hashes = items.mapValues { (_, bytes) -> hash(bytes) }
        val removed = (written.keys - items.keys).sortedWith(BY_KEY)
        val set =
            items.keys
                .filter { a -> written[a]?.let { it.hash != hashes[a] || now - it.at > rewriteAfter } ?: true }
                .sortedWith(compareBy<SncfTrainAttribute> { written[it]?.at }.then(BY_KEY))
        // the removals first, then the attributes never written (no state), then the oldest ones
        val pending = removed.map { it to null } + set.map { it to items.getValue(it) }
        val done = mutableListOf<SncfTrainAttribute>()
        val failed = mutableSetOf<SncfTrainAttribute>()
        var units = 0.0
        var error: String? = null
        for (chunk in pending.take(maxWrites).chunked(batch)) {
            if (start.elapsedNow() > budget) break
            val result =
                trains.write(
                    chunk.mapNotNull { (a, v) -> v?.let { a to it } }.toMap(),
                    chunk.filter { it.second == null }.map { it.first }.toSet(),
                    now + ttl,
                )
            done += chunk.map { it.first }
            failed += result.failed
            units += result.units
            error = error ?: result.error
        }
        val removedNow = removed.filter { it in done && it !in failed }.toSet()
        val setNow = set.filter { it in done && it !in failed }
        // an attribute not written (failed or deferred) keeps its previous state, if any: changed or old, written again
        val next = written - removedNow + setNow.associateWith { State(hashes.getValue(it), now) }
        feeds.write(writtenKey(feed), encode(next))
        val deferred = pending.size - done.size
        val complete = failed.isEmpty() && deferred == 0
        if (complete) trains.writeFeedTime(SncfTrainItems.attribute(feed) + "At", feedTime)
        return "${items.size} attributes, ${setNow.size} set, ${removedNow.size} removed, ${failed.size} failed" +
            (if (deferred > 0) ", $deferred deferred" else "") +
            (if (complete) "" else ", feed time not written") +
            ", ${String.format(Locale.ROOT, "%.1f", units)} units in ${start.elapsedNow()}" +
            (error?.let { " ($it)" } ?: "")
    }

    /**
     * The attributes written of [feed], none when never written; [StateNotRead] when not read (to retry), none when not
     * decoded (replaced).
     */
    private suspend fun read(feed: SncfFeed): Map<SncfTrainAttribute, State> {
        val stored =
            try {
                feeds.read(writtenKey(feed)) ?: return emptyMap()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw StateNotRead(e)
            }
        return try {
            ProtoBuf.decodeFromByteArray(Written.serializer(), stored.bytes).entries.associate {
                SncfTrainAttribute(it.key, it.attribute) to State(it.hash, Instant.fromEpochSeconds(it.at))
            }
        } catch (e: Exception) {
            logger.error { "SNCF ${feed.id}: trains written not decoded ($e), all written again, those removed left to the TTL" }
            emptyMap()
        }
    }

    private fun encode(state: Map<SncfTrainAttribute, State>): ByteArray =
        ProtoBuf.encodeToByteArray(
            Written.serializer(),
            Written(state.map { (a, s) -> WrittenEntry(a.key, a.attribute, s.hash, s.at.epochSeconds) }),
        )

    companion object {
        /**
         * Writes of a refresh at most: within the 25 units a second of the table, its reserve of 5 minutes and the
         * minute of a refresh, e.g. when all the trains are written (a first refresh, a state lost).
         */
        const val MAX_WRITES: Int = 1000

        /** Writes of a batch: the budget is checked between two batches. */
        const val BATCH: Int = 100

        /**
         * Time of the writes of a refresh, no batch started beyond it: the refresh ends well within its minute (the
         * timeout of the function, and the next refresh of the feed).
         */
        val BUDGET: Duration = 30.seconds

        /** Key of the attributes written of [feed] in the store of the feeds. */
        fun writtenKey(feed: SncfFeed): String = "sncf/trains-written-${feed.id}.pb"

        private val BY_KEY = compareBy<SncfTrainAttribute>({ it.key }, { it.attribute })

        private fun hash(bytes: ByteArray): Long = hashOf(bytes)
    }
}
