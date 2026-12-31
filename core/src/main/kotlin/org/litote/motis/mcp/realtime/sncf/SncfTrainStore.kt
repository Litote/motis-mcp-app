@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.litote.motis.mcp.realtime.FeedEntity
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Marker of the logs of the trains of a feed not published (the table failing, or the state of the trains): counted by
 * an alarm (infra/feeds.tf), the time of the feed no longer written then.
 */
const val SNCF_TRAINS_NOT_PUBLISHED: String = "SNCF trains not published"

/** The first 8 bytes of the SHA-256 of [bytes]. */
internal fun hashOf(bytes: ByteArray): Long = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(bytes)).long

/** The [attribute] of the item [key] of a [SncfTrainStore], e.g. the trip updates (`tu`) of the train `train#6201`. */
data class SncfTrainAttribute(val key: String, val attribute: String)

/** A write of a [SncfTrainStore]: the attributes [failed], to write again, the capacity [units] consumed, an [error]. */
class SncfTrainWrite(val failed: Set<SncfTrainAttribute> = emptySet(), val units: Double = 0.0, val error: String? = null)

/**
 * What a [SncfTrainStore] read: the [attributes] of the items read, those past their expiry left out, the time of each
 * feed in the item `meta` by attribute (e.g. `tuAt`), when read, and the keys [unread] (throttled): not known, unlike an
 * item missing.
 */
class SncfTrainRead(
    val attributes: Map<SncfTrainAttribute, ByteArray>,
    val feedTimes: Map<String, Instant> = emptyMap(),
    val unread: Set<String> = emptySet(),
)

/**
 * The state of the trains written of a feed, kept by a [SncfTrainStore]: its [bytes], and the capacity [units] its write
 * consumed (0 in memory).
 */
class SncfTrainState(val bytes: ByteArray, val units: Double)

/** A read of the state of the trains written without an answer in time: an error, unlike the cancellation of its caller. */
class SncfTrainStateTimeoutException(timeout: Duration) : Exception("state of the trains written not read within $timeout")

/**
 * The real time of the SNCF train by train, written by the refresh of the feeds (see [SncfTrainPublisher]), so that a
 * tool call reads its trains rather than a whole feed: items keyed by train number, each feed in an attribute of its own
 * (see [SncfTrainItems]), an item `meta` with the time of each feed, the generation of the table and the write of each
 * feed running, and the state of the trains written of each feed, kept by the refresh between its runs (never read by
 * a tool call, never expiring: gone with the table only).
 */
interface SncfTrainStore {
    /**
     * Starts the write of the trains of the feed of [attribute] (e.g. `tu`) at [now], for [until] at most: the
     * generation of the table, a random id set the first time (again once the table is emptied or replaced); null when
     * another write of the feed runs, until its end or its own [until]. Fails when not started.
     */
    suspend fun begin(attribute: String, now: Instant, until: Instant): String?

    /** Ends the write of the feed of [attribute] started by [begin] with [until]: never fails, the write ending then anyway. */
    suspend fun end(attribute: String, until: Instant)

    /**
     * Sets the attributes of [set], each one valid until [expiresAt], and removes those of [removed], each one alone:
     * never fails, the attributes not written being returned. A read ignores an attribute past its own expiry: the TTL
     * deletes an item only once none of its attributes is written any more, the others keeping it.
     */
    suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite

    /**
     * The attributes of the items of [keys] (`meta` included, its times in [SncfTrainRead.feedTimes]), an attribute past
     * its expiry at [now] left out, an item missing absent. Fails when not read.
     */
    suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead

    /**
     * Sets the time of the feed in [attribute] of the item `meta`, once all its trains are written, unless a later one is
     * there already (two refreshes of a feed overlapping): it never goes back. Fails when not written.
     */
    suspend fun writeFeedTime(attribute: String, time: Instant)

    /**
     * The state of the trains written of the feed of [attribute] (see [SncfTrainPublisher]), null when never written (or
     * the table emptied or replaced): read after any write of it, whatever the instance. Fails when not read.
     */
    suspend fun readState(attribute: String): SncfTrainState?

    /** Replaces the state of the trains written of the feed of [attribute]: the capacity units consumed. Fails when not written. */
    suspend fun writeState(attribute: String, bytes: ByteArray): Double
}

