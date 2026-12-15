package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.batchGetItem
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.KeysAndAttributes
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.model.ConditionalCheckFailedException
import aws.sdk.kotlin.services.dynamodb.model.ReturnConsumedCapacity
import aws.sdk.kotlin.services.dynamodb.model.ReturnValue
import aws.sdk.kotlin.services.dynamodb.updateItem
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.litote.motis.mcp.realtime.sncf.SncfTrainAttribute
import org.litote.motis.mcp.realtime.sncf.SncfTrainRead
import org.litote.motis.mcp.realtime.sncf.SncfTrainState
import org.litote.motis.mcp.realtime.sncf.SncfTrainStore
import org.litote.motis.mcp.realtime.sncf.SncfTrainWrite
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.InflaterInputStream
import kotlin.math.ceil
import kotlin.time.Instant

/**
 * Trains of the SNCF in the DynamoDB table [table] (partition key `k`, string; TTL attribute `expiresAt`), written by the
 * refresh of the feeds: each attribute alone (`UpdateItem`), the feeds sharing the item of a train, [parallelism]
 * requests at once. The table has a provisioned capacity: a request throttled is retried by the client, with backoff
 * (see [create]).
 *
 * The values are deflated (zlib, see [deflate] and [inflate]): about 1 unit a write rather than 1.2, the alerts of
 * 17 kB at p99 in 3 kB. Each attribute `<a>` has its expiry in `<a>Exp` (epoch seconds), a read ignoring it past it.
 * `expiresAt`, of the item, is the one of its last attribute written plus [EXPIRY_MARGIN]: two feeds writing the same
 * item at once, each with the time of the start of its refresh, the item outlives the attribute of the later one. The
 * item `meta` holds the time of each feed (`<a>At`), the generation of
 * the table (`gen`), and the end of the write of each feed running (`<a>Lock`, epoch seconds). The item `state#<a>` holds
 * the state of the trains written of the feed of `<a>` (`s`, deflated), without `expiresAt`: never deleted by the TTL, and
 * never read by a tool call (their keys are those of the trains, the alerts and `meta`). Its 400 kB at most (an item of
 * DynamoDB) leave a margin of about 13 times the largest one, of the alerts (31 kB).
 */
