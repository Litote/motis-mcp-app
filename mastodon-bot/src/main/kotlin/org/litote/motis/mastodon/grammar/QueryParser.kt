package org.litote.motis.mastodon.grammar

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException

/**
 * Reads the text of a mention (without the mentions and links, see `StatusText`) as a [BotQuery]. First the short syntax,
 * quick to type on a phone, the same in every language:
 * - `Paris Gare de Lyon.Avignon après-demain`: a journey, its two places separated by a point;
 * - `Avignon TGV`, or `Avignon TGV,D`: the departures of a stop; `Avignon TGV,A`: its arrivals;
 * - `Paris.Avignon 18h,A`: a journey arriving by 18:00;
 * - the time at the end, before the `,A` or `,D`.
 *
 * Then, as a fallback, the words of the [Lexicon] of its language, and the syntax that every language shares:
 * - `Lille → Paris` (or `->`, `>`): a journey;
 * - a hour: `8h`, `8h15`, `08:00`, `8.30`, `8am`, and the hour suffixes of the language (`8 Uhr`); a date `2026-12-24`;
 * - a place alone: its next departures.
 *
 * In its language: `départs Gare de Lyon`, `de Lille à Paris demain à 8h`, `arrivée avant 9h`...
 * The words are matched ignoring case and accents, as whole words.
 */
class QueryParser(private val maxRoutes: Int = MAX_ROUTES) {
    /** A query, and whether the words of a language made it (a place alone does not). */
    private class Parsed(val query: BotQuery, val structured: Boolean)

    /**
     * The query of [text], written in [language] if known: read with the words of that language first, then of the
     * others when they do not understand it (a status written in another language than the one of its client).
     */
    fun parse(text: String, language: String?): BotQuery {
        val attempts = Lexicon.ordered(language).asSequence().map { parse(text, it) }
        return (attempts.firstOrNull { it.structured } ?: parse(text, Lexicon.of(language) ?: Lexicon.default)).query
    }

    private fun parse(text: String, lexicon: Lexicon): Parsed {
        val whole = Phrase(trimPunctuation(text.replace(Regex("\\s+"), " ").trim()))
        if (whole.text.isEmpty() || lexicon.help.any { fold(it) == whole.folded }) return Parsed(BotQuery.Help, structured = false)
        // ",A" (arrivals, or a journey arriving by its time) or ",D" (departures) at the end
        val flag = FLAG.find(whole.folded)
        val arrival = flag?.let { it.groupValues[1] == "a" }
        val cleaned = flag?.let { Phrase(trimPunctuation(whole.text.substring(0, it.range.first))) } ?: whole
        val timed = extractTime(cleaned, lexicon)
        val rest = Phrase(trimPunctuation(timed.rest.text.trim()))
        if (rest.text.isEmpty()) return Parsed(BotQuery.Help, structured = flag != null)
        return pointJourney(rest, lexicon, timed, arrival)
            ?: arrowJourney(rest, lexicon, timed, arrival)
            ?: departures(rest, lexicon, timed, arrival)
            ?: wordJourney(rest, lexicon, timed, arrival)
            ?: Parsed(BotQuery.Departures(rest.text, arrival == true, timed.time), structured = flag != null)
    }

