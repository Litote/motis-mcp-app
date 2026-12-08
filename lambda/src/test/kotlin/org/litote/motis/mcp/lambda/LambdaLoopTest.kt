package org.litote.motis.mcp.lambda

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LambdaLoopTest {
    /** A request to the runtime API: its request line and its body. */
    private data class Request(val line: String, val body: String)

    /**
     * A runtime API on a local socket, giving the invocations of [events] one after the other, then a 500 (no
     * invocation): the requests received, once the connection is closed.
     */
    private fun runtimeApi(vararg events: String): Pair<Int, () -> List<Request>> {
        val server = ServerSocket(0)
        val requests = mutableListOf<Request>()
        val serving =
            thread {
                server.use {
                    it.accept().use { socket ->
                        val input = BufferedInputStream(socket.getInputStream())
                        val output = socket.getOutputStream()
                        val pending = events.toMutableList()
                        var id = 0
                        while (true) {
                            val request = read(input) ?: break
                            requests += request
                            val (status, headers, body) =
                                when {
                                    request.line.startsWith("GET") && pending.isEmpty() -> Triple(500, "", "{}")
                                    request.line.startsWith("GET") ->
                                        Triple(
                                            200,
                                            "Lambda-Runtime-Aws-Request-Id: r${++id}\r\nLambda-Runtime-Deadline-Ms: 0\r\n" +
                                                "Lambda-Runtime-Invoked-Function-Arn: arn\r\n",
                                            pending.removeFirst(),
                                        )
                                    else -> Triple(202, "", "{}")
                                }
                            val bytes = body.encodeToByteArray()
                            output.write("HTTP/1.1 $status X\r\n${headers}Content-Length: ${bytes.size}\r\n\r\n".encodeToByteArray() + bytes)
                            output.flush()
                        }
                    }
                }
            }
        return server.localPort to {
            serving.join(5000)
            requests.toList()
        }
    }

    /** A request of [input]: its line, its headers skipped, its body by its `Content-Length`; null when closed. */
    private fun read(input: InputStream): Request? {
        fun line(): String? {
            val bytes = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1) return null
                if (c == '\n'.code) return bytes.toString().trimEnd('\r')
                bytes.append(c.toChar())
            }
        }
        val requestLine = line() ?: return null
        var length = 0
        while (true) {
            val header = line() ?: return null
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        return Request(requestLine, input.readNBytes(length).decodeToString())
    }

    @Test
    fun `an invocation failed, the next ones are served`() {
        val (port, requests) = runtimeApi("fail", "ok")

        assertFailsWith<IllegalArgumentException> {
            serveLambda({ event -> if (event == "fail") error("SNCF tracks not refreshed") else "done $event" }, "127.0.0.1:$port")
        }

        assertEquals(
            listOf(
                Request("GET /2018-06-01/runtime/invocation/next HTTP/1.1", ""),
                Request("POST /2018-06-01/runtime/invocation/r1/error HTTP/1.1", """{"errorMessage":"SNCF tracks not refreshed","errorType":"IllegalStateException"}"""),
                Request("GET /2018-06-01/runtime/invocation/next HTTP/1.1", ""),
                Request("POST /2018-06-01/runtime/invocation/r2/response HTTP/1.1", "done ok"),
                Request("GET /2018-06-01/runtime/invocation/next HTTP/1.1", ""),
            ),
            requests(),
        )
    }

    @Test
    fun `an invocation failed by an exception without name nor message, its error told by default`() {
        val (port, requests) = runtimeApi("fail")
        val anonymous = object : RuntimeException() {}

        assertFailsWith<IllegalArgumentException> { serveLambda({ throw anonymous }, "127.0.0.1:$port") }

        assertEquals(
            Request(
                "POST /2018-06-01/runtime/invocation/r1/error HTTP/1.1",
                """{"errorMessage":"$anonymous","errorType":"UnhandledException"}""",
            ),
            requests()[1],
        )
    }
}