/** Trains in memory: tests. */
class InMemorySncfTrainStore : SncfTrainStore {
    val attributes: ConcurrentHashMap<SncfTrainAttribute, ByteArray> = ConcurrentHashMap()
    val expiries: ConcurrentHashMap<SncfTrainAttribute, Instant> = ConcurrentHashMap()
    val feedTimes: ConcurrentHashMap<String, Instant> = ConcurrentHashMap()
    val writing: ConcurrentHashMap<String, Instant> = ConcurrentHashMap()
    val states: ConcurrentHashMap<String, ByteArray> = ConcurrentHashMap()

    @Volatile
    var generation: String? = null

    /** Empties the table, as a table replaced. */
    fun clear() {
        attributes.clear()
        expiries.clear()
        feedTimes.clear()
        writing.clear()
        states.clear()
        generation = null
    }

    override suspend fun begin(attribute: String, now: Instant, until: Instant): String? {
        var started = false
        writing.compute(attribute) { _, current -> if (current != null && current >= now) current else until.also { started = true } }
        if (!started) return null
        return synchronized(this) { generation ?: UUID.randomUUID().toString().also { generation = it } }
    }

    override suspend fun end(attribute: String, until: Instant) {
        writing.remove(attribute, until)
    }

    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
        attributes.putAll(set)
        set.keys.forEach { expiries[it] = expiresAt }
        removed.forEach {
            attributes.remove(it)
            expiries.remove(it)
        }
        return SncfTrainWrite(units = (set.size + removed.size).toDouble())
    }

    override suspend fun writeFeedTime(attribute: String, time: Instant) {
        feedTimes.merge(attribute, time, ::maxOf)
    }

    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead =
        SncfTrainRead(
            attributes.filterKeys { it.key in keys && expiries[it]?.let { e -> e >= now } != false },
            if (SncfTrainItems.META in keys) feedTimes.toMap() else emptyMap(),
        )

    override suspend fun readState(attribute: String): SncfTrainState? = states[attribute]?.let { SncfTrainState(it, 0.0) }

    override suspend fun writeState(attribute: String, bytes: ByteArray): Double {
        states[attribute] = bytes
        return 0.0
    }
}

/**
 * The attributes of the trains of each feed, by train number (the key of [TrainIndex], [TrackIndex] and
 * [SncfAlertIndex]): the same content gives the same bytes, a train not changed is not written again.
 */
internal object SncfTrainItems {
    /**
     * Trip updates of a train: a [FeedMessage] of its entities only, read as the whole feed is, but without header: its
     * time is the one of the feed in `meta` (`tuAt`), not its own (the same bytes from a feed to the next one).
     */
    const val TRIP_UPDATES: String = "tu"

    /** Tracks of a train: a [TrackIndex] of its journeys only, without time. */
    const val TRACKS: String = "tr"

    /**
     * Alerts of a train, or of a station (see [stationKey]): their ids ([AlertIds]), each one an item `alert#<id>` of its own. Written apart, an id may name
     * an item missing for a while (an alert written late, or removed already): a read skips it.
     */
    const val ALERT_IDS: String = "al"

    /** An alert: a [GtfsAlert], in the item `alert#<id>`. */
    const val ALERT: String = "a"

    /** Item `meta`: the time of each feed, in `<attribute>At`, e.g. `tuAt`. */
    const val META: String = "meta"

    fun trainKey(number: String): String = "train#$number"

    /** Item of the station of UIC code [code]: the alerts informing it, not a train ([ALERT_IDS]). */
    fun stationKey(code: String): String = "station#$code"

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
     * The alerts of [feed] informing a train or a station, each one by its id (an alert without one, or sharing it with
     * another one, by the hash of its content), and the ids of the alerts of each train and station they inform, in the
     * order of the feed (as [SncfAlertIndex] gives them).
     */
    fun alerts(feed: FeedMessage): Map<SncfTrainAttribute, ByteArray> {
        val entities = feed.entity.mapNotNull { e -> e.alert?.let { e.id to it } }
        val counts = entities.groupingBy { it.first }.eachCount()
        val alerts =
            entities.map { [id, alert] ->
                val bytes = ProtoBuf.encodeToByteArray(GtfsAlert.serializer(), alert)
                val unique = if (id.isNotEmpty() && counts.getValue(id) == 1) id else "$id~${"%016x".format(hashOf(bytes))}"
                Triple(unique, alert, bytes)
            }
        val byItem =
            alerts
                .flatMap { [id, alert, _] -> (alert.informedTrains().map(::trainKey) + alert.informedStations().map(::stationKey)).map { it to id } }
                .groupBy({ it.first }, { it.second })
        val informing = byItem.values.flatten().toSet()
        return alerts.filter { it.first in informing }.associate { [id, _, bytes] -> SncfTrainAttribute(alertKey(id), ALERT) to bytes } +
            byItem.map { (key, ids) ->
                SncfTrainAttribute(key, ALERT_IDS) to ProtoBuf.encodeToByteArray(AlertIds.serializer(), AlertIds(ids.distinct()))
            }
    }

