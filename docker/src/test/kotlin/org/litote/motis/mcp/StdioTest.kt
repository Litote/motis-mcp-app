package org.litote.motis.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.readString
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.time.Duration.Companion.seconds

private const val MOTIS_BASE_URL: String = "https://motis.test/"
private const val INITIALIZE: String =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
"""

class StdioTest {
    private fun server() =
        Server(
            Implementation(name = "test", version = "1"),
            ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        )

    // An input already at its end closes the session before createSession returns: the stdio server must still stop
    // (the AOT training of the Dockerfile hung until the timeout of the build)
    @Test
    fun `the server stops at the end of an input closed at once`() =
        runBlocking {
            repeat(20) {
                withTimeout(10.seconds) { serveStdio(server(), MOTIS_BASE_URL, Buffer(), Buffer()) }
            }
        }

    @Test
    fun `the stdio mode serves the MOTIS server until the end of the input`() {
        val input = Buffer()
        input.write(INITIALIZE.encodeToByteArray())
        val output = Buffer()
        val env = mapOf("MOTIS_APP_CONTACT" to "test", "MOTIS_BASE_URL" to MOTIS_BASE_URL, "MOTIS_SNCF_REALTIME" to "false", "MOTIS_TRENITALIA_REALTIME" to "false", "MOTIS_RENFE_REALTIME" to "false")
        assertTimeoutPreemptively(Duration.ofSeconds(30)) { start(arrayOf("--stdio"), env, input, output) }
        assertContains(output.readString(), "\"id\":1")
    }

    @Test
    fun `the server answers then stops at the end of the input`() =
        runBlocking {
            val input = Buffer()
            input.write(
                """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/list"}

                """.trimIndent().encodeToByteArray(),
            )
            val output = Buffer()
            withTimeout(10.seconds) { serveStdio(server(), MOTIS_BASE_URL, input, output) }
            val answers = output.readString()
            assertContains(answers, "\"id\":1")
            assertContains(answers, "\"id\":2")
        }
}
