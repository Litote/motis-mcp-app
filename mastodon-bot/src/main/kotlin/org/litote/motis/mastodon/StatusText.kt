package org.litote.motis.mastodon

/**
 * The text of a status as its author wrote it, from its HTML (`Status.content`): the paragraphs and line breaks as
 * spaces, the entities decoded; without the mentions (`@bot`, `@bot@example.social`), the links, nor the `#` of the
 * hashtags (their word is kept: `#Lyon` → `Lyon`).
 */
object StatusText {
    private val BREAKS = Regex("""<br\s*/?>|</p>\s*<p[^>]*>""", RegexOption.IGNORE_CASE)
    private val TAGS = Regex("""<[^>]*>""")
    private val ENTITIES = Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);""")
    private val MENTIONS = Regex("""(?<![\p{L}\p{N}_])@[\p{L}\p{N}_.-]+(?:@[\p{L}\p{N}.-]+)?""")
    private val LINKS = Regex("""https?://\S+""")
    private val HASHTAGS = Regex("""(?<![\p{L}\p{N}_&])#(?=[\p{L}\p{N}_])""")
    private val SPACES = Regex("""\s+""")

    private val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    fun of(html: String): String {
        val text = html.replace(BREAKS, " ").replace(TAGS, "").let(::decodeEntities)
        return text.replace(LINKS, " ").replace(MENTIONS, " ").replace(HASHTAGS, "").replace(SPACES, " ").trim()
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
