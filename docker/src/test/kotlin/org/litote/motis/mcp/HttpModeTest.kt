package org.litote.motis.mcp

import kotlinx.io.Buffer
import java.net.ConnectException
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val VIEW_URI: Regex = Regex("ui://motis/[0-9a-f]{12}/app\\.html")

class HttpModeTest {
    private val client: HttpClient = HttpClient.newHttpClient()

    /** URI of the view listed by the endpoint at [path], once the server listens on [port]. */
    private fun viewUri(port: Int, path: String): String {
        val request =
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Mcp-Protocol-Version", "2025-11-25")
                .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"resources/list","params":{}}"""))
                .build()
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            try {
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, response.statusCode(), response.body())
                return VIEW_URI.findAll(response.body()).map { it.value }.distinct().single()
            } catch (e: ConnectException) {
                if (start.elapsedNow() > 30.seconds) throw e
                Thread.sleep(50)
            }
        }
    }

    @Test
    fun `the HTTP mode serves the endpoints of the hosts, Claude with its own view`() {
        val port = ServerSocket(0).use { it.localPort }
        val env =
            mapOf(
                "MOTIS_APP_CONTACT" to "test",
                "MOTIS_BASE_URL" to "https://motis.test/",
                "MOTIS_SNCF_REALTIME" to "false",
                "MOTIS_TRENITALIA_REALTIME" to "false",
                "MOTIS_RENFE_REALTIME" to "false",
            )
        // it serves until the process stops: a daemon thread, ended with the JVM of the tests
        thread(isDaemon = true) { start(arrayOf("--http", "--port", "$port"), env, Buffer(), Buffer()) }

        val view = viewUri(port, "/mcp")
        assertEquals(view, viewUri(port, "/mcp/chatgpt"))
        assertNotEquals(view, viewUri(port, "/mcp/claude"))
    }
}
