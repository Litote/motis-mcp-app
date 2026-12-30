package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.createTable
import aws.sdk.kotlin.services.dynamodb.deleteTable
import aws.sdk.kotlin.services.dynamodb.model.AttributeDefinition
import aws.sdk.kotlin.services.dynamodb.model.BillingMode
import aws.sdk.kotlin.services.dynamodb.model.GlobalSecondaryIndex
import aws.sdk.kotlin.services.dynamodb.model.KeySchemaElement
import aws.sdk.kotlin.services.dynamodb.model.KeyType
import aws.sdk.kotlin.services.dynamodb.model.Projection
import aws.sdk.kotlin.services.dynamodb.model.ProjectionType
import aws.sdk.kotlin.services.dynamodb.model.ScalarAttributeType
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import org.litote.motis.mastodon.alerts.Alert
import org.litote.motis.mastodon.alerts.FollowedStop
import org.litote.motis.mastodon.alerts.FollowedTrain
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Against DynamoDB Local, when `DYNAMODB_LOCAL_ENDPOINT` is set (see DynamoDbSharedCacheTest): skipped otherwise. */
class DynamoDbAlertStoreTest {
    private val endpoint: String? = System.getenv("DYNAMODB_LOCAL_ENDPOINT")?.takeIf { it.isNotBlank() }

    /** A store on a table of its own, as infra/bot.tf makes it: the index holds the alerts of every account. */
    private fun withStore(block: suspend (DynamoDbAlertStore) -> Unit) {
        val endpoint = endpoint ?: return
        val table = "test-bot-alerts-${UUID.randomUUID()}"
        fun attribute(name: String, type: ScalarAttributeType) = AttributeDefinition { attributeName = name; attributeType = type }
        fun key(name: String, type: KeyType) = KeySchemaElement { attributeName = name; keyType = type }
        runBlocking {
            DynamoDbClient {
                region = "eu-west-3"
                endpointUrl = Url.parse(endpoint)
                credentialsProvider = StaticCredentialsProvider(Credentials("local", "local"))
            }.use { client ->
                client.createTable {
                    tableName = table
                    billingMode = BillingMode.PayPerRequest
                    attributeDefinitions =
                        listOf(
                            attribute("owner", ScalarAttributeType.S),
                            attribute("number", ScalarAttributeType.N),
                            attribute("due", ScalarAttributeType.S),
                            attribute("nextAt", ScalarAttributeType.N),
                        )
                    keySchema = listOf(key("owner", KeyType.Hash), key("number", KeyType.Range))
                    globalSecondaryIndexes =
                        listOf(
                            GlobalSecondaryIndex {
                                indexName = "due"
                                keySchema = listOf(key("due", KeyType.Hash), key("nextAt", KeyType.Range))
                                projection = Projection { projectionType = ProjectionType.All }
                            },
                        )
                }
                try {
                    block(DynamoDbAlertStore(client, table))
                } finally {
                    client.deleteTable { tableName = table }
                }
            }
        }
    }

    private val start: Instant = Instant.ofEpochSecond(1_800_000_000)

    private fun alert(acct: String, number: Int, nextAt: Long, createdAt: Instant = start): Alert =
        Alert(
            "test", acct, number, "s1", "fr", createdAt, start.plusSeconds(nextAt), start.plusSeconds(86_400),
            FollowedTrain("8414", "trip", "twin", FollowedStop("Paris", "p", 1, "Europe/Paris"), null, FollowedStop("Bordeaux", null, 2, null), announced = 5, sent = 1),
        )

    @Test
    fun `the alerts of an account are kept, replaced and deleted`() =
        withStore { store ->
            val alert = alert("alice", 1, 60)
            assertTrue(store.create(alert))
            // the number taken
            assertFalse(store.create(alert.copy(statusId = "s2")))
            store.create(alert("alice", 2, 30).copy(language = null))
            store.create(alert("bob", 1, 30))
            assertEquals(listOf(alert, alert("alice", 2, 30).copy(language = null)), store.of("test#alice"))
            assertEquals(3, store.count())
            store.update(alert.copy(nextAt = start.plusSeconds(120)))
            assertEquals(start.plusSeconds(120), store.of("test#alice").first().nextAt)
            store.delete(alert)
            // stopped while it was checked: not kept again
            store.update(alert)
            assertEquals(listOf(2), store.of("test#alice").map { it.number })
        }

    @Test
    fun `an alert having taken the number of another one is neither replaced nor deleted for it`() =
        withStore { store ->
            val before = alert("alice", 1, 60)
            val after = alert("alice", 1, 90, createdAt = start.plusSeconds(10))
            store.create(after)
            store.update(before)
            store.delete(before)
            assertEquals(listOf(after), store.of("test#alice"))
        }

    @Test
    fun `the alerts due, the oldest first`() =
        withStore { store ->
            listOf(alert("alice", 1, 60), alert("bob", 1, 30), alert("carol", 1, 61)).forEach { store.create(it) }
            assertEquals(listOf("bob", "alice"), store.due(start.plusSeconds(60), 10).map { it.acct })
            assertEquals(listOf("bob"), store.due(start.plusSeconds(60), 1).map { it.acct })
            assertEquals(emptyList(), store.due(start, 10))
        }
}
