package org.litote.motis.mcp.lambda.aws

import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.ServerStores
import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import org.litote.motis.mcp.realtime.sncf.SncfTrainReader
import org.litote.motis.mcp.realtime.sncf.SncfTrainStore
import org.litote.motis.mcp.reports.ErrorReports
import org.litote.motis.mcp.reports.LogReportSink
import org.litote.motis.mcp.reports.ReportSink

/**
 * Where the Lambda keeps what outlives a tool call, read from the environment, in the AWS [region] with the default
 * AWS credentials:
 * - [cityStationsTable]: the DynamoDB table of the stations of the journeys between cities, null to keep them in memory;
 * - [responseCacheTable]: the DynamoDB table of the responses of MOTIS shared by the instances, null for none; its
 *   geocodings are kept until [dataUpdate], the daily switch of the MOTIS server to the data it imported (that of
 *   Transitous by default with it, else 6 hours);
 * - [sncfTrainsTable]: the DynamoDB table of the real time of the SNCF train by train, written by the refresh function
 *   with the feeds (the state of the trains it wrote kept there too) and read by the tool calls, null to download the
 *   feeds in the tool calls;
 * - [reportsBucket]: the S3 bucket of the problems reported from the views and the web chat (`reports/`), null to log
 *   them, and of the unexpected errors (`errors/`, [installErrorReports]).
 *
 * [dynamoDbEndpoint], [s3Endpoint] and [ssmEndpoint] replace the endpoints of the region, e.g. DynamoDB Local or a mock of
 * S3 or of SSM (the configurations of the Mastodon bots).
 */
data class AwsConfig(
    val region: String? = null,
    val cityStationsTable: String? = null,
    val responseCacheTable: String? = null,
    val dataUpdate: DataUpdate? = null,
    val sncfTrainsTable: String? = null,
    val reportsBucket: String? = null,
    val dynamoDbEndpoint: String? = null,
    val s3Endpoint: String? = null,
    val ssmEndpoint: String? = null,
) {
    init {
        // checked here, with the other settings: a usage error rather than a failure of the first tool call
        require(cityStationsTable == null || region != null) { "AWS_REGION is required with MOTIS_CITY_STATIONS_TABLE" }
        require(responseCacheTable == null || region != null) { "AWS_REGION is required with MOTIS_RESPONSE_CACHE_TABLE" }
        require(sncfTrainsTable == null || region != null) { "AWS_REGION is required with MOTIS_SNCF_TRAINS_TABLE" }
        require(reportsBucket == null || region != null) { "AWS_REGION is required with MOTIS_REPORTS_BUCKET" }
    }

    /** Store of the trains of the SNCF in [sncfTrainsTable], null without it. */
    fun sncfTrainStore(): SncfTrainStore? = sncfTrainsTable?.let { DynamoDbSncfTrainStore.create(it, checkNotNull(region), dynamoDbEndpoint) }

    /**
     * The stores of the server: create them once, shared by the server instances. The responses of MOTIS are kept
     * under [motisBaseUrl] (a table may serve several MOTIS servers).
     */
    fun stores(motisBaseUrl: String): ServerStores =
        ServerStores(
            sharedCache =
                responseCacheTable?.let { DynamoDbSharedCache.create(it, namespace = motisBaseUrl, region = checkNotNull(region), endpoint = dynamoDbEndpoint) }
                    ?: NoSharedCache,
            dataUpdate = dataUpdate ?: DataUpdate.TRANSITOUS.takeIf { MotisMcpConfig.isTransitous(motisBaseUrl) },
            cityStations =
                cityStationsTable?.let { DynamoDbCityStationsStore.create(it, checkNotNull(region), dynamoDbEndpoint) }
                    ?: InMemoryCityStationsStore(),
            sncfTrains = sncfTrainsTable?.let { SncfTrainReader(DynamoDbSncfTrainStore.createForReads(it, checkNotNull(region), dynamoDbEndpoint)) },
            reports = reportsBucket?.let { s3ReportSink(it, S3ReportSink.REPORTS_PREFIX) } ?: LogReportSink,
        )

    /**
     * Installs the reports of the unexpected errors of the function ([ErrorReports.current]), from [source] (`server`,
     * `bot`, `feeds`), kept in [reportsBucket]: none without it, the errors are in the logs.
     */
    fun installErrorReports(source: String, motisBaseUrl: String) {
        ErrorReports.current = ErrorReports(reportsBucket?.let { s3ReportSink(it, S3ReportSink.ERRORS_PREFIX) }, motisBaseUrl, source)
    }

    /** The reports in [bucket]: its client created at the first report, rare, rather than at the start of the instance. */
    private fun s3ReportSink(bucket: String, prefix: String): ReportSink {
        val sink by lazy { S3ReportSink(s3Client(checkNotNull(region), s3Endpoint), bucket, prefix) }
        return ReportSink { report, screenshot -> sink.store(report, screenshot) }
    }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AwsConfig {
            fun value(name: String): String? = env[name]?.takeIf { it.isNotBlank() }
            return AwsConfig(
                region = value("AWS_REGION") ?: value("AWS_DEFAULT_REGION"),
                cityStationsTable = value("MOTIS_CITY_STATIONS_TABLE"),
                responseCacheTable = value("MOTIS_RESPONSE_CACHE_TABLE"),
                dataUpdate = value("MOTIS_DATA_UPDATE_TIME")?.let(DataUpdate::parse),
                sncfTrainsTable = value("MOTIS_SNCF_TRAINS_TABLE"),
                reportsBucket = value("MOTIS_REPORTS_BUCKET"),
                dynamoDbEndpoint = value("AWS_ENDPOINT_URL_DYNAMODB"),
                s3Endpoint = value("AWS_ENDPOINT_URL_S3"),
                ssmEndpoint = value("AWS_ENDPOINT_URL_SSM"),
            )
        }
    }
}
