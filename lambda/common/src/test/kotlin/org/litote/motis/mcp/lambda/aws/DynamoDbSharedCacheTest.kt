package org.litote.motis.mcp.lambda.aws

import org.litote.motis.mcp.cache.NoSharedCache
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
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Against DynamoDB Local, when `DYNAMODB_LOCAL_ENDPOINT` is set (e.g. `docker run -p 8000:8000 amazon/dynamodb-local`
 * and `DYNAMODB_LOCAL_ENDPOINT=http://localhost:8000`): skipped otherwise.
 */
class DynamoDbSharedCacheTest {
    private val endpoint: String? = System.getenv("DYNAMODB_LOCAL_ENDPOINT")?.takeIf { it.isNotBlank() }

    private val clock =
        object : Clock {
            var now: Instant = Instant.fromEpochSeconds(1_800_000_000)

            override fun now(): Instant = now
        }

    private fun withClient(block: suspend (DynamoDbClient) -> Unit) {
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
                block(client)
            }
        }
    }

    // DynamoDB Local answers slower than DynamoDB in the region
    private fun cache(client: DynamoDbClient, namespace: String = "https://api.transitous.org", maxBytes: Int = 100) =
        DynamoDbSharedCache(client, TABLE, namespace, readTimeout = 5.seconds, maxBytes = maxBytes, clock = clock)

    @Test
    fun `a value is read until it expires, by the instances of the same server`() =
        withClient { client ->
            val key = "geocode:${System.nanoTime()}"
            val value = byteArrayOf(1, 2, 3)

            cache(client).warmUp()
            assertNull(cache(client).get(key))
            cache(client).put(key, value, 7.days)

            assertContentEquals(value, cache(client).get(key)?.bytes)
            assertEquals(7.days, cache(client).get(key)?.ttl)
            assertNull(cache(client, namespace = "https://motis.example.org").get(key))
            // deleted late by DynamoDB: checked when read
            clock.now += 7.days
            assertNull(cache(client).get(key))
        }

    @Test
    fun `a value too large is not written`() =
        withClient { client ->
            val key = "geocode:${System.nanoTime()}"

            cache(client, maxBytes = 2).put(key, byteArrayOf(1, 2, 3), 7.days)

            assertNull(cache(client).get(key))
        }

    @Test
    fun `an unreachable DynamoDB is a miss, its writes lost without failing`() =
        runBlocking {
            DynamoDbClient {
                region = "eu-west-3"
                endpointUrl = Url.parse("http://127.0.0.1:1")
                credentialsProvider = StaticCredentialsProvider(Credentials("local", "local"))
            }.use { client ->
                val cache = cache(client)

                cache.warmUp()
                cache.put("geocode:a", byteArrayOf(1), 7.days)
                assertNull(cache.get("geocode:a"))
            }
        }

    @Test
    fun `beyond the requests running at most, a request is a miss without being sent`() =
        runBlocking {
            DynamoDbClient {
                region = "eu-west-3"
                endpointUrl = Url.parse("http://127.0.0.1:1")
                credentialsProvider = StaticCredentialsProvider(Credentials("local", "local"))
            }.use { client ->
                val cache = DynamoDbSharedCache(client, TABLE, "https://api.transitous.org", maxInFlight = 0)

                assertNull(cache.get("geocode:a"))
            }
        }

    @Test
    fun `without a shared cache, nothing is kept`() =
        runBlocking {
            NoSharedCache.put("geocode:a", byteArrayOf(1), 7.days)
            assertNull(NoSharedCache.get("geocode:a"))
        }

    private companion object {
        const val TABLE: String = "response-cache-test"
    }
}
