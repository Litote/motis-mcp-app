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
 * notifications taken (`notif#…`), the cursors of the sweeps (`cursor#…`, value `v`) and the requests of each account
 * in an hour (`rate#…`, count `n`). DynamoDB deletes the expired items up to a few days late: their expiry is checked
 * when a notification is taken.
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

    override suspend fun release(key: String) {
        client.deleteItem {
            tableName = table
            this.key = mapOf(K to AttributeValue.S(key))
        }
    }

    override suspend fun increment(key: String, ttl: Duration): Long =
        client
            .updateItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                updateExpression = "ADD #n :one SET #e = :expiry"
                expressionAttributeNames = mapOf("#n" to N, "#e" to EXPIRES_AT)
                expressionAttributeValues = mapOf(":one" to AttributeValue.N("1"), ":expiry" to expiry(ttl))
                returnValues = ReturnValue.UpdatedNew
            }.attributes
            ?.get(N)
            ?.asN()
            ?.toLong() ?: 1L

    override suspend fun get(key: String): String? =
        client
            .getItem {
                tableName = table
                this.key = mapOf(K to AttributeValue.S(key))
                consistentRead = true
            }.item
            ?.get(V)
            ?.asS()

    override suspend fun put(key: String, value: String) {
        client.putItem {
            tableName = table
            item = mapOf(K to AttributeValue.S(key), V to AttributeValue.S(value))
        }
    }

    companion object {
        private const val K = "k"
        private const val V = "v"
        private const val N = "n"
        private const val EXPIRES_AT = "expiresAt"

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
