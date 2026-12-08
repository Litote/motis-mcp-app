package org.litote.motis.mcp.lambda.aws

import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AwsConfigTest {
    private val baseUrl = "https://api.transitous.org/"

    @Test
    fun `without AWS settings, everything is kept in the process`() {
        val config = AwsConfig.fromEnv(emptyMap())
        assertEquals(AwsConfig(), config)
        val stores = config.stores(baseUrl)
        assertSame(NoSharedCache, stores.sharedCache)
        assertTrue(stores.cityStations is InMemoryCityStationsStore)
        assertNull(stores.sncfFeeds)
        assertNull(config.sncfFeedStore())
        assertNull(config.sncfTrainStore())
    }

    @Test
    fun `the region is AWS_REGION, else AWS_DEFAULT_REGION`() {
        assertEquals("eu-west-3", AwsConfig.fromEnv(mapOf("AWS_REGION" to "eu-west-3", "AWS_DEFAULT_REGION" to "eu-west-1")).region)
        assertEquals("eu-west-1", AwsConfig.fromEnv(mapOf("AWS_REGION" to " ", "AWS_DEFAULT_REGION" to "eu-west-1")).region)
    }

    @Test
    fun `the stations of the journeys between cities are in DynamoDB with a table`() {
        val table = "MOTIS_CITY_STATIONS_TABLE" to "motis-mcp-app-city-stations"
        val inRegion = AwsConfig.fromEnv(mapOf(table, "AWS_REGION" to "eu-west-3"))
        assertEquals("motis-mcp-app-city-stations", inRegion.cityStationsTable)
        assertTrue(inRegion.stores(baseUrl).cityStations is DynamoDbCityStationsStore)
        val local = AwsConfig.fromEnv(mapOf(table, "AWS_REGION" to "eu-west-3", "AWS_ENDPOINT_URL_DYNAMODB" to "http://localhost:8000"))
        assertEquals("http://localhost:8000", local.dynamoDbEndpoint)
        assertTrue(local.stores(baseUrl).cityStations is DynamoDbCityStationsStore)

        val error = assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf(table)) }
        assertEquals("AWS_REGION is required with MOTIS_CITY_STATIONS_TABLE", error.message)
    }

    @Test
    fun `the responses of MOTIS are shared by the instances only with a DynamoDB table`() {
        val table = "MOTIS_RESPONSE_CACHE_TABLE" to "motis-mcp-app-response-cache"
        val inRegion = AwsConfig.fromEnv(mapOf(table, "AWS_REGION" to "eu-west-3"))
        assertEquals("motis-mcp-app-response-cache", inRegion.responseCacheTable)
        assertTrue(inRegion.stores(baseUrl).sharedCache is DynamoDbSharedCache)

        val error = assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf(table)) }
        assertEquals("AWS_REGION is required with MOTIS_RESPONSE_CACHE_TABLE", error.message)
    }

    @Test
    fun `the SNCF feeds are read from the S3 bucket where they are refreshed`() {
        val stored =
            AwsConfig.fromEnv(
                mapOf("MOTIS_SNCF_FEEDS_BUCKET" to "feeds", "AWS_REGION" to "eu-west-3", "AWS_ENDPOINT_URL_S3" to "http://localhost:9090"),
            )
        assertEquals("feeds", stored.sncfFeedsBucket)
        assertEquals("http://localhost:9090", stored.s3Endpoint)
        assertTrue(stored.sncfFeedStore() is S3FeedStore)
        assertTrue(stored.stores(baseUrl).sncfFeeds is S3FeedStore)

        val error = assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf("MOTIS_SNCF_FEEDS_BUCKET" to "feeds")) }
        assertEquals("AWS_REGION is required with MOTIS_SNCF_FEEDS_BUCKET", error.message)
    }

    @Test
    fun `the SNCF trains are written to the DynamoDB table with a table`() {
        val config = AwsConfig.fromEnv(mapOf("MOTIS_SNCF_TRAINS_TABLE" to "trains", "AWS_REGION" to "eu-west-3"))
        assertEquals("trains", config.sncfTrainsTable)
        assertTrue(config.sncfTrainStore() is DynamoDbSncfTrainStore)

        val error = assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf("MOTIS_SNCF_TRAINS_TABLE" to "trains")) }
        assertEquals("AWS_REGION is required with MOTIS_SNCF_TRAINS_TABLE", error.message)
    }

    @Test
    fun `the problems reported are written to the S3 bucket, else logged`() {
        val stored = AwsConfig.fromEnv(mapOf("MOTIS_REPORTS_BUCKET" to "reports", "AWS_REGION" to "eu-west-3"))
        assertEquals("reports", stored.reportsBucket)
        stored.stores(baseUrl)

        val error = assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf("MOTIS_REPORTS_BUCKET" to "reports")) }
        assertEquals("AWS_REGION is required with MOTIS_REPORTS_BUCKET", error.message)
    }

    @Test
    fun `the data of Transitous are switched daily at half past five in Berlin, of another server when configured`() {
        assertEquals(DataUpdate.TRANSITOUS, AwsConfig.fromEnv(emptyMap()).stores(baseUrl).dataUpdate)
        assertNull(AwsConfig.fromEnv(emptyMap()).stores("https://motis.example.org").dataUpdate)
        assertEquals(
            DataUpdate(LocalTime.of(3, 0), ZoneId.of("UTC")),
            AwsConfig.fromEnv(mapOf("MOTIS_DATA_UPDATE_TIME" to "03:00 UTC")).stores("https://motis.example.org").dataUpdate,
        )
        assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf("MOTIS_DATA_UPDATE_TIME" to "3h")) }
        assertFailsWith<IllegalArgumentException> { AwsConfig.fromEnv(mapOf("MOTIS_DATA_UPDATE_TIME" to "03:00 Mars/Olympus")) }
    }
}
