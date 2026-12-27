package org.litote.motis.mcp.apps

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.RegisteredResource
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CacheScope
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.litote.motis.mcp.MapTiles
import org.litote.motis.mcp.McpHost
import org.litote.motis.mcp.MotisMcpConfig
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** MIME type of MCP Apps HTML views (ext-apps specification). */
const val MCP_APP_MIME_TYPE: String = "text/html;profile=mcp-app"

/** Legacy flat `_meta` key for the view URI, still read by some hosts. */
private const val LEGACY_RESOURCE_URI_META_KEY: String = "ui/resourceUri"

/** Prefix of the URIs of the views. */
private const val VIEW_URI_PREFIX: String = "ui://motis/"

/**
 * Title of the view resource: pictograms, shown by the hosts whatever the language of the conversation (the view
 * translates its own headings).
 */
private const val VIEW_TITLE: String = "🗺️ 🚉 🧭 🚲"

/** Length of the version of a view in its URI: the start of the SHA-256 of its HTML, in hexadecimal. */
private const val VIEW_VERSION_LENGTH: Int = 12

/** How long the clients may keep the view read at its versioned URI: its HTML never changes, a new one has a new URI. */
private val VIEW_TTL: Duration = 1.days

/** Who can call a tool: the model, the view, or both (default). */
enum class ToolVisibility(val value: String) { MODEL("model"), APP("app") }

/**
 * File of the view of the tools: a single HTML file bundled by Vite (`ui/`) and copied to the `ui/` classpath folder.
 * One view for all the tools, which shows the view of the tool it renders (`ui/src/main.ts`): the hosts limit the size
 * of all the views of an app (2 MB for Claude), each view bundling the libraries again.
 */
private const val APP_VIEW_FILE: String = "app.html"

/**
 * The same view, not minified: served to Claude only, whose directory review must read the code of the pages (no
 * "scrambled" code). A file of the classpath only: its URI is the one of [APP_VIEW_FILE], with its own version.
 */
internal const val READABLE_VIEW_FILE: String = "app-readable.html"

/**
 * Files of the views before they were merged into [APP_VIEW_FILE]: the conversations of the hosts keep the URIs given by
 * the tools when they started, still served with the HTML of the view.
 */
internal val LEGACY_VIEW_FILES: Set<String> = setOf("explorer.html", "departures.html", "itinerary.html", "rentals.html")

/**
 * The view of the tools and its [html], at a [uri] versioned by the content of this HTML. The hosts cache the views by
 * URI (ChatGPT keeps them until the plugin is refreshed): a new HTML gets a new URI, read again by the hosts.
 */
class AppView(val html: String) {
    val version: String =
        MessageDigest.getInstance("SHA-256").digest(html.toByteArray()).toHexString().take(VIEW_VERSION_LENGTH)

    val uri: String = "$VIEW_URI_PREFIX$version/$APP_VIEW_FILE"

    /** `_meta` of a tool rendered by this view. */
    fun toolMeta(visibility: List<ToolVisibility>? = null): JsonObject =
        buildJsonObject {
            putJsonObject("ui") {
                put("resourceUri", uri)
                visibility?.let { v -> putJsonArray("visibility") { v.forEach { add(it.value) } } }
            }
            put(LEGACY_RESOURCE_URI_META_KEY, uri)
        }
}

/**
 * `_meta` of the view resources: CSP allowing the map tiles and overlays (the only external origins), a host border, and the
 * dedicated origin of the views ([domain], format defined by each host) if any.
 */
internal fun resourceMeta(tiles: MapTiles, domain: String? = null): JsonObject =
    buildJsonObject {
        putJsonObject("ui") {
            putJsonObject("csp") {
                putJsonArray("resourceDomains") { tiles.origins.forEach { add(it) } }
                putJsonArray("connectDomains") { tiles.origins.forEach { add(it) } }
            }
            put("prefersBorder", true)
            domain?.let { put("domain", it) }
        }
    }

/** Configuration of the maps of the views, read by `ui/src/shared/map.ts`. */
internal fun mapConfig(tiles: MapTiles): JsonObject =
    buildJsonObject {
        putJsonObject("tiles") {
            put("url", tiles.url)
            put("attribution", tiles.attribution)
        }
        tiles.vectorUrl?.let { url ->
            putJsonObject("vectorTiles") {
                put("url", url)
                put("attribution", tiles.vectorAttribution)
            }
        }
        putJsonArray("railOverlays") {
            tiles.railOverlays.forEach { overlay ->
                addJsonObject {
                    put("url", overlay.url)
                    put("attribution", overlay.attribution)
                    put("area", overlay.area.id)
                    put("minZoom", overlay.minZoom)
                    put("maxNativeZoom", overlay.maxNativeZoom)
                }
            }
        }
    }

