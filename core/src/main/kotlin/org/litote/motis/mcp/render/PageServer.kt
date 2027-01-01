package org.litote.motis.mcp.render

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.litote.motis.mcp.SERVER_CAPABILITIES
import org.litote.motis.mcp.apps.AppView

/** The stateless protocol, whose clients need no handshake (`server/discover` only, given by the page). */
private const val STATELESS_PROTOCOL: String = "2026-07-28"

/**
 * What the viewer of the pages `/v` asks the MCP server before its first tool call, written in the page instead: its
 * protocol, its tools ([server], the one of the generic endpoint `/mcp`) and its [view]. The viewer then calls the tool at
 * once, without `initialize`, `tools/list` nor `resources/list`, and reads the HTML of the view by a GET, kept by the
 * browser and CloudFront, rather than by a `resources/read`, a POST downloading it again at each page.
 */
class PageServer(private val server: Server, private val view: AppView) {
    /** Path of the HTML of the view: its version is the hash of its content, so that it never changes. */
    val viewPath: String = "$VIEWS_PATH/app/${view.version}.html"

    /**
     * The JSON read by the viewer (web/src/pageServer.ts), for a script element: its `<` written <, so that no text
     * closes the element. The tools without what the viewer does not use: their descriptions and the schemas of their results.
     */
    val json: String by lazy {
        buildJsonObject {
            putJsonObject("discover") {
                putJsonArray("supportedVersions") { add(STATELESS_PROTOCOL) }
                put("capabilities", McpJson.encodeToJsonElement(ServerCapabilities.serializer(), SERVER_CAPABILITIES))
            }
            putJsonArray("tools") {
                server.tools.values.forEach { [tool] ->
                    addJsonObject {
                        put("name", tool.name)
                        put("inputSchema", McpJson.encodeToJsonElement(ToolSchema.serializer(), tool.inputSchema))
                        tool.meta?.let { put("_meta", it) }
                    }
                }
            }
            putJsonArray("resources") {
                server.resources.values.forEach { [resource] ->
                    addJsonObject {
                        put("uri", resource.uri)
                        put("name", resource.name)
                        resource.meta?.let { put("_meta", it) }
                    }
                }
            }
            putJsonObject("view") {
                put("uri", view.uri)
                put("url", viewPath)
            }
        }.toString().replace("<", "\\u003c")
    }

    /**
     * The HTML of the view at its [version], null for another one (the viewer reads it from the MCP server then). As a text:
     * it is not a page of the web app, only the sandbox of the views may run it.
     */
    fun view(version: String): SharedImages.Answer? =
        if (version != view.version) null else SharedImages.Answer(HttpStatusCode.OK, ContentType.Text.Plain.withParameter("charset", "utf-8"), viewBody, cacheSeconds = null)

    private val viewBody: ByteArray by lazy { view.html.toByteArray() }

    companion object {
        /** A year: the version of the view is in its path. */
        const val VIEW_CACHE_CONTROL: String = "public, max-age=31536000, immutable"
    }
}
