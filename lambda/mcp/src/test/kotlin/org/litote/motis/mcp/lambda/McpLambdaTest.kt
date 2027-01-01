package org.litote.motis.mcp.lambda

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.motis.mcp.McpHost
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.claudeViewDomain
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.apps.AppView
import org.litote.motis.mcp.apps.AppViews
import org.litote.motis.mcp.ServerStores
import org.litote.motis.mcp.createEndpointServer
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.render.PageServer
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.render.ViewPages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpLambdaTest {
    private fun newLambda(guard: RequestGuard? = null) =
        MotisMcpConfig(
            contact = "https://example.org/tests",
            viewDomains = mapOf(McpHost.CHATGPT to "https://motis.example.org"),
        ).let { config ->
            McpLambda(guard, null) {
                createEndpointServer(
                    MotisGateway(config.clientConfiguration()),
                    config,
                    AppViews(config) { file -> "<html><head></head><body>VIEW $file</body></html>" },
                    ServerStores(),
                )
            }
        }

    private val lambda: McpLambda = newLambda()

    private fun event(method: String, body: String? = null, path: String = "/mcp", headers: Map<String, String> = emptyMap()): String =
        lambdaJson.encodeToString(
            FunctionUrlEvent(
                requestContext = FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(method, path)),
                headers =
                    mapOf(
                        "host" to "abc.lambda-url.eu-west-3.on.aws",
                        "content-type" to "application/json",
                        "accept" to "application/json, text/event-stream",
                        "mcp-protocol-version" to "2025-11-25",
                    ) + headers,
                body = body,
            ),
        )

    private fun call(method: String, body: String? = null, path: String = "/mcp", lambda: McpLambda = this.lambda): FunctionUrlResponse =
        lambdaJson.decodeFromString(lambda.handle(event(method, body, path)))

    private fun rpc(method: String, params: String = "{}", path: String = "/mcp", lambda: McpLambda = this.lambda): JsonObject {
        val response = call("POST", """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""", path, lambda)
        assertEquals(200, response.statusCode, response.body)
        assertTrue(response.headers.entries.any { it.key.equals("content-type", true) && it.value.startsWith("application/json") })
        assertEquals(false, response.base64Encoded)
        return lambdaJson.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject
    }

    @Test
    fun `the images answer GET and HEAD, HEAD with the headers only`() {
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        val server =
            createMotisMcpServer(
                MotisGateway(config.clientConfiguration()),
                config,
                AppView("<html></html>"),
                ServerStores(),
            )
        val lambda = McpLambda(null, SharedImages(server, null, "Errance", "Transitous")) { server }
        val request = { method: String -> lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(event(method, path = "/img/departures.txt"))) }
        // no stop: refused without calling MOTIS
        val get = request("GET")
        assertEquals(400, get.statusCode)
        assertEquals("'stop' or 'stopId' is required", get.body)
        val head = request("HEAD")
        assertEquals(400, head.statusCode)
        assertTrue(head.body.isNullOrEmpty(), head.body)
        val cacheControl = { response: FunctionUrlResponse -> response.headers.entries.single { it.key.equals("cache-control", true) }.value }
        assertEquals(cacheControl(get), cacheControl(head))
    }

    @Test
    fun `the HTML of the view is kept for good at its version, as a text, another version is not found`() {
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        val view = AppView("<html>the view</html>")
        val server = createMotisMcpServer(MotisGateway(config.clientConfiguration()), config, view, ServerStores())
        val lambda = McpLambda(null, null, ViewPages("Errance", server = PageServer(server, view))) { error("no MCP call for a page") }
        val header = { response: FunctionUrlResponse, name: String -> response.headers.entries.single { it.key.equals(name, true) }.value }
        val kept = call("GET", path = "/v/app/${view.version}.html", lambda = lambda)
        assertEquals(200, kept.statusCode)
        assertEquals(view.html, kept.body)
        assertEquals("public, max-age=31536000, immutable", header(kept, "cache-control"))
        assertEquals("text/plain; charset=utf-8", header(kept, "content-type").lowercase())
        val other = call("GET", path = "/v/app/000000000000.html", lambda = lambda)
        assertEquals(404, other.statusCode)
        assertEquals("no-store", header(other, "cache-control"))
        // the page of a view stays one
        assertTrue("/v/app/${view.version}.html" in call("GET", path = "/v/departures", lambda = lambda).body!!)
    }

    @Test
    fun `the pages of the views have the public origin of the request in their links, cached a minute`() {
        val lambda = McpLambda(null, null, ViewPages("Errance")) { error("no MCP call for a page") }
        val page = { path: String, headers: Map<String, String> ->
            val event =
                FunctionUrlEvent(
                    requestContext = FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(headers["method"] ?: "GET", path)),
                    rawQueryString = "from=Paris&to=Lyon",
                    headers = mapOf("host" to "abc.lambda-url.eu-west-3.on.aws") + headers,
                )
            lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(lambdaJson.encodeToString(event)))
        }
        val response = page("/v/journey", mapOf("x-forwarded-host" to "errance.example.org"))
        assertEquals(200, response.statusCode, response.body)
        assertTrue(""""https://errance.example.org/v/journey?from=Paris&amp;to=Lyon"""" in response.body!!, response.body)
        assertEquals("public, max-age=${ViewPages.PAGE_CACHE_SECONDS}", response.headers.entries.single { it.key.equals("cache-control", true) }.value)
        // without a proxy: the host of the request, in https
        assertTrue("https://abc.lambda-url.eu-west-3.on.aws/v/journey" in page("/v/journey", emptyMap()).body!!)
        assertEquals(404, page("/v/unknown", emptyMap()).statusCode)
        // HEAD: the headers of the GET, without its body
        val head = page("/v/journey", mapOf("method" to "HEAD"))
        assertEquals(200, head.statusCode)
        assertTrue(head.body.isNullOrEmpty(), head.body)
    }

    @Test
    fun `initialize without session`() {
        val response =
            call(
                "POST",
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}""",
            )
        assertEquals(200, response.statusCode, response.body)
        assertTrue(response.headers.keys.none { it.equals("mcp-session-id", true) })
        val result = lambdaJson.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject
        assertEquals("motis-mcp-app", result.getValue("serverInfo").jsonObject.getValue("name").jsonPrimitive.content)
    }

    @Test
    fun `tools listed without initialization, as each request may reach another instance`() {
        val tools = rpc("tools/list").getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertTrue("plan_journey" in tools && "departures" in tools, tools.toString())
    }

    @Test
    fun `view resources are served`() {
        val contents = rpc("resources/read", """{"uri":"ui://motis/departures.html"}""").getValue("contents").jsonArray
        assertTrue(contents.single().jsonObject.getValue("text").jsonPrimitive.content.contains("VIEW"))
    }

    @Test
    fun `only the endpoint of Claude serves the view not minified`() {
        val view = { path: String ->
            rpc("resources/read", """{"uri":"ui://motis/app.html"}""", path).getValue("contents").jsonArray
                .single().jsonObject.getValue("text").jsonPrimitive.content
                .substringAfter("VIEW ").substringBefore("<")
        }
        assertEquals("app.html", view("/mcp"))
        assertEquals("app.html", view("/mcp/chatgpt"))
        assertEquals("app-readable.html", view("/mcp/claude"))
    }

    @Test
    fun `the Lambda configured by its environment serves the bundled views, the one of Claude apart`() {
        val lambda = createMcpLambda()
        val uri = { path: String -> rpc("resources/list", path = path, lambda = lambda).getValue("resources").jsonArray.single().jsonObject.getValue("uri").jsonPrimitive.content }
        assertEquals(uri("/mcp"), uri("/mcp/chatgpt"))
        assertNotEquals(uri("/mcp"), uri("/mcp/claude"))
    }

    /** Result of a request of the stateless protocol: no `initialize`, its version and client in the request. */
    private fun statelessRpc(method: String, params: String = "", name: String? = null): JsonObject {
        val meta =
            """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"io.modelcontextprotocol/clientInfo":{"name":"test","version":"1.0"}}"""
        val body = """{"jsonrpc":"2.0","id":1,"method":"$method","params":{$params$meta}}"""
        val headers = mapOf("mcp-protocol-version" to "2026-07-28", "mcp-method" to method) + listOfNotNull(name?.let { "mcp-name" to it })
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(event("POST", body, "/mcp/chatgpt", headers)))
        assertEquals(200, response.statusCode, response.body)
        return lambdaJson.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject
    }

    @Test
    fun `the stateless protocol is served, its answers kept by the clients when they do not change`() {
        val discovered = statelessRpc("server/discover")
        assertTrue(discovered.getValue("supportedVersions").jsonArray.any { it.jsonPrimitive.content == "2026-07-28" })
        assertEquals("3600000", discovered.getValue("ttlMs").jsonPrimitive.content)
        assertEquals("public", discovered.getValue("cacheScope").jsonPrimitive.content)

        val uri = statelessRpc("resources/list").getValue("resources").jsonArray.single().jsonObject.getValue("uri").jsonPrimitive.content
        val read = { read: String -> statelessRpc("resources/read", """"uri":"$read",""", read) }
        assertEquals("86400000", read(uri).getValue("ttlMs").jsonPrimitive.content)
        // without version: the current HTML, which changes with the deployments
        assertEquals("0", read("ui://motis/app.html").getValue("ttlMs").jsonPrimitive.content)
    }

    @Test
    fun `a response over the capacity of a byte channel (1 MiB) is served whole`() {
        val view = "<html><head></head><body>${"x".repeat(2_000_000)}</body></html>"
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        val lambda =
            McpLambda(null, null) {
                createMotisMcpServer(MotisGateway(config.clientConfiguration()), config, AppView(view), ServerStores())
            }
        val body = """{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"ui://motis/app.html"}}"""
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(event("POST", body)))
        assertEquals(200, response.statusCode)
        val contents = lambdaJson.parseToJsonElement(response.body!!).jsonObject.getValue("result").jsonObject.getValue("contents")
        assertTrue(contents.jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content.length > 2_000_000)
    }

    private fun viewDomain(path: String): String? =
        rpc("resources/list", path = path).getValue("resources").jsonArray.first().jsonObject
            .getValue("_meta").jsonObject.getValue("ui").jsonObject["domain"]?.jsonPrimitive?.content

    @Test
    fun `each host has its endpoint, with its dedicated origin of the views`() {
        assertNull(viewDomain("/mcp"))
        assertEquals("https://motis.example.org", viewDomain("/mcp/chatgpt"))
        assertEquals(claudeViewDomain("https://abc.lambda-url.eu-west-3.on.aws/mcp/claude"), viewDomain("/mcp/claude"))
    }

    private fun toolNames(path: String): List<String> =
        rpc("tools/list", path = path).getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }

    @Test
    fun `server_info only on the generic endpoint, not for the users of an assistant`() {
        assertTrue("server_info" in toolNames("/mcp"))
        assertTrue("server_info" !in toolNames("/mcp/chatgpt") && "plan_journey" in toolNames("/mcp/chatgpt"))
        assertTrue("server_info" !in toolNames("/mcp/claude"))
        val instructions = { path: String ->
            lambdaJson.parseToJsonElement(
                call(
                    "POST",
                    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}""",
                    path,
                ).body!!,
            ).jsonObject.getValue("result").jsonObject.getValue("instructions").jsonPrimitive.content
        }
        assertTrue("server_info" in instructions("/mcp"))
        assertTrue("server_info" !in instructions("/mcp/chatgpt"))
    }

    @Test
    fun `unknown host is not found`() {
        assertEquals(404, call("POST", "{}", path = "/mcp/other").statusCode)
        assertEquals(404, call("POST", "{}", path = "/mcp/mistral").statusCode)
        assertEquals(404, call("POST", "{}", path = "/mcp/claude/other").statusCode)
    }

    @Test
    fun `GET is rejected as no SSE stream is offered`() {
        assertEquals(405, call("GET").statusCode)
    }

    @Test
    fun `unknown path is not found`() {
        assertEquals(404, call("POST", "{}", path = "/other").statusCode)
    }

    @Test
    fun `invalid event is a technical error`() {
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle("not json"))
        assertEquals(500, response.statusCode)
        assertNull(response.body)
    }

    @Test
    fun `requests are checked by the guard before the MCP server`() {
        val guarded = newLambda(RequestGuard("s3cret", toolCallsPerMinute = 0))
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(guarded.handle(event("POST", "{}")))
        assertEquals(403, response.statusCode)
    }
}
