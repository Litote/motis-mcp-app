package org.litote.motis.mastodon

/**
 * The text of a status as its author wrote it, from its HTML (`Status.content`): its lines (the line breaks and the
 * paragraphs, each line trimmed, without the empty ones), the entities decoded; without the mentions (`@bot`, `@bot@example.social`), the links, nor the `#` of the
 * hashtags (their word is kept: `#Lyon` → `Lyon`).
 */
object StatusText {
    private val BREAKS: Regex = Regex("""<br\s*/?>|</p>\s*<p[^>]*>""", RegexOption.IGNORE_CASE)
    private val TAGS: Regex = Regex("""<[^>]*>""")
    private val ENTITIES: Regex = Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);""")
    private val MENTIONS: Regex = Regex("""(?<![\p{L}\p{N}_])@[\p{L}\p{N}_.-]+(?:@[\p{L}\p{N}.-]+)?""")
    private val LINKS: Regex = Regex("""https?://\S+""")
    private val HASHTAGS: Regex = Regex("""(?<![\p{L}\p{N}_&])#(?=[\p{L}\p{N}_])""")
    private val SPACES: Regex = Regex("""\s+""")
    private val NEW_LINES: Regex = Regex("""\r?\n""")

    private val NAMED: Map<String, String> = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    fun of(html: String): String {
        // the new lines of the source are spaces in HTML: only its breaks are lines
        val text = html.replace(NEW_LINES, " ").replace(BREAKS, "\n").replace(TAGS, "").let(::decodeEntities)
        return text.replace(LINKS, " ").replace(MENTIONS, " ").replace(HASHTAGS, "")
            .lines()
            .map { it.replace(SPACES, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun decodeEntities(text: String): String =
        text.replace(ENTITIES) { match ->
            val name = match.groupValues[1]
            when {
                name.startsWith("#x") -> name.drop(2).toIntOrNull(16)?.let(::codePoint)
                name.startsWith("#") -> name.drop(1).toIntOrNull()?.let(::codePoint)
                else -> NAMED[name]
            } ?: match.value
        }

    private fun codePoint(value: Int): String? = runCatching { String(Character.toChars(value)) }.getOrNull()
}
