package org.litote.motis.mastodon

import kotlin.test.Test
import kotlin.test.assertEquals

class StatusTextTest {
    @Test
    fun `the mentions, links and markup of a status are left out`() {
        val html =
            """<p><span class="h-card" translate="no"><a href="https://example.social/@bot" class="u-url mention">@<span>bot</span></a></span> départs Gare de Lyon</p>"""
        assertEquals("départs Gare de Lyon", StatusText.of(html))
    }

    @Test
    fun `remote mentions, entities, lines and hashtags are read as text`() {
        val html = """<p>@bot@errance.social Lille &amp; Roubaix&nbsp;→ Paris<br/>demain 8h #Lyon</p><p>https://example.org/x &#233;t&#xE9;</p>"""
        assertEquals("Lille & Roubaix → Paris\ndemain 8h Lyon\nété", StatusText.of(html))
    }

    @Test
    fun `the line of the mention alone, the empty lines and the new lines of the source are left out`() {
        val html = "<p><span class=\"h-card\"><a href=\"https://example.social/@bot\">@<span>bot</span></a></span><br />Paris<br /><br />Avignon<br>\ndemain</p>"
        assertEquals("Paris\nAvignon\ndemain", StatusText.of(html))
        assertEquals("Paris Avignon", StatusText.of("<p>Paris\nAvignon</p>"))
    }

    @Test
    fun `an e-mail address is not a mention, an unknown entity is kept`() {
        assertEquals("a b &foo; c", StatusText.of("<p>a b &foo; c</p>"))
        // the hour of an arrival (Paris.Avignon <18h), escaped in the HTML of the status
        assertEquals("Paris.Avignon <18h", StatusText.of("<p>@bot Paris.Avignon &lt;18h</p>"))
        assertEquals("Saint-Michel-sur-Orge 8h", StatusText.of("<p>@bot Saint-Michel-sur-Orge 8h</p>"))
    }

    @Test
    fun `with the account of the bot, only the text after its mention is read`() {
        val bot = StatusText.BotAccount("https://example.social/@errance", "errance")
        fun mention(href: String = "https://example.social/@errance", name: String = "errance") =
            """<span class="h-card"><a href="$href" class="u-url mention">@<span>$name</span></a></span>"""
        val alice = mention("https://other.social/@alice", "alice")
        // the message of the author before the mention is left out
        assertEquals(
            "prochains départs Gare de Lyon",
            StatusText.of("<p>En train d'arriver à Gare de Lyon ${mention()} prochains départs Gare de Lyon</p>", bot),
        )
        // on several lines, the other mentions after it left out
        assertEquals("Paris\nAvignon", StatusText.of("<p>Bonjour<br>${mention()} $alice Paris<br>Avignon</p>", bot))
        // the mention at the end, or alone: the whole status
        assertEquals("départs Gare de Lyon", StatusText.of("<p>départs Gare de Lyon ${mention()}</p>", bot))
        // the last mention followed by a text
        assertEquals("Lyon", StatusText.of("<p>${mention()} salut ${mention()} Lyon ${mention()}</p>", bot))
        // the mention of a remote server, found by its text: its URL is not the one known
        assertEquals("Lyon", StatusText.of("<p>coucou ${mention("https://remote.example/users/errance", "errance@example.social")} Lyon</p>", bot))
        // the mentions of others only: the whole status
        assertEquals("coucou Lyon", StatusText.of("<p>coucou $alice Lyon</p>", bot))
    }

    @Test
    fun `no mention is left by the removal of a hashtag or of another mention`() {
        listOf("@#bob@evil.social", "@##bob@evil.social", "@x@y.z@bob@evil.social", "@@bob@evil.social", "#@bob@evil.social", "@&#35;bob@evil.social").forEach {
            assertEquals("Lyon", StatusText.of("<p>$it Lyon</p>").trimStart('@', '#', ' '), it)
        }
        // a long one is read in a time that does not explode
        listOf("@a", "#", "@", "@#").forEach { StatusText.of("<p>${it.repeat(50_000)}</p>") }
    }
}
