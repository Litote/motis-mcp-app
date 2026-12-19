package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.createTable
import aws.sdk.kotlin.services.dynamodb.model.AttributeDefinition
import aws.sdk.kotlin.services.dynamodb.model.BillingMode
import aws.sdk.kotlin.services.dynamodb.model.KeySchemaElement
import aws.sdk.kotlin.services.dynamodb.model.KeyType
import aws.sdk.kotlin.services.dynamodb.model.ResourceInUseException
import aws.sdk.kotlin.services.dynamodb.model.ScalarAttributeType
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Against DynamoDB Local, when `DYNAMODB_LOCAL_ENDPOINT` is set (see DynamoDbSharedCacheTest): skipped otherwise. */
class DynamoDbBotStoreTest {
    private val endpoint: String? = System.getenv("DYNAMODB_LOCAL_ENDPOINT")?.takeIf { it.isNotBlank() }

    private val clock =
        object : Clock() {
            var now: Instant = Instant.ofEpochSecond(1_800_000_000)

            override fun instant(): Instant = now

            override fun getZone(): ZoneId = ZoneId.of("UTC")

            override fun withZone(zone: ZoneId): Clock = this
        }

    private fun withStore(block: suspend (DynamoDbBotStore) -> Unit) {
        val endpoint = endpoint ?: return
        runBlocking {
            DynamoDbClient {
                region = "eu-west-3"
                endpointUrl = Url.parse(endpoint)
                credentialsProvider = StaticCredentialsProvider(Credentials("local", "local"))
            }.use { client ->
                try {
                    client.createTable {
                        tableName = TABLE
                        billingMode = BillingMode.PayPerRequest
                        attributeDefinitions = listOf(AttributeDefinition { attributeName = "k"; attributeType = ScalarAttributeType.S })
                        keySchema = listOf(KeySchemaElement { attributeName = "k"; keyType = KeyType.Hash })
                    }
                } catch (_: ResourceInUseException) {
                    // created by a previous run
                }
                block(DynamoDbBotStore(client, TABLE, clock))
            }
        }
    }

    @Test
    fun `a notification is taken once until it expires or is given back`() =
        withStore { store ->
            val key = "notif#test#${UUID.randomUUID()}"
            assertTrue(store.claim(key, Duration.ofHours(1)))
            assertFalse(store.claim(key, Duration.ofHours(1)))
            store.release(key)
            assertTrue(store.claim(key, Duration.ofHours(1)))
            clock.now = clock.now.plusSeconds(3601)
            // expired, not yet deleted by DynamoDB
            assertTrue(store.claim(key, Duration.ofHours(1)))
        }

    @Test
    fun `a key put is read until it expires or is given back, and put again when taken`() =
        withStore { store ->
            val key = "pref#image#test#${UUID.randomUUID()}"
            assertFalse(store.exists(key))
            store.put(key, Duration.ofHours(1))
            store.put(key, Duration.ofHours(1))
            assertTrue(store.exists(key))
            store.release(key)
            assertFalse(store.exists(key))
            store.put(key, Duration.ofHours(1))
            clock.now = clock.now.plusSeconds(3601)
            // expired, not yet deleted by DynamoDB
            assertFalse(store.exists(key))
        }

    @Test
    fun `the requests are counted, and a count given back`() =
        withStore { store ->
            val id = UUID.randomUUID()
            assertEquals(listOf(1L, 2L, 3L), (1..3).map { store.increment("rate#$id", Duration.ofHours(2)) })
            assertEquals(2L, store.increment("rate#$id", Duration.ofHours(2), -1))
        }

    private companion object {
        const val TABLE: String = "bot-state-test"
    }

    @Test
    fun `a value of the installation is read until it expires, and taken once`() =
        withStore { store ->
            val key = "install#state#${UUID.randomUUID()}"
            assertNull(store.get(key))
            store.put(key, "pending", Duration.ofMinutes(10))
            assertEquals("pending", store.get(key))
            assertEquals("pending", store.take(key))
            assertNull(store.take(key))
            assertNull(store.get(key))

            store.put(key, "expired", Duration.ofMinutes(10))
            clock.now = clock.now.plusSeconds(601)
            assertNull(store.get(key))
            assertNull(store.take(key))
        }
}
