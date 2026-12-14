package org.litote.motis.mcp.lambda

import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.ServerStores
import kotlin.test.Test
import kotlin.test.assertNotNull

class GatewayTest {
    @Test
    fun `the gateway of a configuration and its stores is built without calling MOTIS`() {
        // an unreachable server: nothing is called before the first tool call
        assertNotNull(motisGateway(MotisMcpConfig(contact = null, baseUrl = "http://127.0.0.1:9/"), ServerStores()))
    }
}
