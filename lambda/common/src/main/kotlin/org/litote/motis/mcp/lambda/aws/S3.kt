package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.net.url.Url
import org.litote.motis.mcp.reports.ProblemReport
import org.litote.motis.mcp.reports.ReportSink
import org.litote.motis.mcp.reports.Screenshot
import org.litote.motis.mcp.reports.toJson
import kotlin.time.Duration.Companion.seconds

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
 * The reports in the S3 [bucket], one JSON object each, `<prefix>/yyyy/MM/dd/<id>.json`, and its image next to it,
 * `<prefix>/yyyy/MM/dd/<id>.<jpg|png|webp>` (written first: a report never names a missing image). [prefix]: `reports`
 * for the problems reported by the users (kept a year), [ERRORS_PREFIX] for the unexpected errors (kept 14 days, as the
 * technical errors of the logs: see infra/reports.tf).
 */
class S3ReportSink(private val client: S3Client, private val bucket: String, private val prefix: String = REPORTS_PREFIX) : ReportSink {
    override suspend fun store(report: ProblemReport, screenshot: Screenshot?) {
        screenshot?.let { image ->
            client.putObject {
                bucket = this@S3ReportSink.bucket
                key = key(report, image.extension, prefix)
                body = ByteStream.fromBytes(image.bytes)
                contentType = image.contentType
            }
        }
        client.putObject {
            bucket = this@S3ReportSink.bucket
            key = key(report, prefix = prefix)
            body = ByteStream.fromString(report.toJson())
            contentType = "application/json"
        }
    }

    companion object {
        const val REPORTS_PREFIX: String = "reports"
        const val ERRORS_PREFIX: String = "errors"

        fun key(report: ProblemReport, extension: String = "json", prefix: String = REPORTS_PREFIX): String {
            val day = report.receivedAt.substringBefore('T').replace('-', '/')
            return "$prefix/$day/${report.id}.$extension"
        }
    }
}
