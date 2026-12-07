package org.litote.motis.mcp.apps

import io.modelcontextprotocol.kotlin.sdk.server.RegisteredResource
import io.modelcontextprotocol.kotlin.sdk.server.Server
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
import java.security.MessageDigest

/** MIME type of MCP Apps HTML views (ext-apps specification). */
const val MCP_APP_MIME_TYPE = "text/html;profile=mcp-app"

/** Legacy flat `_meta` key for the view URI, still read by some hosts. */
private const val LEGACY_RESOURCE_URI_META_KEY = "ui/resourceUri"

/** Prefix of the URIs of the views. */
private const val VIEW_URI_PREFIX = "ui://motis/"

/** Length of the version of a view in its URI: the start of the SHA-256 of its HTML, in hexadecimal. */
private const val VIEW_VERSION_LENGTH = 12

/** Who can call a tool: the model, the view, or both (default). */
enum class ToolVisibility(val value: String) { MODEL("model"), APP("app") }

/**
 * MCP App views. Each one is a single HTML file bundled by Vite (`ui/`) and copied to the `ui/` classpath folder.
 * [title] is made of pictograms, shown by the hosts whatever the language of the conversation: the views translate
 * their own headings.
 */
enum class UiView(val file: String, val title: String, val description: String) {
    EXPLORER("explorer.html", "🗺️", "Map of stops, routes and reachable places"),
    DEPARTURES("departures.html", "🚉 ⇄", "Departures/arrivals of a stop and trip details"),
    ITINERARY("itinerary.html", "🧭", "Itineraries between two places"),
    RENTALS("rentals.html", "🚲", "Rental providers, stations and vehicles"),
    ;

    /** URI of the view at [version] of its HTML. */
    fun uri(version: String): String = "$VIEW_URI_PREFIX$version/$file"

    /** URI without version, given to the tools before the versioning of the views: still served. */
    val legacyUri: String get() = "$VIEW_URI_PREFIX$file"
}

/**
 * A view and its [html], at a [uri] versioned by the content of this HTML. The hosts cache the views by URI (ChatGPT
 * keeps them until the plugin is refreshed): a new HTML gets a new URI, read again by the hosts.
 */
class AppView(val view: UiView, val html: String) {
    val version: String =
        MessageDigest.getInstance("SHA-256").digest(html.toByteArray()).toHexString().take(VIEW_VERSION_LENGTH)

    val uri: String = view.uri(version)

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

/** The views of [loadViews], prepared once and shared by every server instance. */
class AppViews(views: Map<UiView, String>) {
    private val views: Map<UiView, AppView> = views.mapValues { (view, html) -> AppView(view, html) }

    init {
        require(views.keys == UiView.entries.toSet()) { "Missing views: ${UiView.entries - views.keys}" }
    }

    operator fun get(view: UiView): AppView = views.getValue(view)

    val all: Collection<AppView> get() = views.values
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

/** Configuration of the site of the views, read by `ui/src/shared/share.ts`: the public origin of the pages `/v`, if any. */
internal fun siteConfig(publicUrl: String): JsonObject = buildJsonObject { put("publicUrl", publicUrl) }

/** [json] in a JSON data block of id [id] (`<` escaped: the JSON cannot close the script element). */
private fun dataBlock(id: String, json: JsonObject): String =
    """<script type="application/json" id="$id">${json.toString().replace("<", "\\u003c")}</script>"""

/**
 * Adds the map configuration to the view, and the public origin of the web app ([publicUrl], to share what the view shows
 * as a link to its page `/v`) if any, as JSON data blocks.
 */
internal fun injectConfig(html: String, tiles: MapTiles, publicUrl: String? = null): String =
    html.replaceFirst(
        "<head>",
        "<head>" + dataBlock("motis-map", mapConfig(tiles)) + (publicUrl?.let { dataBlock("motis-site", siteConfig(it)) } ?: ""),
    )

/** Reads the bundled HTML of [view] from the classpath. */
fun loadView(view: UiView): String =
    UiView::class.java.getResource("/ui/${view.file}")?.readText()
        ?: error("UI view ${view.file} not found in the classpath: run ./gradlew :server:buildUi")

/**
 * HTML of the views, with the configuration of the [tiles] and the public origin of the web app ([publicUrl]): prepared
 * once, as a server is created for each request in stateless mode (about 1.7 MB of HTML).
 */
fun loadViews(tiles: MapTiles, publicUrl: String? = null, load: (UiView) -> String = ::loadView): AppViews =
    AppViews(UiView.entries.associateWith { injectConfig(load(it), tiles, publicUrl) })

/**
 * Registers every view as a `ui://` resource at its versioned URI, with a CSP allowing the [tiles].
 * The other versions of a view, and its URI without version, are still read, with the current HTML: the conversations
 * of the hosts keep the URIs given by the tools when they started. Hence the views read the results of the previous
 * versions of the tools.
 */
fun Server.addAppResources(tiles: MapTiles, domain: String?, views: AppViews) {
    val resourceMeta = resourceMeta(tiles, domain)
    fun read(view: AppView, uri: String) =
        ReadResourceResult(listOf(TextResourceContents(text = view.html, uri = uri, mimeType = MCP_APP_MIME_TYPE, meta = resourceMeta)))
    addResources(
        views.all.map { view ->
            RegisteredResource(
                Resource(
                    uri = view.uri,
                    name = view.view.file.removeSuffix(".html"),
                    title = view.view.title,
                    description = view.view.description,
                    mimeType = MCP_APP_MIME_TYPE,
                    meta = resourceMeta,
                ),
            ) { read(view, view.uri) }
        },
    )
    val byFile = views.all.associateBy { it.view.file }
    listOf("$VIEW_URI_PREFIX{version}/{file}", "$VIEW_URI_PREFIX{file}").forEach { uriTemplate ->
        addResourceTemplate(
            ResourceTemplate(
                uriTemplate = uriTemplate,
                name = "view",
                description = "Previous versions of the views, served with the current HTML",
                mimeType = MCP_APP_MIME_TYPE,
            ),
        ) { request, variables ->
            val view =
                byFile[variables["file"]]
                    ?: throw McpException(RPCError.ErrorCode.RESOURCE_NOT_FOUND, "Resource not found", buildJsonObject { put("uri", request.params.uri) })
            read(view, request.params.uri)
        }
    }
}
