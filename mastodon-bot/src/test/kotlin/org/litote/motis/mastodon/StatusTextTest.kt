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
    fun `remote mentions, entities, line breaks and hashtags are read as text`() {
        val html = """<p>@bot@errance.social Lille &amp; Roubaix&nbsp;→ Paris<br/>demain 8h #Lyon</p><p>https://example.org/x &#233;t&#xE9;</p>"""
        assertEquals("Lille & Roubaix → Paris demain 8h Lyon été", StatusText.of(html))
    }

    @Test
    fun `an e-mail address is not a mention, an unknown entity is kept`() {
        assertEquals("a b &foo; c", StatusText.of("<p>a b &foo; c</p>"))
        assertEquals("Saint-Michel-sur-Orge 8h", StatusText.of("<p>@bot Saint-Michel-sur-Orge 8h</p>"))
    }
}
