package org.litote.motis.mcp

import okhttp3.OkHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class UpstreamLimitsTest {
    @Test
    fun `the calls to a data source run 16 at once and end within their timeout`() {
        val client = OkHttpClient.Builder().upstreamLimits(25.seconds).build()

        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(25_000, client.callTimeoutMillis)
    }

    @Test
    fun `the calls to MOTIS have more time than those of the real-time feeds, within the 60 s of the Lambda`() {
        assert(MOTIS_CALL_TIMEOUT > FEED_CALL_TIMEOUT)
        assert(MOTIS_CALL_TIMEOUT < 60.seconds)
    }
}
