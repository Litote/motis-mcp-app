package org.litote.motis.mcp.render

import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ViewPagesTest {
    private val pages: ViewPages = ViewPages("Errance") { Instant.parse("2026-12-05T13:07:42Z") }

    private fun parameters(vararg values: Pair<String, String>) = parametersOf(values.associate { (name, value) -> name to listOf(value) })

    private fun meta(html: String, property: String): String? =
        Regex("""<meta (?:property|name)="${Regex.escape(property)}" content="([^"]*)" />""").find(html)?.groupValues?.get(1)

    @Test
    fun `the page of a departures board has the image of the board as link preview, at a time rounded to 5 minutes`() {
        val answer = pages.page("departures", parameters("stop" to "Lyon Part-Dieu", "lang" to "fr", "embed" to "1", "form" to "0", "count" to "3"), "https://errance.litote.org")
        assertEquals(HttpStatusCode.OK, answer.status)
        assertEquals(ViewPages.PAGE_CACHE_SECONDS, answer.cacheSeconds)
        val html = answer.text
        assertTrue("<html lang=\"fr\">" in html)
        assertTrue("<title>Départs · Lyon Part-Dieu — Errance</title>" in html, html)
        assertEquals("Départs · Lyon Part-Dieu", meta(html, "og:title"))
        assertEquals(
            "https://errance.litote.org/img/departures.png?stop=Lyon+Part-Dieu&amp;layout=card&amp;lang=fr&amp;at=2026-12-05T13%3A05%3A00Z",
            meta(html, "og:image"),
        )
        assertEquals("1200", meta(html, "og:image:width"))
        assertEquals("Départs · Lyon Part-Dieu", meta(html, "og:image:alt"))
        // the permalink of the page, without the arguments of its display
        assertEquals("https://errance.litote.org/v/departures?stop=Lyon+Part-Dieu&amp;lang=fr&amp;count=3", meta(html, "og:url"))
        assertEquals("summary_large_image", meta(html, "twitter:card"))
        assertTrue("""<script type="module" src="/viewer/viewer.js"></script>""" in html)
    }

    @Test
    fun `the preview of a page in the dark theme is the dark image, its permalink without theme`() {
        val html = pages.page("departures", parameters("stop" to "Lyon Part-Dieu", "theme" to "dark"), "https://errance.litote.org").text
        assertEquals(
            "https://errance.litote.org/img/departures.png?stop=Lyon+Part-Dieu&amp;layout=card&amp;theme=dark&amp;lang=en&amp;at=2026-12-05T13%3A05%3A00Z",
            meta(html, "og:image"),
        )
        assertEquals("https://errance.litote.org/v/departures?stop=Lyon+Part-Dieu", meta(html, "og:url"))
        val light = pages.page("departures", parameters("stop" to "Lyon Part-Dieu", "theme" to "light"), "https://errance.litote.org").text
        assertFalse("theme" in meta(html = light, "og:image").orEmpty())
    }

    @Test
    fun `the preview of a board of a given time is the image of that time`() {
        val html = pages.page("departures", parameters("stopId" to "stop", "time" to "2026-12-24T18:00:00Z"), "https://example.org").text
        assertTrue(meta(html, "og:image")!!.endsWith("at=2026-12-24T18%3A00%3A00Z"), meta(html, "og:image"))
        assertTrue("<html lang=\"en\">" in html)
        assertTrue("<title>Departures — Errance</title>" in html, "no stop name for a stop id")
        // a local time, as the form of the page writes it: read by the image in the time zone of the stop
        val local = pages.page("departures", parameters("stop" to "Nantes", "time" to "2026-12-24T14:00"), "https://example.org").text
        assertTrue(meta(local, "og:image")!!.endsWith("time=2026-12-24T14%3A00"), meta(local, "og:image"))
    }

    @Test
    fun `the page of the arrivals has their title`() {
        val html = pages.page("departures", parameters("stop" to "Toulouse", "arriveBy" to "true", "lang" to "fr"), "https://example.org").text
        assertTrue("<title>Arrivées · Toulouse — Errance</title>" in html, html)
        assertEquals("Arrivées · Toulouse", meta(html, "og:title"))
    }

    @Test
    fun `the canonical page in English is the one without language, its shared link keeps the language`() {
        val canonical = { html: String -> Regex("""<link rel="canonical" href="([^"]*)" />""").find(html)?.groupValues?.get(1) }
        val url = "https://errance.litote.org/v/journey?from=Lyon&amp;to=Grenoble"
        val page = { lang: String? ->
            val arguments = listOfNotNull("from" to "Lyon", "to" to "Grenoble", lang?.let { "lang" to it }, "embed" to "1")
            pages.page("journey", parameters(*arguments.toTypedArray()), "https://errance.litote.org").text
        }
        assertEquals(url, canonical(page(null)))
        assertEquals(url, canonical(page("en")))
        assertEquals(url, canonical(page("en-GB")))
        assertEquals("$url&amp;lang=en", meta(page("en"), "og:url"))
        assertEquals("$url&amp;lang=fr", canonical(page("fr")))
    }

    @Test
    fun `the page telling how to embed the views is served in the language of its URL, with the preview of the site`() {
        val html = pages.page("embed", parameters("lang" to "fr"), "https://errance.litote.org").text
        assertTrue("<title>Intégration — Errance</title>" in html, html)
        assertEquals("https://errance.litote.org/v/embed?lang=fr", meta(html, "og:url"))
        assertEquals("https://errance.litote.org/social-preview.png", meta(html, "og:image"))
    }

    @Test
    fun `the page telling how to ask the Mastodon bot is served in the language of its URL`() {
        val html = pages.page("bot", parameters("lang" to "fr"), "https://errance.litote.org").text
        assertTrue("<title>Bot Mastodon — Errance</title>" in html, html)
        assertEquals("https://errance.litote.org/v/bot?lang=fr", meta(html, "og:url"))
    }

    @Test
    fun `the page installing the bot is served in the language of its URL, shared without the outcome of an installation`() {
        val html = pages.page("bot-install", parameters("lang" to "fr", "error" to "denied"), "https://errance.litote.org").text
        assertTrue("<title>Votre propre bot — Errance</title>" in html, html)
        assertEquals("https://errance.litote.org/v/bot-install?lang=fr", meta(html, "og:url"))
    }

    @Test
    fun `the preview of a board at a time that is not one is the one of now, and a page without argument has no query`() {
        val html = pages.page("departures", parameters("stop" to "Lyon", "time" to "tomorrow"), "https://example.org").text
        assertTrue(meta(html, "og:image")!!.endsWith("at=2026-12-05T13%3A05%3A00Z"), meta(html, "og:image"))
        val empty = pages.page("rentals", parameters(), "https://example.org").text
        assertEquals("https://example.org/v/rentals", meta(empty, "og:url"))
        assertTrue("<title>Shared mobility — Errance</title>" in empty, empty)
    }

    @Test
    fun `a board without stop, or whose stop the images cannot draw, has the preview of the site`() {
        assertEquals("https://example.org/social-preview.png", meta(pages.page("departures", parameters(), "https://example.org").text, "og:image"))
        assertEquals(
            "https://example.org/social-preview.png",
            meta(pages.page("departures", parameters("stop" to "東京"), "https://example.org").text, "og:image"),
        )
    }

    @Test
    fun `the image keeps the arguments whatever their case, and the description names the source of the data`() {
        val html = pages.page("departures", parameters("Stop" to "Lyon"), "https://example.org").text
        assertTrue(meta(html, "og:image")!!.startsWith("https://example.org/img/departures.png?stop=Lyon&amp;"), meta(html, "og:image"))
        assertTrue(meta(html, "og:description")!!.endsWith("from open data (Transitous)."))
        val other = ViewPages("Example", source = "motis.example.org").page("journey", parameters(), "https://example.org").text
        assertTrue(meta(other, "og:description")!!.endsWith("from open data (motis.example.org)."), meta(other, "og:description"))
        // in the language of the page
        val french = pages.page("departures", parameters("lang" to "fr"), "https://example.org").text
        assertTrue(meta(french, "og:description")!!.startsWith("Transports en commun du monde entier"), meta(french, "og:description"))
    }

    @Test
    fun `a time with its offset but without seconds is the time of the preview`() {
        val html = pages.page("departures", parameters("stop" to "Lyon", "time" to "2026-12-24T18:00+01:00"), "https://example.org").text
        assertTrue(meta(html, "og:image")!!.endsWith("at=2026-12-24T17%3A00%3A00Z"), meta(html, "og:image"))
        assertEquals(Instant.parse("2026-12-24T18:00:00Z"), parseInstant("2026-12-24T18:00Z"))
    }

    @Test
    fun `the links of a page are on the configured public origin, not the one of the request`() {
        val html = ViewPages("Errance", publicOrigin = "https://errance.litote.org").page("departures", parameters("stop" to "Lyon"), "https://evil.example").text
        assertEquals("https://errance.litote.org/v/departures?stop=Lyon", meta(html, "og:url"))
        assertTrue(meta(html, "og:image")!!.startsWith("https://errance.litote.org/img/"))
        assertFalse("evil.example" in html)
    }

    @Test
    fun `a server without images has the preview of the site`() {
        val html = ViewPages("Errance", drawsImages = false).page("departures", parameters("stop" to "Lyon"), "https://example.org").text
        assertEquals("https://example.org/social-preview.png", meta(html, "og:image"))
    }

    @Test
    fun `the offset of a time written as is in a URL is read`() {
        // the + decoded as a space
        val html = pages.page("departures", parameters("stop" to "Lyon", "time" to "2026-12-24T18:00:00 01:00"), "https://example.org").text
        assertTrue(meta(html, "og:image")!!.endsWith("at=2026-12-24T17%3A00%3A00Z"), meta(html, "og:image"))
    }

    @Test
    fun `the views without image have the preview of the site`() {
        val html = pages.page("area", parameters("place" to "Paris"), "https://example.org").text
        assertEquals("Map of an area · Paris", meta(html, "og:title"))
        assertEquals("https://example.org/social-preview.png", meta(html, "og:image"))
    }

    @Test
    fun `a place given at its position is titled by its name`() {
        val html = pages.page("journey", parameters("from" to "Lyon@45.75781,4.83201", "to" to "Paris"), "https://example.org").text
        assertEquals("Journey · Lyon → Paris", meta(html, "og:title"))
    }

    @Test
    fun `a journey between two places has the image of its itineraries`() {
        val html = pages.page("journey", parameters("from" to "Paris", "to" to "Lyon", "maxTransfers" to "1"), "https://example.org").text
        assertEquals("Journey · Paris → Lyon", meta(html, "og:title"))
        // the options of the itineraries kept: they change them
        assertEquals(
            "https://example.org/img/journey.png?from=Paris&amp;to=Lyon&amp;maxTransfers=1&amp;layout=card&amp;lang=en&amp;at=2026-12-05T13%3A05%3A00Z",
            meta(html, "og:image"),
        )
        // the position of the user as origin
        assertEquals(
            "https://example.org/img/journey.png?position=48.87%2C2.35&amp;to=Lyon&amp;layout=card&amp;lang=en&amp;at=2026-12-05T13%3A05%3A00Z",
            meta(pages.page("journey", parameters("position" to "48.87,2.35", "to" to "Lyon"), "https://example.org").text, "og:image"),
        )
        // a local time: the journey of that time, read by the image in the time zone of its origin
        assertEquals(
            "https://example.org/img/journey.png?from=Paris&amp;to=Lyon&amp;layout=card&amp;lang=en&amp;time=2026-12-24T18%3A00",
            meta(pages.page("journey", parameters("from" to "Paris", "to" to "Lyon", "time" to "2026-12-24T18:00"), "https://example.org").text, "og:image"),
        )
        // without one of its places, or with a name the fonts of the images cannot draw: the preview of the site
        assertEquals("https://example.org/social-preview.png", meta(pages.page("journey", parameters("to" to "Lyon"), "https://example.org").text, "og:image"))
        assertEquals("https://example.org/social-preview.png", meta(pages.page("journey", parameters("from" to "東京", "to" to "京都"), "https://example.org").text, "og:image"))
    }

    @Test
    fun `the page is in the language of the viewer, its image in English when the font has not the script of the language`() {
        val html = pages.page("departures", parameters("stop" to "Kyoto", "lang" to "ja"), "https://example.org").text
        assertTrue("<html lang=\"ja\">" in html)
        assertEquals("発車 · Kyoto", meta(html, "og:title"))
        assertTrue("&amp;lang=en&amp;" in meta(html, "og:image")!!, meta(html, "og:image"))
        val lang = { tag: String -> Regex("<html lang=\"([^\"]+)\">").find(pages.page("line", parameters("lang" to tag), "https://example.org").text)?.groupValues?.get(1) }
        assertEquals("zh-Hant", lang("zh-TW"))
        assertEquals("zh-Hans", lang("zh-Hans-HK"))
        assertEquals("zh-Hans", lang("zh"))
        assertEquals("nb", lang("no"))
    }

    @Test
    fun `the views opened from a link have their own title`() {
        assertTrue("<title>Trip — Errance</title>" in pages.page("trip", parameters("tripId" to "x"), "https://example.org").text)
        assertTrue("<title>Line — Errance</title>" in pages.page("line", parameters("routeIdx" to "3"), "https://example.org").text)
    }

    @Test
    fun `the texts of the URL are escaped`() {
        val html = pages.page("departures", parameters("stop" to "<script>\"&"), "https://example.org").text
        assertFalse("<script>\"" in html)
        assertTrue("&lt;script&gt;&quot;&amp;" in html)
    }

    @Test
    fun `an unknown view is not found`() {
        assertEquals(HttpStatusCode.NotFound, pages.page("unknown", parameters(), "https://example.org").status)
        assertTrue("<a href=\"/\">" in pages.page("unknown", parameters(), "https://example.org").text)
    }

    @Test
    fun `the public origin comes from the proxy headers, else from the host`() {
        assertEquals("https://errance.litote.org", publicOrigin("abc.lambda-url.eu-west-3.on.aws", "errance.litote.org", null))
        assertEquals("http://localhost:3001", publicOrigin("localhost:3001", null, null))
        assertEquals("https://example.org", publicOrigin("example.org", null, null))
        assertEquals("http://example.org", publicOrigin("example.org", null, "http"))
        assertEquals("https://a.example", publicOrigin("x", "a.example, b.example", "https, http"))
    }
}
