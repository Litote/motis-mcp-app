package org.litote.motis.mcp.lambda

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestLogTest {
    private fun event(method: String = "POST", path: String = "/mcp", body: String? = null, base64: Boolean = false) =
        FunctionUrlEvent(
            requestContext = FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(method, path)),
            body = body,
            base64Encoded = base64,
        )

    @Test
    fun `the JSON-RPC method of a request, without its arguments`() {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"departures","arguments":{"stop":"Lyon"}}}"""
        assertEquals("POST /mcp/claude tools/call 200 in 42 ms", requestLine(event(path = "/mcp/claude", body = body), 200, 42))
    }

    @Test
    fun `the client software and protocol version of an initialize`() {
        val body =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","clientInfo":{"name":"claude-ai","version":"0.1.0"}}}"""
        assertEquals(
            "POST /mcp initialize 200 in 12 ms client=claude-ai protocol=2025-11-25",
            requestLine(event(body = Base64.encode(body.encodeToByteArray()), base64 = true), 200, 12),
        )
    }

    @Test
    fun `the client software and protocol version of any request of the stateless protocol`() {
        val body =
            """{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"ui://motis/app.html","_meta":{
               "io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientInfo":{"name":"openai-mcp","version":"1"}}}}"""
        assertEquals(
            "POST /mcp/chatgpt resources/read 200 in 35 ms client=openai-mcp protocol=2026-07-28",
            requestLine(event(path = "/mcp/chatgpt", body = body), 200, 35),
        )
        // another _meta (progress token) tells nothing of the client
        val other = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"progressToken":1}}}"""
        assertEquals("POST /mcp tools/list 200 in 1 ms", requestLine(event(body = other), 200, 1))
    }

    @Test
    fun `a client name in one word and cut, a missing one as a dash`() {
        val long = "My Client " + "x".repeat(50)
        val body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"$long"}}}"""
        assertEquals(
            "POST /mcp initialize 200 in 1 ms client=My_Client_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxx protocol=-",
            requestLine(event(body = body), 200, 1),
        )
    }

    @Test
    fun `the methods of a batch, and a dash without a JSON-RPC body`() {
        val batch = """[{"jsonrpc":"2.0","method":"notifications/initialized"},{"jsonrpc":"2.0","id":2,"method":"tools/list"}]"""
        assertEquals("POST /mcp notifications/initialized,tools/list 202 in 3 ms", requestLine(event(body = batch), 202, 3))
        assertEquals("GET /mcp - 405 in 0 ms", requestLine(event(method = "GET"), 405, 0))
        assertEquals("POST /mcp - 400 in 0 ms", requestLine(event(body = "not json"), 400, 0))
    }
}
