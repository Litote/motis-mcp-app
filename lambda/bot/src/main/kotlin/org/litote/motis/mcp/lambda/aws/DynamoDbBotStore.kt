package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.deleteItem
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.model.ConditionalCheckFailedException
import aws.sdk.kotlin.services.dynamodb.model.ReturnValue
import aws.sdk.kotlin.services.dynamodb.putItem
import aws.sdk.kotlin.services.dynamodb.updateItem
import aws.smithy.kotlin.runtime.net.url.Url
import org.litote.motis.mastodon.BotStore
import java.time.Clock
import java.time.Duration

/**
 * The state of the bots in the DynamoDB table [table] (partition key `k`, string; TTL attribute `expiresAt`): the
 * notifications taken (`notif#…`), the requests of each account in an hour (`rate#…`, count `n`) and the images of a
 * bot in a window (`media#…`, count `n`), and the accounts asking replies without images (`pref#text#…`). DynamoDB deletes
 * the expired items up to a few days late: their expiry is checked when a notification is taken, and when a key is read.
 */
class DynamoDbBotStore(
    private val client: DynamoDbClient,
    private val table: String,
    private val clock: Clock = Clock.systemUTC(),
) : BotStore {
    private fun now(): Long = clock.instant().epochSecond

    private fun expiry(ttl: Duration): AttributeValue = AttributeValue.N((now() + ttl.seconds).toString())

    override suspend fun claim(key: String, ttl: Duration): Boolean =
        try {
            client.putItem {
                tableName = table
                item = mapOf(K to AttributeValue.S(key), EXPIRES_AT to expiry(ttl))
                conditionExpression = "attribute_not_exists(#k) OR #e < :now"
                expressionAttributeNames = mapOf("#k" to K, "#e" to EXPIRES_AT)
                expressionAttributeValues = mapOf(":now" to AttributeValue.N(now().toString()))
            }
            true
        } catch (_: ConditionalCheckFailedException) {
            false
        }

    override suspend fun exists(key: String): Boolean {
        val item =
            client.getItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                consistentRead = true
            }.item ?: return false
        val expiresAt = item[EXPIRES_AT]?.asN()?.toLongOrNull() ?: return true
        return expiresAt >= now()
    }

    override suspend fun put(key: String, ttl: Duration) {
        client.putItem {
            tableName = table
            item = mapOf(K to AttributeValue.S(key), EXPIRES_AT to expiry(ttl))
        }
    }

    override suspend fun release(key: String) {
        client.deleteItem {
            tableName = table
            this.key = mapOf(K to AttributeValue.S(key))
        }
    }

    override suspend fun increment(key: String, ttl: Duration, delta: Long): Long =
        client
            .updateItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                updateExpression = "ADD #n :delta SET #e = :expiry"
                expressionAttributeNames = mapOf("#n" to N, "#e" to EXPIRES_AT)
                expressionAttributeValues = mapOf(":delta" to AttributeValue.N(delta.toString()), ":expiry" to expiry(ttl))
                returnValues = ReturnValue.UpdatedNew
            }.attributes
            ?.get(N)
            ?.asN()
            ?.toLong() ?: delta

    companion object {
        private const val K: String = "k"
        private const val N: String = "n"
        private const val EXPIRES_AT: String = "expiresAt"

        fun create(table: String, region: String, endpoint: String? = null): DynamoDbBotStore =
            DynamoDbBotStore(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                },
                table,
            )
    }
}
