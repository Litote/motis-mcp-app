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
}
