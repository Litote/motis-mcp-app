package org.litote.motis.mcp.reports

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.APP_VERSION
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class ErrorReportsTest {
    private val stored: MutableList<ProblemReport> = Collections.synchronizedList(mutableListOf())
    private val sink: ReportSink = ReportSink { report, _ -> stored += report }

    private class TestClock(var now: Instant) : Clock {
        override fun now(): Instant = now
    }

    private val clock: TestClock = TestClock(Instant.parse("2026-12-16T10:15:00Z"))
    private val initial: ErrorReports = ErrorReports.current

    @AfterTest
    fun restore() {
        ErrorReports.current = initial
    }

    private fun errors(sink: ReportSink? = this.sink, maxPerHour: Int = 20): ErrorReports =
        ErrorReports(sink, "https://api.transitous.org/", "bot", maxPerHour, clock)

    @Test
    fun `an exception is kept with its class, its message, its stack and its context`() =
        runBlocking<Unit> {
            val report = assertNotNull(errors().report(IllegalStateException("no stop"), context = "Bot failure: reply"))
            assertEquals(listOf(report), stored)
            assertEquals("bot-error", report.source)
            assertEquals("java.lang.IllegalStateException: no stop", report.description)
            assertEquals(APP_VERSION, report.version)
            assertEquals("https://api.transitous.org/", report.motis)
            assertEquals("2026-12-16T10:15:00Z", report.receivedAt)
            val context = report.context!!
            assertTrue(context.startsWith("Bot failure: reply\n\njava.lang.IllegalStateException: no stop"), context)
            assertTrue("at org.litote.motis.mcp.reports.ErrorReportsTest" in context, context)
            assertNull(report.contact)
            assertNull(report.screenshot)
        }

    @Test
    fun `the same error is kept once an hour, its numbers aside`() =
        runBlocking<Unit> {
            val errors = errors()
            // thrown at the same place, as the same bug met again
            val kept =
                (1..4).map { id ->
                    if (id == 3) clock.now += 1.hours
                    errors.report(IllegalStateException("mention $id not answered")) != null
                }
            assertEquals(listOf(true, false, true, false), kept)
            // another error
            assertNotNull(errors.report(IllegalArgumentException("mention 5 not answered")))
            assertEquals(3, stored.size)
        }

    @Test
    fun `the errors of the views are told apart by their source and their stack`() =
        runBlocking<Unit> {
            val errors = errors()
            val stack = "TypeError: x is undefined\n    at draw (https://errance.litote.org/app.html:1:200)"
            assertEquals("departures-error", errors.report("departures", "TypeError: x is undefined", stack, null)?.source)
            assertNull(errors.report("departures", "TypeError: x is undefined", stack, "another context"))
            assertNotNull(errors.report("itinerary", "TypeError: x is undefined", stack, null))
            assertNotNull(errors.report("departures", "TypeError: x is undefined", stack.replace("draw", "move").replace(":200", ":900"), null))
        }

    @Test
    fun `at most maxPerHour errors are kept an hour`() =
        runBlocking<Unit> {
            val errors = errors(maxPerHour = 2)
            repeat(4) { errors.report("web", "Error $it ${"x".repeat(it)}", null, null) }
            assertEquals(2, stored.size)
            clock.now += 1.hours
            assertNotNull(errors.report("web", "Error again", null, null))
        }

    @Test
    fun `a sink failing is not an error of the caller`() =
        runBlocking<Unit> {
            val errors = errors(sink = { _, _ -> error("S3 unavailable") })
            assertNull(errors.report(IllegalStateException("bug")))
        }

    @Test
    fun `without sink, nothing is kept`() =
        runBlocking<Unit> {
            val errors = errors(sink = null)
            assertFalse(errors.enabled)
            assertNull(errors.report(IllegalStateException("bug")))
        }

    @Test
    fun `errorReported logs and reports with the current reports`() =
        runBlocking<Unit> {
            ErrorReports.current = errors()
            KotlinLogging.logger {}.errorReported(IllegalStateException("bug"), context = "Request: paris nantes") { "Bot failure" }
            assertEquals("Bot failure\nRequest: paris nantes", stored.single().context?.substringBefore("\n\n"))
        }

    @Test
    fun `the fingerprint keeps our first frames`() {
        val stack =
            """
            java.lang.IllegalStateException: bug
            	at kotlinx.serialization.Foo.decode(Foo.kt:1)
            	at org.litote.motis.mcp.A.a(A.kt:10)
            	at org.litote.motis.mcp.B.b(B.kt:20)
            """.trimIndent()
        val fingerprint = ErrorReports.fingerprint("server", "java.lang.IllegalStateException: bug 42", stack)
        assertEquals("server|java.lang.IllegalStateException: bug #|at org.litote.motis.mcp.A.a(A.kt:10)|at org.litote.motis.mcp.B.b(B.kt:20)", fingerprint)
        assertNotEquals(fingerprint, ErrorReports.fingerprint("bot", "java.lang.IllegalStateException: bug 42", stack))
    }
}
