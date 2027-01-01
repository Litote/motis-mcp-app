package org.litote.motis.mcp.render

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.formUrlEncode
import io.ktor.server.application.Application
import io.ktor.server.request.host
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.application.ApplicationCall
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import org.litote.motis.mcp.MotisGateway

/** Path of the views without an assistant: `/v/<view>?<arguments of its tool>`. */
const val VIEWS_PATH: String = "/v"

/**
 * Pages of the views without an assistant (`/v/departures?stop=Lyon%20Part-Dieu`): the page loads the viewer of the web
 * app (`/viewer/viewer.js`, built by web/), which calls the tool of the view with the arguments of the URL and shows its
 * view, as the chat does after a tool call of the model.
 *
 * The server writes the head of the page: its title and its link preview (Open Graph), read by the crawlers of the
 * social networks (Mastodon…), which do not run the JavaScript. The preview of a departures board is its image
 * ([SharedImages]) at the time of the page, rounded to 5 minutes so that the Mastodon servers fetching the preview of a
 * post within seconds get the same image, from the cache. No tool is called to write the page.
 */
class ViewPages(
    private val site: String,
    /** False when the server cannot draw the images (no native library of resvg): the previews are the one of the site. */
    private val drawsImages: Boolean = true,
    /** The source of the data (Transitous, else the host of the MOTIS server), in the description of the pages. */
    private val source: String? = "Transitous",
    /** The public origin of the web app (MOTIS_PUBLIC_URL), else the one of each request. */
    private val publicOrigin: String? = null,
    /** What the viewer asks the MCP server before calling the tool, given by the page; null: the viewer asks it. */
    internal val server: PageServer? = null,
    private val clock: () -> Instant = Instant::now,
) {
    /** A view: its tool (for the web viewer), its title, what it shows (from the arguments) and its image, if any. */
    private class PageView(
        val titleKey: String,
        val subject: (Parameters) -> String?,
        /** Arguments of the URL kept in the URL of its image, if it has one. */
        val imageArguments: Set<String>? = null,
        /** True when the URL has what its image needs, which can be drawn. */
        val hasImage: (Parameters) -> Boolean = { false },
        /** True when its image reads a local `time` (without offset) in the time zone of the place, as the tool. */
        val localTime: Boolean = false,
        /** Title of the page of the arrivals (`arriveBy=true`), when it is not [titleKey]. */
        val arrivalsTitleKey: String = titleKey,
    )

    private val views: Map<String, PageView> =
        mapOf(
            "departures" to
                PageView(
                    "viewer.view.departures",
                    { it.placeName("stop") },
                    imageArguments = setOf("stop", "stopId", "arriveBy", "station", "lines", "modes", "via"),
                    // a stop, whose name the fonts of the images can draw (else the image is refused)
                    hasImage = { p -> !p["stopId"].isNullOrBlank() || p["stop"]?.takeIf { it.isNotBlank() }?.let(DeparturesImage::drawable) == true },
                    localTime = true,
                    arrivalsTitleKey = "viewer.field.arrivals",
                ),
            "trip" to PageView("viewer.view.trip", { null }),
            "journey" to
                PageView(
                    "viewer.view.journey",
                    { p -> listOfNotNull(p.placeName("from"), p.placeName("to")).takeIf { it.isNotEmpty() }?.joinToString(" → ") },
                    imageArguments = setOf("from", "position", "to", "arriveBy", "modes", "itinerary") + SharedImages.JOURNEY_OPTIONS,
                    // both places (the position of the user without 'from'), whose names the fonts of the images can draw
                    hasImage = { p ->
                        val drawable = { name: String -> p[name]?.takeIf(String::isNotBlank)?.let(DeparturesImage::drawable) == true }
                        drawable("to") && (drawable("from") || (p["from"].isNullOrBlank() && !p["position"].isNullOrBlank()))
                    },
                    localTime = true,
                ),
            "area" to PageView("viewer.view.area", { it.placeName("place") }),
            "line" to PageView("viewer.view.line", { null }),
            "reach" to PageView("viewer.view.reach", { it.placeName("place") }),
            "rentals" to PageView("viewer.view.rentals", { it.placeName("place") }),
            // not a view: the page telling how to embed the views (web/src/viewer/EmbedHelp.tsx)
            "embed" to PageView("viewer.view.embed", { null }),
            // the page telling how to ask the Mastodon bot (web/src/viewer/BotHelp.tsx)
            "bot" to PageView("viewer.view.bot", { null }),
            // the page of the installation of the bot on one's own account (web/src/viewer/BotInstall.tsx)
            "bot-install" to PageView("viewer.view.botInstall", { null }),
        )

    /** The page of [view] for the URL [parameters], served at [publicOrigin], else at [requestOrigin]. */
    fun page(view: String, parameters: Parameters, requestOrigin: String): SharedImages.Answer {
        // the configured origin: not one a request can choose (its headers), in a page cached for everyone
        val origin = publicOrigin ?: requestOrigin
        val page = views[view] ?: return notFound(parameters)
        // the texts of the page in the language of the viewer, its image in one of the languages of the images
        val messages = Messages.page(parameters["lang"])
        val description = messages.t("viewer.description") + (source?.let { " ($it)" } ?: "") + "."
        val subject = page.subject(parameters)?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SUBJECT)
        val titleKey = if (parameters["arriveBy"] == "true") page.arrivalsTitleKey else page.titleKey
        val heading = listOfNotNull(messages.t(titleKey), subject).joinToString(" · ")
        // without the outcome of an installation of the bot (BotInstall.tsx): the page to share is the one of the form
        val excluded = setOf("embed", "theme", "share", "form", "installed", "error")
        val permalink = "$origin$VIEWS_PATH/$view" + query(parameters, exclude = excluded)
        // for the search engines: `lang=en` is the page without language, else a duplicate of it (they run the page in
        // English). Not in the shared link (og:url), where a page without language is in the one of its reader
        val canonical =
            if (messages.language == Messages.page(null).language) "$origin$VIEWS_PATH/$view" + query(parameters, exclude = excluded + "lang") else permalink
        val image =
            page.imageArguments?.takeIf { drawsImages && page.hasImage(parameters) }?.let { kept ->
                val arguments = Parameters.build {
                    // the names of the image: Ktor reads the parameters ignoring their case (Stop=Lyon), the image too
                    kept.forEach { name -> parameters.getAll(name)?.let { appendAll(name, it) } }
                    append("layout", Layout.CARD.value)
                    // the theme of the page, when it chooses the dark one: the preview of its link in the same colors
                    if (Theme.of(parameters["theme"]) == Theme.DARK) append("theme", Theme.DARK.value)
                    append("lang", Messages.of(parameters["lang"]).language)
                    val time = parameters["time"]?.trim()?.takeIf { it.isNotEmpty() }
                    val instant = time?.let(::instantOrNull)
                    // a local time: the one of the shared page, read by the image in the time zone of its stop or origin
                    if (instant == null && time != null && page.localTime && isLocalTime(time)) append("time", time) else append("at", (instant ?: now()).toString())
                }
                Preview("$origin$IMAGES_PATH/$view.png?${arguments.formUrlEncode()}", 1200, 630, heading)
            } ?: Preview("$origin/social-preview.png", 1280, 640, DEFAULT_IMAGE_ALT)
        val viewer = if (view in HELP_PAGES) "" else server?.let { viewerHead(it, parameters) }.orEmpty()
        val html =
            """
            |<!doctype html>
            |<html lang="${messages.language}">
            |  <head>
            |    <meta charset="utf-8" />
            |    <meta name="viewport" content="width=device-width, initial-scale=1" />
            |    <meta name="color-scheme" content="light dark" />
            |    <title>${escape("$heading — $site")}</title>
            |    <link rel="icon" href="/logo.svg" type="image/svg+xml" />
            |    <meta name="description" content="${escape(description)}" />
            |    <link rel="canonical" href="${escape(canonical)}" />
            |    <meta property="og:type" content="website" />
            |    <meta property="og:site_name" content="${escape(site)}" />
            |    <meta property="og:title" content="${escape(heading)}" />
            |    <meta property="og:description" content="${escape(description)}" />
            |    <meta property="og:url" content="${escape(permalink)}" />
            |    <meta property="og:image" content="${escape(image.url)}" />
            |    <meta property="og:image:width" content="${image.width}" />
            |    <meta property="og:image:height" content="${image.height}" />
            |    <meta property="og:image:alt" content="${escape(image.alt)}" />
            |    <meta name="twitter:card" content="summary_large_image" />
            |$viewer    <script type="module" src="/viewer/viewer.js"></script>
            |  </head>
            |  <body>
            |    <div id="root"><noscript><h1>${escape(heading)}</h1><img src="${escape(image.url)}" alt="${escape(image.alt)}" width="600" /></noscript></div>
            |  </body>
            |</html>
            |
            """.trimMargin()
        return SharedImages.Answer(HttpStatusCode.OK, ContentType.Text.Html.withParameter("charset", "utf-8"), html.toByteArray(), PAGE_CACHE_SECONDS)
    }

    /**
     * The head of a page for its viewer: what it knows of the [server], and the HTML of the view downloaded from the start when
     * the URL has a search, whose result is shown in it.
     */
    private fun viewerHead(server: PageServer, parameters: Parameters): String {
        val preload = if (parameters.names().all { it in DISPLAY_PARAMETERS }) "" else """    <link rel="preload" href="${server.viewPath}" as="fetch" crossorigin />""" + "\n"
        return preload + """    <script type="application/json" id="mcp-server">${server.json}</script>""" + "\n"
    }

    /** The page of an unknown view (`/v/DEPARTURES`): a link to the web app, not a blank page. */
    private fun notFound(parameters: Parameters): SharedImages.Answer {
        val messages = Messages.page(parameters["lang"])
        val html =
            """
            |<!doctype html>
            |<html lang="${messages.language}">
            |  <head>
            |    <meta charset="utf-8" />
            |    <meta name="viewport" content="width=device-width, initial-scale=1" />
            |    <meta name="robots" content="noindex" />
            |    <title>${escape(site)}</title>
            |  </head>
            |  <body><p>404 · <a href="/">${escape(site)}</a></p></body>
            |</html>
            |
            """.trimMargin()
        return SharedImages.Answer(HttpStatusCode.NotFound, ContentType.Text.Html.withParameter("charset", "utf-8"), html.toByteArray(), PAGE_CACHE_SECONDS)
    }

    private class Preview(val url: String, val width: Int, val height: Int, val alt: String)

    /** The `time` of the URL when it is an instant (the + of an offset written as is in a URL is decoded as a space). */
    private fun instantOrNull(time: String): Instant? =
        try {
            parseInstant(time)
        } catch (_: DateTimeParseException) {
            null
        }

    private fun isLocalTime(time: String): Boolean =
        try {
            LocalDateTime.parse(time.replace(' ', 'T'))
            true
        } catch (_: DateTimeParseException) {
            false
        }

    /** Time of the preview without time: now, rounded down to 5 minutes. */
    private fun now(): Instant = clock().truncatedTo(ChronoUnit.MINUTES).let { it.minusSeconds(it.epochSecond / 60 % 5 * 60) }

    private fun query(parameters: Parameters, exclude: Set<String>): String {
        val kept = Parameters.build { parameters.entries().filter { (name, _) -> name !in exclude }.forEach { (name, values) -> appendAll(name, values) } }
        return if (kept.isEmpty()) "" else "?" + kept.formUrlEncode()
    }

    companion object {
        /** A minute: the time of the preview changes every 5 minutes. */
        const val PAGE_CACHE_SECONDS: Int = 60

        private const val MAX_SUBJECT: Int = 120

        /** The pages without a view: they do not call the MCP server. */
        private val HELP_PAGES: Set<String> = setOf("embed", "bot", "bot-install")

        /** Parameters of the display of a page, without a search. */
        private val DISPLAY_PARAMETERS: Set<String> = setOf("lang", "theme", "embed", "share", "form")

        private const val DEFAULT_IMAGE_ALT: String = "A journey from Paris to Frankfurt: the connections, the map and the itinerary"

        private fun escape(text: String): String =
            text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

/**
 * The public origin of a request (e.g. `https://errance.litote.org`): its `X-Forwarded-Host` (set by CloudFront, whose
 * origin request is sent to the host of the function URL, or by a reverse proxy) else its host, in https unless it is
 * a local address or `X-Forwarded-Proto` says http.
 */
internal fun publicOrigin(host: String, forwardedHost: String?, forwardedProto: String?): String {
    val shown = forwardedHost?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() } ?: host
    val local = shown.startsWith("localhost") || shown.startsWith("127.0.0.1") || shown.startsWith("[::1]")
    val proto = forwardedProto?.substringBefore(',')?.trim()?.takeIf { it == "http" || it == "https" } ?: if (local) "http" else "https"
    return "$proto://$shown"
}

