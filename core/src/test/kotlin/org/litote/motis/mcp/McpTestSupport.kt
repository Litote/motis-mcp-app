package org.litote.motis.mcp

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.apps.loadAppView
import org.litote.motis.mcp.cities.CityStationsStore
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** MOTIS API replaced by a [MockEngine]: records the requests and answers with [handler]. */
class MockMotis(private val handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) {
    // requests of an area are concurrent
    val requests: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())

    val engine: HttpClientEngineFactory<HttpClientEngineConfig> =
        object : HttpClientEngineFactory<HttpClientEngineConfig> {
            override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine =
                MockEngine { request ->
                    requests += request
                    handler(request)
                }
        }
}

fun MockRequestHandleScope.respondJson(content: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData =
    respond(content, status, headersOf(HttpHeaders.ContentType, "application/json"))

/** Minimal view: the real one is bundled by the UI build. */
const val TEST_VIEW: String = "<html><head></head><body>VIEW</body></html>"

/** [TEST_VIEW] with the configuration of the default tiles, as served by [withMcpClient]. */
val TEST_APP_VIEW: AppView = loadAppView(MotisMcpConfig(contact = "https://example.org/tests").tiles) { TEST_VIEW }

/**
 * Runs [block] with an MCP client connected in memory to a server using [motis].
 * runBlocking rather than runTest: the virtual time of runTest would expire the request timeouts of the SDK.
 */
fun withMcpClient(
    motis: MockMotis,
    cityStations: CityStationsStore = InMemoryCityStationsStore(),
    rediscoverStations: () -> Boolean = { false },
    block: suspend (Client) -> Unit,
): Unit =
    runBlocking {
        withTimeout(30.seconds) {
            val config = MotisMcpConfig(contact = "https://example.org/tests")
            val server =
                createMotisMcpServer(
                    MotisGateway(config.clientConfiguration(motis.engine)),
                    config,
                    TEST_APP_VIEW,
                    ServerStores(cityStations = cityStations),
                    rediscoverStations = rediscoverStations,
                )
            // every structured result of the tests matches the outputSchema of its tool
            val schemaCheck = OutputSchemaCheck(server)
            val (clientTransport, serverTransport) = InMemoryTransport.pair()
            server.createSession(serverTransport)
            val client = Client(Implementation("tests", "1.0"))
            client.connect(clientTransport)
            try {
                block(client)
            } finally {
                client.close()
            }
            assertEquals(emptyList(), schemaCheck.errors.toList(), "structuredContent not matching the outputSchema")
        }
    }