    /** The ids of the alerts of a train or of a station. */
    @Serializable
    class AlertIds(@ProtoNumber(1) val ids: List<String> = emptyList())
}

/**
 * Writes the trains of each feed refreshed to the [trains], only those changed since the last write: the attributes
 * written ([Written]: their hash and when, the generation of the table and the time of the feed) are kept in the table
 * too ([SncfTrainStore.writeState]), between the refreshes. An attribute is written again after [rewriteAfter], before
 * its [ttl] ends.
 *
 * One write of a feed at a time (see [SncfTrainStore.begin]), and never of a feed older than the one written: two
 * refreshes overlapping would each write the trains the other one did not see as changed.
 *
 * The writes go by [batch], until [budget] after the start of the refresh, a batch running then being cut, and within
 * [unitsPerRefresh] of capacity, whatever the period of the feed, less the units of the write of the state as last read (none when unknown: the margin of the capacity covers it), a batch smaller than [batch] when the
 * units left would not suffice, at the units by write consumed so far. In this order, each step in batches of its own:
 * - the trains removed (a train gone from the feed must not be served);
 * - the alerts new or changed, before the trains naming them;
 * - the trains new or changed, never written first, then the oldest ones;
 * - the alerts removed, after the trains no longer naming them;
 * - the attributes not changed, written again for their expiry, the oldest first.
 * An attribute not written (beyond the limits) keeps its previous state, if any, and is written again by the next
 * refresh. One written maybe (failed, possibly applied, or in a batch cut) is unknown: written or removed again by the
 * next refresh, whatever its content.
 *
 * A batch with a write failed (throttled, mostly) ends the writes of the refresh, the failed ones counted at the units by
 * write so far: the refreshes of the other feeds keep their share of the capacity.
 *
 * Only when all the trains are written, the time of the feed in the item `meta`: a call ignores the trains of a feed too
 * old by it, so a feed written in part ages there until a refresh writes all of it. An attribute not changed and not
 * written again does not hold it back, unless it expires within [EXPIRY_MARGIN].
 *
 * The state of the attributes written unreadable (the table failing, or no answer within [stateReadTimeout]), nothing is
 * written: the removals would be lost. Missing (the table emptied or replaced), not decoded (a change of its format), or
 * of another generation of the table, all the trains are written again, those removed since left to their expiry.
 */
