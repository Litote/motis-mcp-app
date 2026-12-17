package org.litote.motis.mcp.lambda.aws

import org.litote.motis.mcp.reports.ProblemReport
import kotlin.test.Test
import kotlin.test.assertEquals

class S3ReportSinkTest {
    @Test
    fun `a report is kept under the day it was received, its image next to it`() {
        val report =
            ProblemReport(
                id = "f3c1",
                receivedAt = "2026-12-02T10:15:00Z",
                version = "1.0.0",
                motis = "https://api.transitous.org/",
                source = "view",
                description = "wrong platform",
            )
        assertEquals("reports/2026/12/02/f3c1.json", S3ReportSink.key(report))
        assertEquals("reports/2026/12/02/f3c1.jpg", S3ReportSink.key(report, "jpg"))
        // the unexpected errors apart, kept 14 days (infra/reports.tf)
        assertEquals("errors/2026/12/02/f3c1.json", S3ReportSink.key(report, prefix = S3ReportSink.ERRORS_PREFIX))
    }
}
