package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.NoSuchKey
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.withTimeoutOrNull
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.FeedStoreTimeoutException
import org.litote.motis.mcp.realtime.StoredFeed
import org.litote.motis.mcp.reports.ProblemReport
import org.litote.motis.mcp.reports.ReportSink
import org.litote.motis.mcp.reports.Screenshot
import org.litote.motis.mcp.reports.toJson
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Feeds in the S3 [bucket]: the time they were written is their `Last-Modified`. A read without an answer within
 * [readTimeout] fails with a [FeedStoreTimeoutException], leaving the rest of the timeout of its load to the download
 * of the feed (see `SncfFeedReader`).
 */
class S3FeedStore(
    private val client: S3Client,
    private val bucket: String,
    private val readTimeout: Duration = READ_TIMEOUT,
) : FeedStore {
    override suspend fun read(key: String): StoredFeed? =
        // a list: a missing feed (null) is not a timeout
        (withTimeoutOrNull(readTimeout) { listOfNotNull(readNow(key)) } ?: throw FeedStoreTimeoutException(readTimeout)).firstOrNull()

    private suspend fun readNow(key: String): StoredFeed? =
        try {
            val request =
                GetObjectRequest {
                    bucket = this@S3FeedStore.bucket
                    this.key = key
                }
            client.getObject(request) { response ->
                StoredFeed(
                    bytes = checkNotNull(response.body) { "no body" }.toByteArray(),
                    writtenAt = Instant.fromEpochSeconds(checkNotNull(response.lastModified) { "no Last-Modified" }.epochSeconds),
                )
            }
        } catch (e: NoSuchKey) {
            null
        }

    override suspend fun write(key: String, bytes: ByteArray) {
        client.putObject {
            bucket = this@S3FeedStore.bucket
            this.key = key
            body = ByteStream.fromBytes(bytes)
            contentType = "application/octet-stream"
        }
    }

    companion object {
        /** Bound of a read: a feed of about 1 MB in the region, read in less than 100 ms. */
        val READ_TIMEOUT: Duration = 1.seconds

        /** Store of the [bucket] of the AWS [region] (see [s3Client]): a slow S3 fails the read, which the tool calls replace by the download of the feed. */
        fun create(bucket: String, region: String, endpoint: String? = null): S3FeedStore = S3FeedStore(s3Client(region, endpoint), bucket)
    }
}

/**
 * S3 client of the AWS [region], with the default AWS credentials. [endpoint] replaces the endpoint of the region
 * (path-style addressing), e.g. a mock of S3. Its timeouts are short (defaults of 10 or 30 seconds): the objects are
 * small, and a slow S3 must not hold a tool call.
 */
fun s3Client(region: String, endpoint: String? = null): S3Client =
    S3Client {
        this.region = region
        endpoint?.let {
            endpointUrl = Url.parse(it)
            forcePathStyle = true
        }
        // a checksum only when the operation requires one: a plain body rather than an aws-chunked one
        requestChecksumCalculation = RequestHttpChecksumConfig.WHEN_REQUIRED
        httpClient {
            connectTimeout = 1.seconds
            connectionAcquireTimeout = 1.seconds
            socketReadTimeout = 2.seconds
            socketWriteTimeout = 5.seconds
        }
    }

/**
 * The reports in the S3 [bucket], one JSON object each, `reports/yyyy/MM/dd/<id>.json`, and its image next to it,
 * `reports/yyyy/MM/dd/<id>.<jpg|png|webp>` (written first: a report never names a missing image).
 */
class S3ReportSink(private val client: S3Client, private val bucket: String) : ReportSink {
    override suspend fun store(report: ProblemReport, screenshot: Screenshot?) {
        screenshot?.let { image ->
            client.putObject {
                bucket = this@S3ReportSink.bucket
                key = key(report, image.extension)
                body = ByteStream.fromBytes(image.bytes)
                contentType = image.contentType
            }
        }
        client.putObject {
            bucket = this@S3ReportSink.bucket
            key = key(report)
            body = ByteStream.fromString(report.toJson())
            contentType = "application/json"
        }
    }

    companion object {
        fun key(report: ProblemReport, extension: String = "json"): String {
            val day = report.receivedAt.substringBefore('T').replace('-', '/')
            return "reports/$day/${report.id}.$extension"
        }
    }
}
