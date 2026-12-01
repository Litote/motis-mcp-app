package org.litote.motis.mcp

import okhttp3.OkHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals

class UpstreamLimitsTest {
    @Test
    fun `the calls to a data source run 16 at once and end within 25 seconds`() {
        val client = OkHttpClient.Builder().upstreamLimits().build()

        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(25_000, client.callTimeoutMillis)
    }
}
