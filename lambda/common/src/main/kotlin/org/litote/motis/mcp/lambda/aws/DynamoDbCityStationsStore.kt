package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.putItem
import aws.smithy.kotlin.runtime.net.url.Url
import org.litote.motis.mcp.cities.CityStations
import org.litote.motis.mcp.cities.CityStationsStore
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Stations kept in the DynamoDB table [table] (partition key `pair`, string), shared by the Lambda instances. The
 * pairs not discovered again for [retention] are deleted by the TTL of the table (attribute `expiresAt`).
 */
class DynamoDbCityStationsStore(
    private val client: DynamoDbClient,
    private val table: String,
    private val retention: Duration = 30.days,
) : CityStationsStore {
    override suspend fun get(key: String): CityStations? =
        client
            .getItem {
                tableName = table
                this.key = mapOf(PAIR to AttributeValue.S(key))
            }.item
            ?.let { item ->
                CityStations(
                    from = item.stopIds(FROM),
                    to = item.stopIds(TO),
                    discoveredAt = Instant.fromEpochSeconds(item.getValue(DISCOVERED_AT).asN().toLong()),
                )
            }

    override suspend fun put(key: String, stations: CityStations) {
        client.putItem {
            tableName = table
            item =
                mapOf(
                    PAIR to AttributeValue.S(key),
                    FROM to AttributeValue.L(stations.from.map { AttributeValue.S(it) }),
                    TO to AttributeValue.L(stations.to.map { AttributeValue.S(it) }),
                    DISCOVERED_AT to AttributeValue.N(stations.discoveredAt.epochSeconds.toString()),
                    EXPIRES_AT to AttributeValue.N((stations.discoveredAt.epochSeconds + retention.inWholeSeconds).toString()),
                )
        }
    }

    private fun Map<String, AttributeValue>.stopIds(name: String): List<String> = get(name)?.asL()?.map { it.asS() }.orEmpty()

    companion object {
        private const val PAIR: String = "pair"
        private const val FROM: String = "from"
        private const val TO: String = "to"
        private const val DISCOVERED_AT: String = "discoveredAt"
        private const val EXPIRES_AT: String = "expiresAt"

        /**
         * Client of the AWS [region], with the default credentials (environment variables on Lambda, else profile).
         * [endpoint]: another endpoint than the one of the region, e.g. DynamoDB Local.
         */
        fun create(table: String, region: String, endpoint: String? = null): DynamoDbCityStationsStore =
            DynamoDbCityStationsStore(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                },
                table,
            )
    }
}
