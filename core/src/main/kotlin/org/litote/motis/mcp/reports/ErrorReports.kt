package org.litote.motis.mcp.reports

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import org.litote.motis.mcp.APP_VERSION
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Marker of the log line of each error report, counted with [PROBLEM_REPORT_MARKER] by the metric filter of the
 * problem-report alarm (infra/alerts.tf).
 */
const val ERROR_REPORT_MARKER: String = "ERROR_REPORT"

/** Longest stack trace kept in a report. */
internal const val MAX_STACK_LENGTH: Int = 8000

/** Longest description of an error: its class and its message. */
internal const val MAX_ERROR_DESCRIPTION_LENGTH: Int = 500

/**
 * The reports of the unexpected errors of the process, kept by [sink] as the problems reported by the users
 * ([ProblemReport], its source ending with `-error`): an exception logged as an error by the server ([source], e.g.
 * `server`, `bot`), or an error of the scripts of a view or of the web chat, sent by them (tool `report_error`). Without
 * [sink], none is kept: the log line of the error is enough (a self-hosted server).
 *
 * The same error (its [fingerprint]) is reported once an hour, and at most [maxPerHour] errors an hour, apart from the
 * reports of the users. Reporting never fails: a report not kept is logged.
 */
class ErrorReports(
    private val sink: ReportSink?,
    private val motis: String,
    private val source: String = "server",
    private val maxPerHour: Int = DEFAULT_MAX_PER_HOUR,
    private val clock: Clock = Clock.System,
) {
    private var hour: Long = -1L
    private var refusedLogged: Boolean = false

    /** The fingerprints of the errors reported this hour. */
    private val seen: HashSet<String> = HashSet()

    /** Whether the errors are kept. */
    val enabled: Boolean get() = sink != null

    @Synchronized
    private fun admit(fingerprint: String, now: Instant): Boolean {
        val current = now.epochSeconds / 3600
        if (current != hour) {
            hour = current
            seen.clear()
            refusedLogged = false
        }
        if (fingerprint in seen) return false
        // the errors of the hour kept: at most maxPerHour, the memory bounded whatever the views send
        if (seen.size >= maxPerHour) {
            if (!refusedLogged) {
                refusedLogged = true
                logger.warn { "$ERROR_REPORT_MARKER refused: more than $maxPerHour error reports this hour" }
            }
            return false
        }
        seen.add(fingerprint)
        return true
    }

    /** Reports [error], caught by the server, with [context] (what it was doing). */
    suspend fun report(error: Throwable, context: String? = null): ProblemReport? =
        report(source, error.description(), error.stackTraceToString(), context)

    /**
     * Reports the error [description] from [source] (`<source>-error`), with its [stack] trace and [context], and the
     * [language] and [host] of the page: the report kept, or null (disabled, already reported this hour, too many, or not
     * kept).
     */
    suspend fun report(
        source: String,
        description: String,
        stack: String?,
        context: String?,
        language: String? = null,
        host: String? = null,
    ): ProblemReport? {
        val sink = sink ?: return null
        val now = clock.now()
        if (!admit(fingerprint(source, description, stack), now)) return null
        val report =
            ProblemReport(
                id = UUID.randomUUID().toString(),
                receivedAt = now.toString(),
                version = APP_VERSION,
                motis = motis,
                source = "$source-error",
                description = description.take(MAX_ERROR_DESCRIPTION_LENGTH),
                context = listOfNotNull(context, stack?.take(MAX_STACK_LENGTH)).joinToString("\n\n").ifEmpty { null },
                language = language,
                host = host,
            )
        return try {
            withTimeout(STORE_TIMEOUT) { sink.store(report, null) }
            logger.warn { "$ERROR_REPORT_MARKER: report ${report.id} from ${report.source}" }
            report
        } catch (e: CancellationException) {
            // the timeout, or the caller cancelled: the error is logged by the caller anyway
            logger.warn { "Error report ${report.id} not kept: $e" }
            null
        } catch (e: Exception) {
            logger.warn(e) { "Error report ${report.id} not kept" }
            null
        }
    }

    companion object {
        const val DEFAULT_MAX_PER_HOUR: Int = 20

        private val STORE_TIMEOUT = 5.seconds

        /**
         * The reports of the process, installed by its start (the Lambda, the self-hosted server): none by default. A
         * single instance, as the errors are logged everywhere in the code.
         */
        @Volatile
        var current: ErrorReports = ErrorReports(null, motis = "")

        /** Digits, replaced in a fingerprint: the identifiers and numbers of the messages of the same error. */
        private val DIGITS = Regex("[0-9]+")

        /**
         * What tells an error from another: its [source], its [description] without its numbers, and the first frames
         * of its [stack], ours first (the code of a library is called from many places).
         */
        internal fun fingerprint(source: String, description: String, stack: String?): String {
            val frames = stack?.lineSequence()?.map(String::trim)?.filter { it.startsWith("at ") || it.contains('@') }?.toList().orEmpty()
            val ours = frames.filter { "org.litote" in it }.ifEmpty { frames }
            return listOf(source, description.take(200).replace(DIGITS, "#"), *ours.take(3).toTypedArray()).joinToString("|")
        }
    }
}

/** The class and the message of [this]. */
private fun Throwable.description(): String = listOfNotNull(javaClass.name, message).joinToString(": ")

/**
 * Logs the unexpected error [e] with [message], and reports it ([ErrorReports.current]) with [message] and [context] as
 * its context.
 */
suspend fun KLogger.errorReported(e: Throwable, context: String? = null, message: () -> String) {
    val text = message()
    error(e) { text }
    ErrorReports.current.report(e, listOfNotNull(text, context).joinToString("\n"))
}