class DynamoDbSncfTrainStore(
    private val client: DynamoDbClient,
    private val table: String,
    private val parallelism: Int = PARALLELISM,
) : SncfTrainStore {
    private class Result(val attribute: SncfTrainAttribute, val units: Double, val error: Exception?)

    override suspend fun begin(attribute: String, now: Instant, until: Instant): String? =
        try {
            client.updateItem {
                tableName = table
                key = mapOf(K to AttributeValue.S(META))
                expressionAttributeNames = mapOf("#l" to attribute + LOCK, "#g" to GENERATION)
                updateExpression = "SET #l = :u, #g = if_not_exists(#g, :g)"
                conditionExpression = "attribute_not_exists(#l) OR #l < :now"
                expressionAttributeValues =
                    mapOf(
                        ":u" to AttributeValue.N(until.epochSeconds.toString()),
                        ":now" to AttributeValue.N(now.epochSeconds.toString()),
                        ":g" to AttributeValue.S(UUID.randomUUID().toString()),
                    )
                returnValues = ReturnValue.AllNew
            }.attributes?.get(GENERATION)?.asS() ?: error("no $GENERATION in $META")
        } catch (_: ConditionalCheckFailedException) {
            null
        }

    override suspend fun end(attribute: String, until: Instant) {
        try {
            client.updateItem {
                tableName = table
                key = mapOf(K to AttributeValue.S(META))
                expressionAttributeNames = mapOf("#l" to attribute + LOCK)
                updateExpression = "REMOVE #l"
                conditionExpression = "#l = :u"
                expressionAttributeValues = mapOf(":u" to AttributeValue.N(until.epochSeconds.toString()))
            }
        } catch (_: ConditionalCheckFailedException) {
            // ended already, or started again by another write past its end
        }
    }

    override suspend fun write(set: Map<SncfTrainAttribute, ByteArray>, removed: Set<SncfTrainAttribute>, expiresAt: Instant): SncfTrainWrite {
        val permits = Semaphore(parallelism)
        val results =
            coroutineScope {
                (set.map { (a, v) -> a to v } + removed.map { it to null })
                    .map { (attribute, value) -> async { permits.withPermit { update(attribute, value, expiresAt) } } }
                    .awaitAll()
            }
        val failed = results.filter { it.error != null }
        return SncfTrainWrite(
            failed = failed.map { it.attribute }.toSet(),
            units = results.sumOf { it.units },
            error = failed.firstOrNull()?.error?.toString(),
        )
    }

    /** Sets [value] in [attribute], or removes it when null (an item missing is not created). */
    private suspend fun update(attribute: SncfTrainAttribute, value: ByteArray?, expiresAt: Instant): Result =
        try {
            val response =
                client.updateItem {
                    tableName = table
                    key = mapOf(K to AttributeValue.S(attribute.key))
                    expressionAttributeNames = mapOf("#a" to attribute.attribute, "#x" to attribute.attribute + EXPIRY)
                    if (value != null) {
                        updateExpression = "SET #a = :v, #x = :e, $EXPIRES_AT = :i"
                        expressionAttributeValues =
                            mapOf(
                                ":v" to AttributeValue.B(deflate(value)),
                                ":e" to AttributeValue.N(expiresAt.epochSeconds.toString()),
                                ":i" to AttributeValue.N((expiresAt + EXPIRY_MARGIN).epochSeconds.toString()),
                            )
                    } else {
                        updateExpression = "REMOVE #a, #x"
                        conditionExpression = "attribute_exists($K)"
                    }
                    returnConsumedCapacity = ReturnConsumedCapacity.Total
                }
            Result(attribute, response.consumedCapacity?.capacityUnits ?: 0.0, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ConditionalCheckFailedException) {
            // an attribute removed from an item missing (expired): nothing to remove, a unit consumed still
            Result(attribute, 1.0, null)
        } catch (e: Exception) {
            Result(attribute, 0.0, e)
        }

    /**
     * The items of [keys] by batches of [BATCH_GET] (`BatchGetItem`, eventually consistent: half a unit by 4 kB), the
     * keys left unprocessed (throttled) read again once after [UNPROCESSED_DELAY], then [SncfTrainRead.unread].
     */
    override suspend fun read(keys: Collection<String>, now: Instant): SncfTrainRead {
        val unread = mutableSetOf<String>()
        val items =
            keys.distinct().chunked(BATCH_GET).flatMap { chunk ->
                val first = batchGet(chunk.map { mapOf(K to AttributeValue.S(it)) })
                if (first.unprocessed.isEmpty()) return@flatMap first.items
                delay(UNPROCESSED_DELAY)
                val again = batchGet(first.unprocessed)
                unread += again.unprocessed.map { it.getValue(K).asS() }
                first.items + again.items
            }
        val attributes = mutableMapOf<SncfTrainAttribute, ByteArray>()
        var feedTimes = emptyMap<String, Instant>()
        for (item in items) {
            val key = item.getValue(K).asS()
            if (key == META) {
                feedTimes = item.filterKeys { it.endsWith(FEED_TIME) }.mapValues { Instant.fromEpochSeconds(it.value.asN().toLong()) }
                continue
            }
            for ((name, value) in item) {
                if (value !is AttributeValue.B) continue
                val expiry = item[name + EXPIRY]?.asN()?.toLong()?.let(Instant::fromEpochSeconds)
                if (expiry == null || expiry >= now) attributes[SncfTrainAttribute(key, name)] = inflate(value.value)
            }
        }
        return SncfTrainRead(attributes, feedTimes, unread)
    }

    private class BatchGet(val items: List<Map<String, AttributeValue>>, val unprocessed: List<Map<String, AttributeValue>>)

    private suspend fun batchGet(keys: List<Map<String, AttributeValue>>): BatchGet {
        val response = client.batchGetItem { requestItems = mapOf(table to KeysAndAttributes { this.keys = keys }) }
        return BatchGet(response.responses?.get(table).orEmpty(), response.unprocessedKeys?.get(table)?.keys.orEmpty())
    }

    override suspend fun writeFeedTime(attribute: String, time: Instant) {
        try {
            client.updateItem {
                tableName = table
                key = mapOf(K to AttributeValue.S(META))
                expressionAttributeNames = mapOf("#a" to attribute)
                updateExpression = "SET #a = :t"
                conditionExpression = "attribute_not_exists(#a) OR #a < :t"
                expressionAttributeValues = mapOf(":t" to AttributeValue.N(time.epochSeconds.toString()))
            }
        } catch (_: ConditionalCheckFailedException) {
            // a later feed written already, by a refresh overlapping this one
        }
    }

    /**
     * Read strongly consistent: the previous refresh may have run in another instance, a moment ago. A state read before
     * it is visible would leave to their expiry (24 h) the attributes it set that are gone from the feed since, a train
     * gone from the feed then served. 5 to 8 units for 18 to 31 kB, two refreshes at most reading at once
     * (infra/feeds.tf).
     */
    override suspend fun readState(attribute: String): SncfTrainState? {
        val key = stateKey(attribute)
        val value =
            client.getItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                consistentRead = true
            }.item?.get(STATE)?.asB() ?: return null
        return SncfTrainState(inflate(value), writeUnits(key, value))
    }

    override suspend fun writeState(attribute: String, bytes: ByteArray): Double {
        val key = stateKey(attribute)
        val value = deflate(bytes)
        val response =
            client.updateItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                expressionAttributeNames = mapOf("#s" to STATE)
                updateExpression = "SET #s = :s"
                expressionAttributeValues = mapOf(":s" to AttributeValue.B(value))
                returnConsumedCapacity = ReturnConsumedCapacity.Total
            }
        return response.consumedCapacity?.capacityUnits ?: writeUnits(key, value)
    }

    companion object {
        private const val K: String = "k"
        private const val EXPIRES_AT: String = "expiresAt"
        private const val META: String = "meta"
        private const val GENERATION: String = "gen"
        private const val LOCK: String = "Lock"
        private const val EXPIRY: String = "Exp"
        private const val FEED_TIME: String = "At"
        private const val STATE: String = "s"

        private fun stateKey(attribute: String): String = "state#$attribute"

        /** Units of a write of the item [key] with the state [value] alone: 1 by kB of its names and values. */
        private fun writeUnits(key: String, value: ByteArray): Double = ceil((K.length + key.length + STATE.length + value.size) / 1024.0)

        /** Wait before reading again the keys unprocessed by a `BatchGetItem` (throttled). */
        private val UNPROCESSED_DELAY: Duration = 50.milliseconds

        /** Keys of a `BatchGetItem` at most. */
        private const val BATCH_GET: Int = 100

        /** [bytes] deflated, as written in the table. */
        fun deflate(bytes: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.BEST_COMPRESSION)
            try {
                deflater.setInput(bytes)
                deflater.finish()
                val out = ByteArrayOutputStream(bytes.size / 2 + 16)
                val buffer = ByteArray(4096)
                while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        /** A value of the table, inflated. */
        fun inflate(bytes: ByteArray): ByteArray = InflaterInputStream(bytes.inputStream()).use { it.readBytes() }

        /** Margin of the expiry of an item beyond the one of its last attribute written. */
        val EXPIRY_MARGIN: Duration = 1.hours

        /** Requests at once: about 10 ms each, a few hundred writes in a second or two, unless throttled. */
        const val PARALLELISM: Int = 8

        /**
         * Store of [table] of the AWS [region], with the default credentials. [endpoint]: another endpoint than the one of
         * the region, e.g. DynamoDB Local. Up to 5 attempts with backoff: a write throttled by the provisioned capacity
         * waits for it, the refresh having a minute.
         */
        fun create(table: String, region: String, endpoint: String? = null): DynamoDbSncfTrainStore =
            DynamoDbSncfTrainStore(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                    retryStrategy { maxAttempts = 5 }
                    httpClient {
                        connectTimeout = 2.seconds
                        connectionAcquireTimeout = 2.seconds
                        socketReadTimeout = 2.seconds
                        socketWriteTimeout = 2.seconds
                    }
                },
                table,
            )

        /**
         * Store of [table] for the reads of the tool calls: 2 attempts, short timeouts (a read takes about 10 ms), a call
         * without real time rather than waiting.
         */
        fun createForReads(table: String, region: String, endpoint: String? = null): DynamoDbSncfTrainStore =
            DynamoDbSncfTrainStore(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                    retryStrategy { maxAttempts = 2 }
                    httpClient {
                        connectTimeout = 1.seconds
                        connectionAcquireTimeout = 1.seconds
                        socketReadTimeout = 1.seconds
                        socketWriteTimeout = 1.seconds
                    }
                },
                table,
            )
    }
}
