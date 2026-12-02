package org.litote.motis.mcp.reports

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/** Marker of the log line of each report, counted by the CloudWatch metric filter of its alarm (infra/alerts.tf). */
const val PROBLEM_REPORT_MARKER = "PROBLEM_REPORT"

/**
 * A problem reported by a user from a view or the web chat. [context] is what the view or the chat showed (tool,
 * arguments, language…), checked and possibly edited by the user before sending. No IP address is kept.
 */
@Serializable
data class ProblemReport(
    val id: String,
    val receivedAt: String,
    val version: String,
    val motis: String,
    val source: String,
    val description: String,
    val context: String? = null,
    val contact: String? = null,
    val language: String? = null,
    val host: String? = null,
)

internal val reportJson =
    Json {
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

/** Where the reports are kept. */
fun interface ReportSink {
    suspend fun store(report: ProblemReport)
}

/** The reports in the logs, one JSON line each: a server without storage (self-hosting). */
object LogReportSink : ReportSink {
    private val compact = Json(reportJson) { prettyPrint = false }

    override suspend fun store(report: ProblemReport) {
        logger.warn { "Problem report ${compact.encodeToString(ProblemReport.serializer(), report)}" }
    }
}

/** The reports in the S3 [bucket], one JSON object each: `reports/yyyy/MM/dd/<id>.json`. */
class S3ReportSink(private val client: S3Client, private val bucket: String) : ReportSink {
    override suspend fun store(report: ProblemReport) {
        client.putObject {
            bucket = this@S3ReportSink.bucket
            key = key(report)
            body = ByteStream.fromString(reportJson.encodeToString(ProblemReport.serializer(), report))
            contentType = "application/json"
        }
    }

    companion object {
        fun key(report: ProblemReport): String {
            val day = report.receivedAt.substringBefore('T').replace('-', '/')
            return "reports/$day/${report.id}.json"
        }
    }
}

/** Too many reports: refused. */
class TooManyReportsException : Exception("too many reports")

/**
 * The reports of the process, kept by [sink]: at most [maxPerHour] an hour, a bound of the storage whatever the
 * clients (the Lambda limits each client, see `RequestGuard`). Each report is logged with [PROBLEM_REPORT_MARKER],
 * without its content, so that an alarm tells the maintainer.
 */
class ProblemReports(
    private val sink: ReportSink,
    private val maxPerHour: Int = DEFAULT_MAX_PER_HOUR,
    private val clock: Clock = Clock.System,
) {
    private var hour = -1L
    private var count = 0

    @Synchronized
    private fun admit(now: Instant): Boolean {
        val current = now.epochSeconds / 3600
        if (current != hour) {
            hour = current
            count = 0
        }
        return ++count <= maxPerHour
    }

    /** Keeps a report built by [build] from its time of reception; [TooManyReportsException] when over the bound. */
    suspend fun submit(build: (receivedAt: Instant) -> ProblemReport): ProblemReport {
        val now = clock.now()
        if (!admit(now)) {
            logger.warn { "$PROBLEM_REPORT_MARKER refused: more than $maxPerHour reports this hour" }
            throw TooManyReportsException()
        }
        val report = build(now)
        sink.store(report)
        logger.warn { "$PROBLEM_REPORT_MARKER: report ${report.id} from ${report.source}" }
        return report
    }

    companion object {
        const val DEFAULT_MAX_PER_HOUR = 30
    }
}
