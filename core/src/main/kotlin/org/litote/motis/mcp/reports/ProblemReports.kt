package org.litote.motis.mcp.reports

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant

private val logger: KLogger = KotlinLogging.logger {}

/** Marker of the log line of each report, counted by the CloudWatch metric filter of its alarm (infra/alerts.tf). */
const val PROBLEM_REPORT_MARKER: String = "PROBLEM_REPORT"

/**
 * A problem reported by a user from a view or the web chat. [context] is what the view or the chat showed (tool,
 * arguments, language…), checked and possibly edited by the user before sending; [screenshot] is the name of its image,
 * kept next to it (a capture of the view, or an image attached in the chat), if any. No IP address is kept.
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
    val screenshot: String? = null,
)

/** Image of a report: a JPEG, PNG or WebP, checked by its first bytes. */
class Screenshot(val bytes: ByteArray, val contentType: String, val extension: String) {
    companion object {
        /** Largest image kept: the views and the chat send about 300 kB at most. */
        const val MAX_BYTES: Int = 500_000

        /** The image of [bytes], or null when they are not a JPEG, PNG or WebP. */
        fun of(bytes: ByteArray): Screenshot? {
            fun startsWith(vararg prefix: Int, at: Int = 0) =
                bytes.size >= at + prefix.size && prefix.indices.all { bytes[at + it] == prefix[it].toByte() }
            return when {
                startsWith(0xFF, 0xD8, 0xFF) -> Screenshot(bytes, "image/jpeg", "jpg")
                startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> Screenshot(bytes, "image/png", "png")
                startsWith(0x52, 0x49, 0x46, 0x46) && startsWith(0x57, 0x45, 0x42, 0x50, at = 8) -> Screenshot(bytes, "image/webp", "webp")
                else -> null
            }
        }
    }
}

internal val reportJson: Json =
    Json {
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

/** Where the reports are kept, with their [ProblemReport.screenshot] if any. */
fun interface ReportSink {
    suspend fun store(report: ProblemReport, screenshot: Screenshot?)
}

/** [this] as a JSON object, as kept by a [ReportSink]. */
fun ProblemReport.toJson(): String = reportJson.encodeToString(ProblemReport.serializer(), this)

/** The reports in the logs, one JSON line each: a server without storage (self-hosting). Their images are not kept. */
object LogReportSink : ReportSink {
    private val compact: Json = Json(reportJson) { prettyPrint = false }

    override suspend fun store(report: ProblemReport, screenshot: Screenshot?) {
        val kept = report.copy(screenshot = screenshot?.let { "not kept (${it.contentType}, ${it.bytes.size} bytes)" })
        logger.warn { "Problem report ${compact.encodeToString(ProblemReport.serializer(), kept)}" }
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
    private var hour: Long = -1L
    private var count: Int = 0

    @Synchronized
    private fun admit(now: Instant): Boolean {
        val current = now.epochSeconds / 3600
        if (current != hour) {
            hour = current
            count = 0
        }
        return ++count <= maxPerHour
    }

    /**
     * Keeps a report built by [build] from its time of reception, with its [screenshot]; [TooManyReportsException] when
     * over the bound.
     */
    suspend fun submit(screenshot: Screenshot? = null, build: (receivedAt: Instant) -> ProblemReport): ProblemReport {
        val now = clock.now()
        if (!admit(now)) {
            logger.warn { "$PROBLEM_REPORT_MARKER refused: more than $maxPerHour reports this hour" }
            throw TooManyReportsException()
        }
        val report = build(now).let { r -> screenshot?.let { r.copy(screenshot = "${r.id}.${it.extension}") } ?: r }
        sink.store(report, screenshot)
        logger.warn { "$PROBLEM_REPORT_MARKER: report ${report.id} from ${report.source}${if (screenshot != null) ", with an image" else ""}" }
        return report
    }

    companion object {
        const val DEFAULT_MAX_PER_HOUR: Int = 30
    }
}
