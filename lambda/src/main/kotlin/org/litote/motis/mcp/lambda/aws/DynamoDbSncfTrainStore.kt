package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.model.ConditionalCheckFailedException
import aws.sdk.kotlin.services.dynamodb.model.ReturnConsumedCapacity
import aws.sdk.kotlin.services.dynamodb.updateItem
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.litote.motis.mcp.realtime.sncf.SncfTrainAttribute
import org.litote.motis.mcp.realtime.sncf.SncfTrainStore
import org.litote.motis.mcp.realtime.sncf.SncfTrainWrite
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Trains of the SNCF in the DynamoDB table [table] (partition key `k`, string; TTL attribute `expiresAt`), written by the
 * refresh of the feeds: each attribute alone (`UpdateItem`), the feeds sharing the item of a train, [parallelism]
 * requests at once. The table has a provisioned capacity: a request throttled is retried by the client, with backoff
 * (see [create]).
 */
class DynamoDbSncfTrainStore(
    private val client: DynamoDbClient,
    private val table: String,
    private val parallelism: Int = PARALLELISM,
) : SncfTrainStore {
    private class Result(val attribute: SncfTrainAttribute, val units: Double, val error: Exception?)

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
                    expressionAttributeNames = mapOf("#a" to attribute.attribute)
                    if (value != null) {
                        updateExpression = "SET #a = :v, $EXPIRES_AT = :e"
                        expressionAttributeValues = mapOf(":v" to AttributeValue.B(value), ":e" to AttributeValue.N(expiresAt.epochSeconds.toString()))
                    } else {
                        updateExpression = "REMOVE #a"
                        conditionExpression = "attribute_exists($K)"
                    }
                    returnConsumedCapacity = ReturnConsumedCapacity.Total
                }
            Result(attribute, response.consumedCapacity?.capacityUnits ?: 0.0, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ConditionalCheckFailedException) {
            // an attribute removed from an item missing (expired): nothing to remove
            Result(attribute, 0.0, null)
        } catch (e: Exception) {
            Result(attribute, 0.0, e)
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

    companion object {
        private const val K = "k"
        private const val EXPIRES_AT = "expiresAt"
        private const val META = "meta"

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
    }
}
