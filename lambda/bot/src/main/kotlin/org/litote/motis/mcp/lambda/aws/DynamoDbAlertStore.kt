package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.deleteItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.model.ConditionalCheckFailedException
import aws.sdk.kotlin.services.dynamodb.model.Select
import aws.sdk.kotlin.services.dynamodb.putItem
import aws.sdk.kotlin.services.dynamodb.query
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.serialization.json.Json
import org.litote.motis.mastodon.alerts.Alert
import org.litote.motis.mastodon.alerts.AlertContent
import org.litote.motis.mastodon.alerts.AlertStore
import java.time.Instant

/**
 * The alerts in the DynamoDB table [table] (infra/bot.tf): an item each, by its account (partition key `owner`) then its
 * number (sort key `number`), and by the time of its next check in the index `due` (a single partition, sorted by
 * `nextAt`), which may be a second behind: an alert already checked is read again by the next tick at worst, its
 * messages sent once ([org.litote.motis.mastodon.alerts.AlertRunner]). TTL attribute `expiresAt`.
 */
class DynamoDbAlertStore(private val client: DynamoDbClient, private val table: String) : AlertStore {
    private val json: Json = Json { ignoreUnknownKeys = true }

    private fun string(value: String): AttributeValue = AttributeValue.S(value)

    private fun number(value: Long): AttributeValue = AttributeValue.N(value.toString())

    private fun item(alert: Alert): Map<String, AttributeValue> =
        buildMap {
            put(OWNER, string(alert.owner))
            put(NUMBER, number(alert.number.toLong()))
            put(BOT, string(alert.bot))
            put(ACCT, string(alert.acct))
            put(STATUS, string(alert.statusId))
            alert.language?.takeIf { it.isNotEmpty() }?.let { put(LANGUAGE, string(it)) }
            put(CREATED_AT, number(alert.createdAt.epochSecond))
            put(DUE, string(DUE_PARTITION))
            put(NEXT_AT, number(alert.nextAt.epochSecond))
            put(EXPIRES_AT, number(alert.expiresAt.epochSecond))
            put(CONTENT, string(json.encodeToString(AlertContent.serializer(), alert.content)))
        }

    private fun alert(item: Map<String, AttributeValue>): Alert {
        fun string(name: String): String = item.getValue(name).asS()

        fun instant(name: String): Instant = Instant.ofEpochSecond(item.getValue(name).asN().toLong())
        return Alert(
            bot = string(BOT),
            acct = string(ACCT),
            number = item.getValue(NUMBER).asN().toInt(),
            statusId = string(STATUS),
            language = item[LANGUAGE]?.asS(),
            createdAt = instant(CREATED_AT),
            nextAt = instant(NEXT_AT),
            expiresAt = instant(EXPIRES_AT),
            content = json.decodeFromString(AlertContent.serializer(), string(CONTENT)),
        )
    }

    private suspend fun ifKept(write: suspend () -> Unit): Boolean =
        try {
            write()
            true
        } catch (_: ConditionalCheckFailedException) {
            false
        }

    override suspend fun create(alert: Alert): Boolean =
        ifKept {
            client.putItem {
                tableName = table
                item = item(alert)
                conditionExpression = "attribute_not_exists(#o)"
                expressionAttributeNames = mapOf("#o" to OWNER)
            }
        }

    override suspend fun update(alert: Alert) {
        ifKept {
            client.putItem {
                tableName = table
                item = item(alert)
                conditionExpression = SAME
                expressionAttributeNames = mapOf("#c" to CREATED_AT)
                expressionAttributeValues = mapOf(":c" to number(alert.createdAt.epochSecond))
            }
        }
    }

    override suspend fun delete(alert: Alert) {
        ifKept {
            client.deleteItem {
                tableName = table
                key = mapOf(OWNER to string(alert.owner), NUMBER to number(alert.number.toLong()))
                conditionExpression = SAME
                expressionAttributeNames = mapOf("#c" to CREATED_AT)
                expressionAttributeValues = mapOf(":c" to number(alert.createdAt.epochSecond))
            }
        }
    }

    // a few alerts by account: a single page
    override suspend fun of(owner: String): List<Alert> =
        client
            .query {
                tableName = table
                consistentRead = true
                keyConditionExpression = "#o = :o"
                expressionAttributeNames = mapOf("#o" to OWNER)
                expressionAttributeValues = mapOf(":o" to string(owner))
            }.items
            .orEmpty()
            .map(::alert)

    override suspend fun due(now: Instant, limit: Int): List<Alert> =
        client
            .query {
                tableName = table
                indexName = DUE
                keyConditionExpression = "#d = :d AND #n <= :now"
                expressionAttributeNames = mapOf("#d" to DUE, "#n" to NEXT_AT)
                expressionAttributeValues = mapOf(":d" to string(DUE_PARTITION), ":now" to number(now.epochSecond))
                this.limit = limit
            }.items
            .orEmpty()
            .map(::alert)

    // the alerts of all the accounts are bounded (AlertLimits): a single page
    override suspend fun count(): Int =
        client
            .query {
                tableName = table
                indexName = DUE
                select = Select.Count
                keyConditionExpression = "#d = :d"
                expressionAttributeNames = mapOf("#d" to DUE)
                expressionAttributeValues = mapOf(":d" to string(DUE_PARTITION))
            }.count

    companion object {
        private const val OWNER: String = "owner"
        private const val NUMBER: String = "number"
        private const val BOT: String = "bot"
        private const val ACCT: String = "acct"
        private const val STATUS: String = "status"
        private const val LANGUAGE: String = "language"
        private const val CREATED_AT: String = "createdAt"

        /** The index of the alerts by their next check, and its partition key. */
        private const val DUE: String = "due"
        private const val DUE_PARTITION: String = "1"
        private const val NEXT_AT: String = "nextAt"
        private const val EXPIRES_AT: String = "expiresAt"
        private const val CONTENT: String = "content"

        /** The alert kept is the one written: neither stopped meanwhile, nor its number given to another one. */
        private const val SAME: String = "#c = :c"

        fun create(table: String, region: String, endpoint: String? = null): DynamoDbAlertStore =
            DynamoDbAlertStore(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                },
                table,
            )
    }
}