    /**
     * `Paris Gare de Lyon.Avignon`: a journey cut at a point, the points of the abbreviations (`St. Gallen`) and of the
     * numbers (`8.30`) last, each cut tried in turn as the words of a journey are.
     */
    private fun pointJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val points = rest.text.indices.filter { rest.text[it] == '.' }
        if (points.isEmpty()) return null
        val (likely, unlikely) =
            points.partition { index ->
                val before = rest.folded.substring(0, index)
                val after = rest.folded.substring(index + 1)
                val number = before.lastOrNull()?.isDigit() == true && after.firstOrNull()?.isDigit() == true
                val abbreviation = ABBREVIATIONS.any { before.endsWith(it) && rest.boundaryBefore(index - it.length) }
                !number && !abbreviation
            }
        val routes =
            (likely + unlikely).mapNotNull { index ->
                val from = stripLeading(Phrase(trimPunctuation(rest.text.substring(0, index).trim())), lexicon.from)
                val to = stripLeading(Phrase(trimPunctuation(rest.text.substring(index + 1).trim())), lexicon.to)
                Route(from, to).takeIf { from.isNotEmpty() && to.isNotEmpty() }
            }.distinct().take(maxRoutes)
        // only abbreviations or numbers: a stop with a point in its name ("St. Gallen"), unless every cut is tried
        if (routes.isEmpty() || likely.isEmpty()) return null
        return Parsed(BotQuery.Journey(routes, timed.time, timed.arriveBy || arrival == true), structured = true)
    }

    /** `Lille → Paris`. */
    private fun arrowJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val arrow = ARROW.find(rest.text) ?: return null
        val from = stripLeading(Phrase(rest.text.substring(0, arrow.range.first).trim()), lexicon.from)
        val to = stripLeading(Phrase(rest.text.substring(arrow.range.last + 1).trim()), lexicon.to)
        if (from.isEmpty() || to.isEmpty()) return null
        return Parsed(BotQuery.Journey(listOf(Route(from, to)), timed.time, timed.arriveBy || arrival == true), structured = true)
    }

    /** `départs Gare de Lyon`, `departures from Lyon`, `Gare de Lyon départs`. */
    private fun departures(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val kinds = lexicon.departures.map { it to false } + lexicon.arrivals.map { it to true }
        for ((word, arrivals) in kinds.sortedByDescending { it.first.length }) {
            val phrase = fold(word)
            val stop =
                when {
                    rest.folded.startsWith(phrase) && rest.boundaryAt(phrase.length, phrase) ->
                        stripLeading(Phrase(rest.text.substring(phrase.length).trim()), lexicon.from)
                    rest.folded.endsWith(phrase) && rest.boundaryBefore(rest.folded.length - phrase.length) ->
                        rest.text.substring(0, rest.text.length - phrase.length).trim()
                    else -> continue
                }
            val name = trimPunctuation(stop)
            if (name.isEmpty()) return Parsed(BotQuery.Help, structured = true)
            return Parsed(BotQuery.Departures(name, arrival ?: arrivals, timed.time), structured = true)
        }
        return null
    }

    /** `de Lille à Paris`, `from Lille to Paris`: every way of cutting at a word of destination, the first ones first. */
    private fun wordJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val cuts =
            lexicon.to.flatMap { word ->
                val phrase = fold(word)
                rest.occurrences(phrase).filter { it > 0 }.map { it to phrase.length }
            }.sortedBy { it.first }
        val routes =
            cuts.mapNotNull { (start, length) ->
                val from = stripLeading(Phrase(trimPunctuation(rest.text.substring(0, start).trim())), lexicon.from)
                val to = trimPunctuation(rest.text.substring(start + length).trim())
                Route(from, to).takeIf { from.isNotEmpty() && to.isNotEmpty() }
            }.distinct().take(maxRoutes)
        if (routes.isEmpty()) return null
        return Parsed(BotQuery.Journey(routes, timed.time, timed.arriveBy || arrival == true), structured = true)
    }

    /** The text without its time, and that time. */
    private class Timed(val rest: Phrase, val time: QueryTime?, val arriveBy: Boolean)

    private fun extractTime(phrase: Phrase, lexicon: Lexicon): Timed {
        var current = phrase
        var dayOffset = 0
        var dayGiven = false
        var date: LocalDate? = null
        // the longest words first: "après-demain" contains "demain", "esta mañana" (this morning) "mañana" (tomorrow)
        val days =
            (lexicon.dayAfterTomorrow.map { it to 2 } + lexicon.tomorrow.map { it to 1 } + lexicon.today.map { it to 0 })
                .sortedByDescending { it.first.length }
        for ((word, offset) in days) {
            val start = current.occurrences(fold(word)).firstOrNull() ?: continue
            dayOffset = offset
            dayGiven = true
            current = current.remove(start, start + word.length)
            break
        }
        ISO_DATE.find(current.text)?.let { match ->
            try {
                date = LocalDate.parse(match.value)
                current = current.remove(match.range.first, match.range.last + 1)
            } catch (_: DateTimeParseException) {
                // not a date: left in the text
            }
        }
        var time: LocalTime? = null
        var arriveBy = false
        hourMatch(current, lexicon)?.let { (hour, range) ->
            time = hour
            val (start, isArrival) = precedingWords(current, range.first, lexicon)
            arriveBy = isArrival
            current = current.remove(start, range.last + 1)
        }
        val asked = if (time != null || date != null || dayGiven) QueryTime(dayOffset, date, time) else null
        return Timed(current, asked, arriveBy)
    }

    /** The first hour of [phrase] and where it is written. */
    private fun hourMatch(phrase: Phrase, lexicon: Lexicon): Pair<LocalTime, IntRange>? {
        val suffixes = lexicon.hourSuffixes.map { Regex.escape(fold(it)) }
        val patterns =
            listOfNotNull(
                AM_PM,
                HOUR,
                POINT_HOUR,
                suffixes.takeIf { it.isNotEmpty() }?.let {
                    Regex("""(?<![\p{L}\p{N}])(\d{1,2})(?:[.:](\d{2}))? ?(?:${it.joinToString("|")})(?![\p{L}\p{N}])""")
                },
            )
        return patterns.asSequence().flatMap { it.findAll(phrase.folded) }.sortedWith(compareBy({ it.range.first }, { -it.range.last })).firstNotNullOfOrNull { match ->
            val hour = match.groupValues[1].toInt()
            val minute = match.groupValues[2].ifEmpty { "0" }.toInt()
            val meridiem = match.groupValues.getOrNull(3).orEmpty()
            val hour24 =
                when (meridiem) {
                    "am" -> if (hour == 12) 0 else hour
                    "pm" -> if (hour == 12) 12 else hour + 12
                    else -> hour
                }
            val valid = minute < 60 && hour24 < 24 && (meridiem.isEmpty() || hour in 1..12)
            if (valid) LocalTime.of(hour24, minute) to match.range else null
        }
    }

    /**
     * Where the words before an hour start ("arrivée avant", "départ à", "à"), and whether they ask an arrival; [end]
     * when there are none.
     */
    private fun precedingWords(phrase: Phrase, end: Int, lexicon: Lexicon): Pair<Int, Boolean> {
        val before = phrase.folded.substring(0, end).trimEnd()
        val words = lexicon.arriveBy.map { it to true } + lexicon.departAt.map { it to false } + lexicon.at.map { it to false }
        for ((word, arrival) in words.sortedByDescending { it.first.length }) {
            val folded = fold(word)
            if (before.endsWith(folded) && phrase.boundaryBefore(before.length - folded.length)) return before.length - folded.length to arrival
        }
        return end to false
    }

    /** [phrase] without one of [words] at its start (the word of origin of "de Lille"), when something follows. */
    private fun stripLeading(phrase: Phrase, words: List<String>): String {
        for (word in words.sortedByDescending { it.length }) {
            val folded = fold(word)
            if (phrase.folded.startsWith(folded) && phrase.boundaryAt(folded.length, folded)) {
                val rest = phrase.text.substring(folded.length).trim()
                if (rest.isNotEmpty()) return rest
            }
        }
        return phrase.text
    }

    /**
     * A text and its folded form (lower case, without accents, typographic apostrophes as '), of the same length: the
     * words are found in the folded form, and cut from the text.
     */
    private class Phrase(val text: String) {
        val folded: String = text.map(::foldChar).joinToString("")

        /** True when a word ending at [end] ends there: the end of the text, or a character that is not a letter. */
        fun boundaryAt(end: Int, word: String): Boolean = end >= folded.length || word.endsWith('\'') || !folded[end].isLetterOrDigit()

        /** True when a word starting at [start] starts there. */
        fun boundaryBefore(start: Int): Boolean = start <= 0 || !folded[start - 1].isLetterOrDigit()

        /** The starts of [word] (folded) as a whole word. */
        fun occurrences(word: String): List<Int> =
            generateSequence(folded.indexOf(word).takeIf { it >= 0 }) { previous -> folded.indexOf(word, previous + 1).takeIf { it >= 0 } }
                .filter { boundaryBefore(it) && boundaryAt(it + word.length, word) }
                .toList()

        /** The phrase without the characters from [start] to [end] (exclusive). */
        fun remove(start: Int, end: Int): Phrase = Phrase((text.substring(0, start) + " " + text.substring(end)).replace(Regex(" +"), " ").trim())
    }

    companion object {
        /** Ways of cutting a text into an origin and a destination, tried in turn. */
        const val MAX_ROUTES = 3

        /** The flag of the short syntax at the end of the folded text: `,A` (arrivals) or `,D` (departures). */
        private val FLAG = Regex(""",\s*([ad])\s*[.!?]?$""")

        /** Abbreviations ending with a point in the names of places (folded): not a cut of a journey first. */
        private val ABBREVIATIONS = listOf("st", "ste", "sta", "sto", "mt", "ft", "dr", "hl", "s")

        private val ARROW = Regex("""\s*(?:→|⟶|➡|➔|⇒|=>|—>|–>|->|>)\s*""")
        private val ISO_DATE = Regex("""(?<!\d)\d{4}-\d{2}-\d{2}(?!\d)""")
        private val AM_PM = Regex("""(?<![\p{L}\p{N}])(\d{1,2})(?::(\d{2}))? ?(am|pm)(?![\p{L}\p{N}])""")
        /** `8.30`, as written in German or Dutch. */
        private val POINT_HOUR = Regex("""(?<![\p{L}\p{N}:.])(\d{1,2})\.(\d{2})(?![\p{L}\p{N}.])""")

        private val HOUR = Regex("""(?<![\p{L}\p{N}:])(\d{1,2}) ?(?:h|:) ?(\d{2})?(?![\p{L}\p{N}])""")

        /** Punctuation around a query or a place: question marks, quotes, commas. */
        private val PUNCTUATION = Regex("""(?:^[\s,;:!?.«»"“”'…\-–—]+)|(?:[\s,;:!?.«»"“”…\-–—]+$)""")

        internal fun trimPunctuation(text: String): String = text.replace(PUNCTUATION, "")

        internal fun fold(text: String): String = text.map(::foldChar).joinToString("")

        private fun foldChar(c: Char): Char {
            if (c == '’' || c == 'ʼ' || c == '`') return '\''
            val lower = c.lowercaseChar()
            return Normalizer.normalize(lower.toString(), Normalizer.Form.NFD).first()
        }
    }
}