class SncfTrainPublisher(
    private val trains: SncfTrainStore,
    private val clock: Clock = Clock.System,
    private val ttl: Duration = 24.hours,
    private val rewriteAfter: Duration = 12.hours,
    private val unitsPerRefresh: Double = UNITS_PER_REFRESH,
    private val batch: Int = BATCH,
    private val budget: Duration = BUDGET,
    private val finish: Duration = FINISH,
    private val endTimeout: Duration = END,
    private val stateReadTimeout: Duration = STATE_READ,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /**
     * The hashes of the attributes of a feed written, and when (epoch seconds), in the table of [generation], up to the
     * feed of [feedTime] (epoch seconds).
     */
    @Serializable
    private class Written(
        @ProtoNumber(1) val entries: List<WrittenEntry> = emptyList(),
        @ProtoNumber(2) val generation: String = "",
        @ProtoNumber(3) val feedTime: Long = 0,
    )

    @Serializable
    private class WrittenEntry(
        @ProtoNumber(1) val key: String,
        @ProtoNumber(2) val attribute: String,
        @ProtoNumber(3) val hash: Long,
        @ProtoNumber(4) val at: Long,
    )

    private class State(val hash: Long, val at: Instant)

    /** The attributes written of a feed, up to the feed of [feedTime], their state written with [units]. */
    private class Read(val attributes: Map<SncfTrainAttribute, State>, val feedTime: Instant?, val units: Double = 0.0)

    /** A state of the attributes written not read: none written. */
    private class StateNotRead(cause: Exception) : Exception(cause.toString(), cause)

    /**
     * What the trains of [feed] were changed by [items], of the feed of [feedTime]: a line for the logs. [started]: the
     * start of the refresh, the writes ending [budget] after it.
     */
    internal suspend fun publish(
        feed: SncfFeed,
        items: Map<SncfTrainAttribute, ByteArray>,
        feedTime: Instant,
        started: TimeMark = timeSource.markNow(),
    ): String {
        val deadline = started + budget
        if (deadline.hasPassedNow()) return "not written, no time left in the refresh"
        val now = clock.now()
        val attribute = SncfTrainItems.attribute(feed)
        val until = now + LEASE
        val generation = trains.begin(attribute, now, until) ?: return "not written, another refresh of the feed writing its trains"
        try {
            return publish(feed, items, feedTime, started, now, generation)
        } finally {
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(endTimeout) { trains.end(attribute, until) } ?: logger.warn { "SNCF ${feed.id}: write of the trains not ended within $endTimeout, until $until" }
                } catch (e: Exception) {
                    logger.warn { "SNCF ${feed.id}: write of the trains not ended ($e), until $until" }
                }
            }
        }
    }

    private suspend fun publish(
        feed: SncfFeed,
        items: Map<SncfTrainAttribute, ByteArray>,
        feedTime: Instant,
        started: TimeMark,
        now: Instant,
        generation: String,
    ): String {
        val attribute = SncfTrainItems.attribute(feed)
        val read =
            try {
                read(feed, generation)
            } catch (e: StateNotRead) {
                logger.error { "$SNCF_TRAINS_NOT_PUBLISHED: ${feed.id}, the trains written unknown (${e.message})" }
                return "not written, the trains written unknown (${e.message})"
            }
        if (read.feedTime != null && read.feedTime > feedTime) return "not written, the feed of ${read.feedTime} written already"
        val written = read.attributes
        val hashes = items.mapValues { (_, bytes) -> hash(bytes) }
        val plan = plan(written, items, hashes, now)
        val writes = write(plan.steps, unitsPerRefresh - read.units, started + budget, now)
        val removedNow = plan.removed.filter(writes::written).toSet()
        val setNow = plan.set.filter(writes::written)
        // an attribute deferred keeps its previous state, if any: changed or old, written again; one written maybe is
        // unknown, written or removed again whatever its content
        val next =
            written - removedNow + setNow.associateWith { State(hashes.getValue(it), now) } +
                writes.unknown.associateWith { State(UNKNOWN, written[it]?.at ?: now) }
        val pending = plan.steps.flatten().map { it.first }
        val deferred = pending.count { it !in writes.done }
        // an attribute not changed and not written again holds back the time of the feed only when expiring soon
        val complete =
            pending.none { a ->
                !writes.written(a) && (a !in plan.kept || written.getValue(a).at + ttl <= now + EXPIRY_MARGIN)
            }
        // bounded: the refresh ends within the timeout of the function, the feed written already
        val stateUnits =
            withTimeoutOrNull(finish) {
                trains.writeState(attribute, encode(next, generation, maxOf(feedTime, read.feedTime ?: feedTime))).also {
                    if (complete) trains.writeFeedTime("${attribute}At", feedTime)
                }
            } ?: error("the trains written or the time of the feed not written within $finish")
        return "${items.size} attributes, ${setNow.size} set, ${removedNow.size} removed, ${writes.unknown.size} failed" +
            (if (deferred > 0) ", $deferred deferred" else "") +
            (if (complete) "" else ", feed time not written") +
            ", ${String.format(Locale.ROOT, "%.1f", writes.units)} units" +
            (if (stateUnits > 0) " + ${String.format(Locale.ROOT, "%.1f", stateUnits)} of the state" else "") +
            ", in ${started.elapsedNow()} since the start of the refresh" +
            (writes.error?.let { " ($it)" } ?: "")
    }

    /** The writes of a refresh, in [steps] (see [plan]): a value to set, or null to remove. */
    private class Plan(
        val steps: List<List<Pair<SncfTrainAttribute, ByteArray?>>>,
        val removed: List<SncfTrainAttribute>,
        val set: List<SncfTrainAttribute>,
        val kept: Set<SncfTrainAttribute>,
    )

    /** The writes of [items] at [now], the attributes [written] before, of [hashes], in the order of their steps. */
    private fun plan(
        written: Map<SncfTrainAttribute, State>,
        items: Map<SncfTrainAttribute, ByteArray>,
        hashes: Map<SncfTrainAttribute, Long>,
        now: Instant,
    ): Plan {
        val [removedAlerts, removedTrains] = (written.keys - items.keys).sortedWith(BY_KEY).partition(::isAlert)
        val [kept, changed] =
            items.keys
                .filter { a -> written[a]?.let { it.hash != hashes[a] || now - it.at > rewriteAfter } ?: true }
                .sortedWith(compareBy<SncfTrainAttribute> { written[it]?.at }.then(BY_KEY))
                .partition { written[it]?.hash == hashes[it] }
        val [changedAlerts, changedTrains] = changed.partition(::isAlert)
        return Plan(
            steps =
                listOf(
                    removedTrains.map { it to null },
                    changedAlerts.map { it to items.getValue(it) },
                    changedTrains.map { it to items.getValue(it) },
                    removedAlerts.map { it to null },
                    kept.map { it to items.getValue(it) },
                ),
            removed = removedTrains + removedAlerts,
            set = changed + kept,
            kept = kept.toSet(),
        )
    }

    /**
     * What the writes of a refresh did: the attributes [done] (written, or [unknown]: failed or cut), the [units]
     * consumed, and those [charged] to the capacity of the feed (the failed ones at the units by write so far).
     */
    private class Writes {
        val done: MutableSet<SncfTrainAttribute> = mutableSetOf()
        val unknown: MutableSet<SncfTrainAttribute> = mutableSetOf()
        var units: Double = 0.0
        var charged: Double = 0.0
        var count: Int = 0
        var error: String? = null

        fun written(attribute: SncfTrainAttribute): Boolean = attribute in done && attribute !in unknown

        /** Units of a write: one at least, the units consumed so far by write beyond. */
        fun unitsByWrite(): Double = if (units > 0) maxOf(1.0, units / count) else 1.0
    }

    /** Writes [steps] by batches, within [maxUnits] and until [deadline], a batch running then cut. */
    private suspend fun write(
        steps: List<List<Pair<SncfTrainAttribute, ByteArray?>>>,
        maxUnits: Double,
        deadline: TimeMark,
        now: Instant,
    ): Writes {
        val writes = Writes()
        for (chunk in batches(steps, maxUnits, writes)) {
            val remaining = -deadline.elapsedNow()
            if (!remaining.isPositive()) break
            // cut: what it wrote unknown, its attributes not written (written or removed again by the next refresh)
            val result =
                withTimeoutOrNull(remaining) {
                    trains.write(
                        chunk.mapNotNull { [a, v] -> v?.let { a to it } }.toMap(),
                        chunk.filter { it.second == null }.map { it.first }.toSet(),
                        now + ttl,
                    )
                }
            if (result == null) {
                writes.done += chunk.map { it.first }
                writes.unknown += chunk.map { it.first }
                writes.error = writes.error ?: "a batch cut after $budget"
                break
            }
            val perWrite = writes.unitsByWrite()
            writes.done += chunk.map { it.first }
            writes.unknown += result.failed
            writes.count += chunk.size - result.failed.size
            writes.units += result.units
            writes.charged += result.units + result.failed.size * perWrite
            writes.error = writes.error ?: result.error
            if (result.failed.isNotEmpty()) break
        }
        return writes
    }

    /**
     * The batches of [steps], each step in batches of its own, as long as the units left by [maxUnits] suffice at the
     * units by write of [writes] so far (read as the batches are written).
     */
    private fun batches(
        steps: List<List<Pair<SncfTrainAttribute, ByteArray?>>>,
        maxUnits: Double,
        writes: Writes,
    ): Sequence<List<Pair<SncfTrainAttribute, ByteArray?>>> =
        sequence {
            for (step in steps) {
                var rest = step
                while (rest.isNotEmpty()) {
                    val size = minOf(batch, rest.size, floor((maxUnits - writes.charged) / writes.unitsByWrite()).toInt())
                    if (size <= 0) return@sequence
                    yield(rest.take(size))
                    rest = rest.drop(size)
                }
            }
        }

    /**
     * The attributes written of [feed] in the table of [generation], none when never written; [StateNotRead] when not
     * read (to retry), none when not decoded or of another generation (all written again).
     */
    private suspend fun read(feed: SncfFeed, generation: String): Read {
        val stored =
            try {
                // a list: a state missing (null) is not a timeout
                (withTimeoutOrNull(stateReadTimeout) { listOfNotNull(trains.readState(SncfTrainItems.attribute(feed))) }
                    ?: throw SncfTrainStateTimeoutException(stateReadTimeout)).firstOrNull()
                    ?: return Read(emptyMap(), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw StateNotRead(e)
            }
        val state =
            try {
                ProtoBuf.decodeFromByteArray(Written.serializer(), stored.bytes)
            } catch (e: Exception) {
                logger.error { "SNCF ${feed.id}: trains written not decoded ($e), all written again, those removed left to their expiry" }
                return Read(emptyMap(), null, stored.units)
            }
        val feedTime = state.feedTime.takeIf { it > 0 }?.let(Instant::fromEpochSeconds)
        if (state.generation != generation) {
            logger.warn { "SNCF ${feed.id}: trains written in another table (${state.generation.ifEmpty { "none" }}, now $generation), all written again" }
            return Read(emptyMap(), feedTime, stored.units)
        }
        return Read(
            state.entries.associate { SncfTrainAttribute(it.key, it.attribute) to State(it.hash, Instant.fromEpochSeconds(it.at)) },
            feedTime,
            stored.units,
        )
    }

    private fun encode(state: Map<SncfTrainAttribute, State>, generation: String, feedTime: Instant): ByteArray =
        ProtoBuf.encodeToByteArray(
            Written.serializer(),
            Written(state.map { (a, s) -> WrittenEntry(a.key, a.attribute, s.hash, s.at.epochSeconds) }, generation, feedTime.epochSeconds),
        )

    companion object {
        /**
         * Capacity of a refresh, whatever the period of its feed: the writes of a refresh are spent within [BUDGET], so
         * a capacity by minute of the period would write the tracks (3 minutes) at 34 units a second, beyond the 25 of
         * the table on its own, the write of the state then throttled after them. 400 units in 35 s: 11 units a second,
         * the two refreshes at once at most (the trip updates every minute, the tracks and the alerts every 3 minutes, one
         * minute apart: infra/feeds.tf) within the 25 of the table, without its burst capacity (about 670 units a minute
         * for the three feeds, 11 units a second on average). About 1.2 unit a write (an item of 360 bytes at p50, 1.2 kB at p90; deflated in
         * DynamoDB): a few hundred writes a minute by day; a write of all the trains (about 11000 attributes: a first
         * refresh, a state lost, a table replaced) takes more refreshes for the tracks and the alerts, the time of their
         * feed held back meanwhile. The write of the state of the trains written takes 5 to 8 % of it (18 to 31 units,
         * deflated: about 18 kB for the trip updates, 24 kB for the tracks, 31 kB for the alerts).
         */
        const val UNITS_PER_REFRESH: Double = 400.0

        /** Writes of a batch: the budget is checked between two batches. */
        const val BATCH: Int = 100

        /**
         * Time of a refresh, from its start (the download of the feed included), beyond which no batch starts, a batch
         * running then cut: within the timeout of the function (60 s), after it the state of the trains written, the time
         * of the feed ([FINISH]) and the end of the write ([END]).
         */
        val BUDGET: Duration = 35.seconds

        /**
         * Time of the write of the state and of the time of the feed, after the writes of the trains, and of the end of
         * the write: with [BUDGET], 55 s, within the 60 s of the function, the DynamoDB client retrying.
         */
        val FINISH: Duration = 15.seconds

        /** Time of the end of the write of the trains of a feed (see [SncfTrainStore.end]), after [FINISH]. */
        val END: Duration = 5.seconds

        /**
         * Longest write of the trains of a feed, another one waiting for it beyond: the timeout of the function, a write
         * killed by it never ended.
         */
        val LEASE: Duration = 60.seconds

        /** An attribute not changed and not written again holds back the time of its feed when it expires within it. */
        val EXPIRY_MARGIN: Duration = 1.hours

        /**
         * Bound of the read of the state of the trains written, at the start of a refresh: about 10 ms (30 kB at most,
         * deflated), its retries included.
         */
        val STATE_READ: Duration = 3.seconds

        private val BY_KEY: Comparator<SncfTrainAttribute> = compareBy<SncfTrainAttribute>({ it.key }, { it.attribute })

        private fun isAlert(attribute: SncfTrainAttribute): Boolean = attribute.attribute == SncfTrainItems.ALERT

        private fun hash(bytes: ByteArray): Long = hashOf(bytes)

        /** Hash of an attribute written maybe: matches no content, the attribute written or removed again. */
        private const val UNKNOWN: Long = 0
    }
}