/** The place given in [name], by its name: without its position (`Lyon@45.76,4.83`, a place chosen in a suggestion). */
private fun Parameters.placeName(name: String): String? = get(name)?.let { MotisGateway.parseNamedCoordinates(it)?.first ?: it }

/** The pages of [pages] at `/v/<view>`, by GET and HEAD (allowed by CloudFront, and by link checkers). */
fun Application.viewPages(pages: ViewPages) {
    routing {
        pages.server?.let { server ->
            // the HTML of the view, for the viewer: no longer there once another version is deployed
            get("$VIEWS_PATH/app/{file}") {
                val answer = server.view(call.parameters["file"].orEmpty().removeSuffix(".html"))
                if (answer == null) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondBytes(ByteArray(0), status = HttpStatusCode.NotFound)
                } else {
                    call.response.header(HttpHeaders.CacheControl, PageServer.VIEW_CACHE_CONTROL)
                    call.respondBytes(answer.body, answer.contentType, answer.status)
                }
            }
        }
        // with a slash after the view too, added by some tools copying a link
        listOf("$VIEWS_PATH/{view}", "$VIEWS_PATH/{view}/").forEach { path ->
            route(path) {
                get { respondPage(call, pages, head = false) }
                head { respondPage(call, pages, head = true) }
            }
        }
    }
}

private suspend fun respondPage(call: ApplicationCall, pages: ViewPages, head: Boolean) {
    val origin =
        publicOrigin(
            call.request.headers[HttpHeaders.Host] ?: call.request.host(),
            call.request.headers["X-Forwarded-Host"],
            call.request.headers["X-Forwarded-Proto"],
        )
    val answer = pages.page(call.parameters["view"].orEmpty(), call.request.queryParameters, origin)
    answer.cacheSeconds?.let { call.response.header(HttpHeaders.CacheControl, "public, max-age=$it") }
    if (head) {
        // the headers of the GET, without its body
        call.respond(
            object : OutgoingContent.NoContent() {
                override val status: HttpStatusCode = answer.status
                override val contentType: ContentType = answer.contentType
                override val contentLength: Long = answer.body.size.toLong()
            },
        )
    } else {
        call.respondBytes(answer.body, answer.contentType, answer.status)
    }
}
