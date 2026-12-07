package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptsTest {
    @Test
    fun `names in another script than the Latin one`() {
        assertTrue("新大阪".hasNonLatinLetters())
        assertTrue("Αθήνα".hasNonLatinLetters())
        assertTrue("のぞみ340号".hasNonLatinLetters())
        assertFalse("Gérone".hasNonLatinLetters())
        assertFalse("Brux.-Midi/Brus.-Zuid".hasNonLatinLetters())
        assertFalse("SHIN-OSAKA".hasNonLatinLetters())
        assertFalse("Saint-Étienne – Châteaucreux (1)".hasNonLatinLetters())
    }

    @Test
    fun `English is asked after the language of the user written in Latin letters`() {
        assertEquals(listOf("fr", "en"), latinFallback(listOf("fr")))
        assertEquals(listOf("fr-FR", "en"), latinFallback(listOf("fr-FR")))
        assertEquals(listOf("en"), latinFallback(null))
        assertEquals(listOf("en"), latinFallback(emptyList()))
    }

    @Test
    fun `no fallback for a language written in another script, or English already asked`() {
        assertNull(latinFallback(listOf("ja")))
        assertNull(latinFallback(listOf("zh-TW")))
        assertNull(latinFallback(listOf("fr", "en")))
        assertNull(latinFallback(listOf("en-GB")))
    }
}
