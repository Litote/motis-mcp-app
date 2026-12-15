package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.createTable
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeDefinition
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.model.BillingMode
import aws.sdk.kotlin.services.dynamodb.model.KeySchemaElement
import aws.sdk.kotlin.services.dynamodb.model.KeyType
import aws.sdk.kotlin.services.dynamodb.model.ResourceInUseException
import aws.sdk.kotlin.services.dynamodb.model.ScalarAttributeType
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.realtime.sncf.SncfTrainAttribute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Against DynamoDB Local, when `DYNAMODB_LOCAL_ENDPOINT` is set (e.g. `docker run -p 8000:8000 amazon/dynamodb-local`
 * and `DYNAMODB_LOCAL_ENDPOINT=http://localhost:8000`): skipped otherwise.
 */
class DynamoDbSncfTrainStoreTest {
    private val endpoint: String? = System.getenv("DYNAMODB_LOCAL_ENDPOINT")?.takeIf { it.isNotBlank() }

    private fun withStore(block: suspend (DynamoDbSncfTrainStore, DynamoDbClient) -> Unit) {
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
                block(DynamoDbSncfTrainStore(client, TABLE), client)
            }
        }
    }

    private suspend fun DynamoDbClient.item(key: String): Map<String, AttributeValue>? = getItem { tableName = TABLE; this.key = mapOf("k" to AttributeValue.S(key)) }.item

    @Test
    fun `the attributes of the feeds are written apart in the item of a train, removed alone, and the time of a feed in meta`() =
        withStore { store, client ->
            val train = "train#${System.nanoTime()}"
            val expiresAt = Instant.fromEpochSeconds(1_800_000_000)

            val written =
                store.write(
                    mapOf(SncfTrainAttribute(train, "tu") to byteArrayOf(1), SncfTrainAttribute(train, "tr") to byteArrayOf(2)),
                    emptySet(),
                    expiresAt,
                )
            assertTrue(written.failed.isEmpty(), written.error)
            assertTrue(written.units > 0)

            store.write(emptyMap(), setOf(SncfTrainAttribute(train, "tu")), expiresAt)
            val item = client.item(train)!!
            assertNull(item["tu"])
            assertNull(item["tuExp"])
            assertEquals(listOf<Byte>(2), DynamoDbSncfTrainStore.inflate(item.getValue("tr").asB()).toList())
            assertEquals("1800000000", item.getValue("trExp").asN())
            // the item outlives its attributes
            assertEquals("1800003600", item.getValue("expiresAt").asN())

            val feed = "trAt${System.nanoTime()}"
            store.writeFeedTime(feed, Instant.fromEpochSeconds(1_799_999_990))
            assertEquals("1799999990", client.item("meta")!!.getValue(feed).asN())
            // an earlier feed, of a refresh overlapping: the time does not go back
            store.writeFeedTime(feed, Instant.fromEpochSeconds(1_799_999_930))
            assertEquals("1799999990", client.item("meta")!!.getValue(feed).asN())
        }

    @Test
    fun `an attribute removed from a missing item does not create it`() =
        withStore { store, client ->
            val train = "train#${System.nanoTime()}"

            val removed = store.write(emptyMap(), setOf(SncfTrainAttribute(train, "tu")), Instant.fromEpochSeconds(1_800_000_000))

            assertTrue(removed.failed.isEmpty(), removed.error)
            assertNull(client.item(train))
        }

    @Test
    fun `one write of a feed at a time, until its end or its lease, in the same generation of the table`() =
        withStore { store, client ->
            val feed = "tu${System.nanoTime()}"
            val now = Instant.fromEpochSeconds(1_800_000_000)

            val generation = assertNotNull(store.begin(feed, now, now + 60.seconds))
            assertNull(store.begin(feed, now + 10.seconds, now + 70.seconds))
            assertEquals("1800000060", client.item("meta")!!.getValue("${feed}Lock").asN())

            store.end(feed, now + 60.seconds)
            assertNull(client.item("meta")!!["${feed}Lock"])
            assertEquals(generation, store.begin(feed, now + 10.seconds, now + 70.seconds))
            // a write killed: the next one starts past its lease, the end of the first one then changing nothing
            assertEquals(generation, store.begin(feed, now + 71.seconds, now + 131.seconds))
            store.end(feed, now + 70.seconds)
            assertEquals("1800000131", client.item("meta")!!.getValue("${feed}Lock").asN())
        }

    @Test
    fun `a value deflated is inflated back, smaller when repetitive`() {
        val value = "6201;87686006;2026-12-08T10:00:00Z;+5;".repeat(20).encodeToByteArray()

        val deflated = DynamoDbSncfTrainStore.deflate(value)

        assertTrue(deflated.size < value.size / 4, "${deflated.size}")
        assertEquals(value.toList(), DynamoDbSncfTrainStore.inflate(deflated).toList())
        assertEquals(listOf<Byte>(), DynamoDbSncfTrainStore.inflate(DynamoDbSncfTrainStore.deflate(byteArrayOf())).toList())
    }

    @Test
    fun `the items read are inflated, an attribute past its expiry left out, an item missing absent, the times of the feeds from meta`() =
        withStore { store, _ ->
            val train = "train#${System.nanoTime()}"
            val feed = "tr${System.nanoTime()}"
            store.write(mapOf(SncfTrainAttribute(train, "tu") to byteArrayOf(1, 2, 3)), emptySet(), Instant.fromEpochSeconds(1_800_000_000))
            store.write(mapOf(SncfTrainAttribute(train, "tr") to byteArrayOf(4)), emptySet(), Instant.fromEpochSeconds(1_700_000_000))
            store.writeFeedTime("${feed}At", Instant.fromEpochSeconds(1_750_000_000))

            val read = store.read(listOf(train, "train#missing${System.nanoTime()}", "meta"), Instant.fromEpochSeconds(1_750_000_000))

            assertEquals(setOf(SncfTrainAttribute(train, "tu")), read.attributes.keys)
            assertEquals(listOf<Byte>(1, 2, 3), read.attributes.values.single().toList())
            assertEquals(Instant.fromEpochSeconds(1_750_000_000), read.feedTimes["${feed}At"])
            assertTrue(read.feedTimes.keys.all { it.endsWith("At") })
        }

    @Test
    fun `the state of a feed is kept deflated in an item of its own, without expiry, missing before its first write`() =
        withStore { store, client ->
            val feed = "tu${System.nanoTime()}"
            assertNull(store.readState(feed))
            val state = "train#6201;tu;123456789;1800000000;".repeat(1000).encodeToByteArray()

            val units = store.writeState(feed, state)

            val item = assertNotNull(client.item("state#$feed"))
            assertNull(item["expiresAt"])
            assertTrue(item.getValue("s").asB().size < state.size / 10, "${item.getValue("s").asB().size}")
            val read = assertNotNull(store.readState(feed))
            assertEquals(state.toList(), read.bytes.toList())
            assertTrue(units >= 1.0 && read.units >= 1.0, "$units, ${read.units}")
            store.writeState(feed, byteArrayOf(1))
            assertEquals(listOf<Byte>(1), store.readState(feed)!!.bytes.toList())
        }

    private companion object {
        const val TABLE: String = "sncf-trains-test"
    }
}
