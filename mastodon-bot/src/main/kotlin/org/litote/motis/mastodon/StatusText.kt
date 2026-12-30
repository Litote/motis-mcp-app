package org.litote.motis.mastodon

/**
 * The text of a status as its author wrote it, from its HTML (`Status.content`): its lines (the line breaks and the
 * paragraphs, each line trimmed, without the empty ones), the entities decoded; without the mentions (`@bot`, `@bot@example.social`), the links, nor the `#` of the
 * hashtags (their word is kept: `#Lyon` → `Lyon`).
 *
 * With the [BotAccount] of the bot, only the text after its mention is read (`En train d'arriver @errance départs Gare
 * de Lyon` → `départs Gare de Lyon`): after its last mention followed by a text, else the whole status (the mention at
 * the end: `départs Gare de Lyon @errance`).
 */
object StatusText {
    private val BREAKS: Regex = Regex("""<br\s*/?>|</p>\s*<p[^>]*>""", RegexOption.IGNORE_CASE)
    private val TAGS: Regex = Regex("""<[^>]*>""")
    private val ENTITIES: Regex = Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);""")

    /** With all what is stuck to a mention: `@a@b.c@bob@d.e` would leave `@bob@d.e`. */
    private val MENTIONS: Regex = Regex("""(?<![\p{L}\p{N}_])@[\p{L}\p{N}_.-][\p{L}\p{N}_.@-]*""")
    private val LINKS: Regex = Regex("""https?://\S+""")
    private val HASHTAGS: Regex = Regex("""(?<![\p{L}\p{N}_&#])#+(?=[\p{L}\p{N}_])""")
    private val SPACES: Regex = Regex("""\s+""")
    private val NEW_LINES: Regex = Regex("""\r?\n""")

    private val NAMED: Map<String, String> = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    /** The account of the bot, to find its mentions in a status: its [url] (the link of a mention), its [username]. */
    data class BotAccount(val url: String?, val username: String)

    private val ANCHORS: Regex = Regex("""<a\s[^>]*>.*?</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HREF: Regex = Regex("""\shref\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    fun of(html: String, bot: BotAccount?): String {
        if (bot == null) return of(html)
        return ANCHORS.findAll(html)
            .filter { isMentionOf(it.value, bot) }
            .map { of(html.substring(it.range.last + 1)) }
            .lastOrNull { it.isNotEmpty() }
            ?: of(html)
    }

    /** Whether [anchor] links to [bot]: by its URL, else by its text (`@errance`, `@errance@example.social`). */
    private fun isMentionOf(anchor: String, bot: BotAccount): Boolean {
        val href = HREF.find(anchor)?.groupValues?.get(1)?.let(::decodeEntities)
        if (bot.url != null && href == bot.url) return true
        val text = decodeEntities(anchor.replace(TAGS, "")).trim()
        return text.equals("@${bot.username}", ignoreCase = true) || text.startsWith("@${bot.username}@", ignoreCase = true)
    }

    fun of(html: String): String {
        // the new lines of the source are spaces in HTML: only its breaks are lines
        val text = html.replace(NEW_LINES, " ").replace(BREAKS, "\n").replace(TAGS, "").let(::decodeEntities)
        // the # before the mentions: "@#bob" is one without it
        return text.replace(LINKS, " ").replace(HASHTAGS, "").replace(MENTIONS, " ")
            .lines()
            .map { it.replace(SPACES, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /**
     * [text] written by the bot, mentioning no one: it quotes the request, and the names of the timetables, where an `@`
     * would notify an account that asked nothing. Of the same length.
     */
    fun withoutMentions(text: String): String = text.replace('@', '\uFF20')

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