/**
 * Adds the map configuration to the view, as a JSON data block (`<` escaped: the JSON cannot close the script element).
 */
internal fun injectTiles(html: String, tiles: MapTiles): String =
    html.replaceFirst(
        "<head>",
        """<head><script type="application/json" id="motis-map">${mapConfig(tiles).toString().replace("<", "\\u003c")}</script>""",
    )

/**
 * Adds the public origin of the web app ([publicUrl], MOTIS_PUBLIC_URL) to the view, as a JSON data block: its share
 * button opens the page of what it shows there (/v). Without it, the view has no share button.
 */
internal fun injectShare(html: String, publicUrl: String?): String =
    if (publicUrl == null) {
        html
    } else {
        val config = buildJsonObject { put("origin", publicUrl) }.toString().replace("<", "\\u003c")
        html.replaceFirst("<head>", """<head><script type="application/json" id="motis-share">$config</script>""")
    }

/** Reads the bundled HTML of the view from the classpath: [APP_VIEW_FILE] or [READABLE_VIEW_FILE]. */
internal fun loadView(file: String): String =
    AppView::class.java.getResource("/ui/$file")?.readText()
        ?: error("UI view $file not found in the classpath: run ./gradlew :core:buildUi")

/**
 * HTML of the view, with the configuration of the [tiles] and the public origin of the web app ([publicUrl], for its
 * share button): prepared once, as a server is created for each request in stateless mode (1 to 2 MB of HTML).
 */
fun loadAppView(tiles: MapTiles, publicUrl: String? = null, load: () -> String = { loadView(APP_VIEW_FILE) }): AppView =
    AppView(injectShare(injectTiles(load(), tiles), publicUrl))

/**
 * The view served to each host: minified, except for Claude ([READABLE_VIEW_FILE]). Each one is prepared at its first
 * use, then shared by the servers created for the requests: an instance keeps in memory only those it serves.
 */
class AppViews(config: MotisMcpConfig, load: (file: String) -> String = ::loadView) {
    private val minified: AppView by lazy { loadAppView(config.tiles, config.publicUrl) { load(APP_VIEW_FILE) } }
    private val readable: AppView by lazy { loadAppView(config.tiles, config.publicUrl) { load(READABLE_VIEW_FILE) } }

    /** The view of the endpoint of [host], null for the generic one. */
    operator fun get(host: McpHost?): AppView = if (host == McpHost.CLAUDE) readable else minified
}

/**
 * Registers the view as a `ui://` resource at its versioned URI, with a CSP allowing the [tiles].
 * Its other versions, its URI without version, and the URIs of the views it replaced ([LEGACY_VIEW_FILES]) are still
 * read, with the current HTML: the conversations of the hosts keep the URIs given by the tools when they started. Hence
 * the view reads the results of the previous versions of the tools.
 * Only the current versioned URI may be kept by the clients ([VIEW_TTL]): the others follow the current HTML.
 */
@OptIn(ExperimentalMcpApi::class)
fun Server.addAppResources(tiles: MapTiles, domain: String?, view: AppView) {
    val resourceMeta = resourceMeta(tiles, domain)
    fun read(uri: String) =
        ReadResourceResult(
            listOf(TextResourceContents(text = view.html, uri = uri, mimeType = MCP_APP_MIME_TYPE, meta = resourceMeta)),
            ttlMs = if (uri == view.uri) VIEW_TTL.inWholeMilliseconds else 0,
            cacheScope = CacheScope.Public,
        )
    addResources(
        listOf(
            RegisteredResource(
                Resource(
                    uri = view.uri,
                    name = APP_VIEW_FILE.removeSuffix(".html"),
                    title = VIEW_TITLE,
                    description = "Maps of stops, routes and reachable places, departures, itineraries and shared mobility",
                    mimeType = MCP_APP_MIME_TYPE,
                    meta = resourceMeta,
                ),
            ) { read(view.uri) },
        ),
    )
    val files = LEGACY_VIEW_FILES + APP_VIEW_FILE
    listOf("$VIEW_URI_PREFIX{version}/{file}", "$VIEW_URI_PREFIX{file}").forEach { uriTemplate ->
        addResourceTemplate(
            ResourceTemplate(
                uriTemplate = uriTemplate,
                name = "view",
                description = "Previous versions of the view, served with the current HTML",
                mimeType = MCP_APP_MIME_TYPE,
            ),
        ) { request, variables ->
            if (variables["file"] !in files) {
                throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Resource not found", buildJsonObject { put("uri", request.params.uri) })
            }
            read(request.params.uri)
        }
    }
}
