package org.litote.motis.mastodon.grammar

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException

/**
 * Reads the text of a mention (without the mentions and links, see `StatusText`) as a [BotQuery].
 *
 * On several lines, the Return key being on every keyboard, each line read for what it holds, in any order:
 * - a day or an hour (`demain`, `18h`, `maintenant`), with `A` or `D` after it if any;
 * - `A` (arrivals, or a journey arriving by its time) or `D` (departures), or the word of departures or arrivals alone;
 * - else a place: one for its departures, two (the first and the last) for a journey.
 *
 * On one line, first the short syntax, the same in every language:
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
    /**
     * A query, whether the words of a language made it (a place alone does not), and the lines of a request on several
     * lines that these words understood (a day, an hour, A or D).
     */
    private class Parsed(val query: BotQuery, val structured: Boolean, val understoodLines: Int = 0)

    /**
     * The query of [text], written in [language] if known: read with the words of that language first, then of the
     * others when they do not understand it (a status written in another language than the one of its client). On
     * several lines, the language understanding the most lines, that of [language] when several do: a line of a day in
     * another language would be read as a place.
     */
    fun parse(text: String, language: String?): BotQuery {
        val lexicons = Lexicon.ordered(language)
        if (text.lines().count { it.isNotBlank() } > 1) {
            val best = lexicons.map { parse(text, it) }.maxBy { it.understoodLines }
            if (best.understoodLines > 0) return best.query
        }
        val attempts = lexicons.asSequence().map { parse(text, it) }
        return (attempts.firstOrNull { it.structured } ?: parse(text, Lexicon.of(language) ?: Lexicon.default)).query
    }

    private fun parse(text: String, lexicon: Lexicon): Parsed {
        val lines = text.lines().map { trimPunctuation(it.replace(SPACES, " ").trim()) }.filter { it.isNotEmpty() }
        return if (lines.size > 1) multiline(lines, lexicon) else line(lines.firstOrNull().orEmpty(), lexicon)
    }

    /** A request on several lines (see [QueryParser]). */
    private fun multiline(lines: List<String>, lexicon: Lexicon): Parsed {
        var arrival: Boolean? = null
        var kindLines = 0
        val whens = mutableListOf<String>()
        val places = mutableListOf<String>()
        for (line in lines) {
            val phrase = Phrase(lexicon.spaced, line)
            val kind = kindOfLine(phrase, lexicon)
            if (kind != null) {
                arrival = kind
                kindLines++
                continue
            }
            // a day or an hour alone, "A" or "D" after it if any: "demain 18h A"
            val flag = TRAILING_FLAG.find(phrase.folded)
            val time = flag?.let { Phrase(lexicon.spaced, trimPunctuation(line.substring(0, it.range.first))) } ?: phrase
            if (time.text.isNotEmpty() && trimPunctuation(extractTime(time, lexicon).rest.text).isEmpty()) {
                whens += time.text
                flag?.let { arrival = it.groupValues[1] in ARRIVAL_FLAG }
            } else {
                places += line
            }
        }
        val whenText = whens.joinToString(" ")
        // the lines of a day or a kind understood: the words of this language
        val understoodLines = whens.size + kindLines
        val understood = understoodLines > 0
        return when (places.size) {
            0 -> Parsed(BotQuery.Help, understood, understoodLines)
            // a place, perhaps on one line with its own syntax ("Paris.Avignon")
            1 -> {
                // the ",A" or ",D" of its own line replaced by the A or D of a line alone
                val place = arrival?.let { placeLine(places.single(), lexicon).let { line -> places.single().take(line.flagStart) } } ?: places.single()
                val flagText = arrival?.let { if (it) ",A" else ",D" }.orEmpty()
                val parsed = line(listOf(trimPunctuation(place), whenText).filter(String::isNotEmpty).joinToString(" ") + flagText, lexicon)
                Parsed(parsed.query, parsed.structured || understood, understoodLines)
            }
            else -> {
                val first = placeLine(places.first(), lexicon)
                val last = placeLine(places.last(), lexicon)
                val asked = extractTime(Phrase(lexicon.spaced, whenText), lexicon)
                val from = stripLeading(Phrase(lexicon.spaced, first.rest.text), lexicon.from)
                val to = stripLeading(Phrase(lexicon.spaced, last.rest.text), lexicon.to)
                val arriveBy = asked.arriveBy || first.arriveBy || last.arriveBy || (arrival ?: first.arrival ?: last.arrival) == true
                val journey = BotQuery.Journey(listOf(Route(from, to)), asked.time ?: last.time ?: first.time, arriveBy)
                // more than two places: perhaps a day in another language, read as a place
                Parsed(withoutEndings(journey, lexicon), structured = places.size == 2 || understood, understoodLines)
            }
        }
    }

    /** A line of a place: its own time and "A" or "D" if any ("Avignon demain", "Avignon,A"). */
    private class PlaceLine(val rest: Phrase, val time: QueryTime?, val arriveBy: Boolean, val arrival: Boolean?, val flagStart: Int)

    private fun placeLine(line: String, lexicon: Lexicon): PlaceLine {
        val phrase = Phrase(lexicon.spaced, line)
        val flag = FLAG.find(phrase.folded)
        val cleaned = flag?.let { Phrase(lexicon.spaced, trimPunctuation(line.substring(0, it.range.first))) } ?: phrase
        val timed = extractTime(cleaned, lexicon)
        val rest = Phrase(lexicon.spaced, trimPunctuation(timed.rest.text)).takeIf { it.text.isNotEmpty() } ?: cleaned
        return PlaceLine(rest, timed.time, timed.arriveBy, flag?.let { it.groupValues[1] in ARRIVAL_FLAG }, flag?.range?.first ?: line.length)
    }

    /** Whether a line asks arrivals (true) or departures (false): `A`, `D`, or a word of the lexicon alone; else null. */
    private fun kindOfLine(phrase: Phrase, lexicon: Lexicon): Boolean? =
        when {
            phrase.folded in ARRIVAL_FLAG -> true
            phrase.folded == "d" -> false
            lexicon.arrivals.any { fold(it) == phrase.folded } -> true
            lexicon.departures.any { fold(it) == phrase.folded } -> false
            else -> null
        }

    /** A request on one line (see [QueryParser]). */
    private fun line(text: String, lexicon: Lexicon): Parsed {
        val whole = Phrase(lexicon.spaced, trimPunctuation(text.replace(SPACES, " ").trim()))
        if (whole.text.isEmpty() || lexicon.help.any { fold(it) == whole.folded }) return Parsed(BotQuery.Help, structured = false)
        // ",A" (arrivals, or a journey arriving by its time) or ",D" (departures) at the end
        val flag = FLAG.find(whole.folded)
        val arrival = flag?.let { it.groupValues[1] in ARRIVAL_FLAG }
        val cleaned = flag?.let { Phrase(lexicon.spaced, trimPunctuation(whole.text.substring(0, it.range.first))) } ?: whole
        val timed = extractTime(cleaned, lexicon)
        val rest = Phrase(lexicon.spaced, trimPunctuation(timed.rest.text.trim()))
        if (rest.text.isEmpty()) return Parsed(BotQuery.Help, structured = flag != null)
        val parsed =
            pointJourney(rest, lexicon, timed, arrival)
                ?: arrowJourney(rest, lexicon, timed, arrival)
                ?: departures(rest, lexicon, timed, arrival)
                ?: wordJourney(rest, lexicon, timed, arrival)
                ?: Parsed(BotQuery.Departures(rest.text, arrival == true, timed.time, spaceCuts(rest.text, lexicon)), structured = flag != null)
        return Parsed(withoutEndings(parsed.query, lexicon), parsed.structured)
    }

    /** The places of [query] without the particles that follow them ("大阪まで", "부산까지"). */
    private fun withoutEndings(query: BotQuery, lexicon: Lexicon): BotQuery {
        if (lexicon.placeEndings.isEmpty()) return query
        val endings = lexicon.placeEndings.sortedByDescending { it.length }
        fun place(name: String): String =
            endings.firstOrNull { name.length > it.length && fold(name).endsWith(fold(it)) }?.let { trimPunctuation(name.dropLast(it.length).trim()) } ?: name
        return when (query) {
            is BotQuery.Departures -> query.copy(stop = place(query.stop), journeys = query.journeys.map { Route(place(it.from), place(it.to)) }.distinct())
            is BotQuery.Journey -> query.copy(routes = query.routes.map { Route(place(it.from), place(it.to)) }.distinct())
            BotQuery.Help -> query
        }
    }

    /**
     * `Paris Gare de Lyon.Avignon`: a journey cut at a point, the points of the abbreviations (`St. Gallen`) and of the
     * numbers (`8.30`) last, each cut tried in turn as the words of a journey are.
     */
    private fun pointJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val points = rest.text.indices.filter { rest.text[it] in POINTS }
        if (points.isEmpty()) return null
        val (likely, unlikely) =
            points.partition { index ->
                val before = rest.folded.substring(0, index)
                val after = rest.folded.substring(index + 1)
                val number = before.lastOrNull()?.isDigit() == true && after.firstOrNull()?.isDigit() == true
                // a whole word, whatever the lexicon: the abbreviations are Latin
                val abbreviation = ABBREVIATIONS.any { before.endsWith(it) && (index == it.length || !before[index - it.length - 1].isLetterOrDigit()) }
                !number && !abbreviation
            }
        val routes =
            (likely + unlikely).mapNotNull { index ->
                val from = stripLeading(Phrase(lexicon.spaced, trimPunctuation(rest.text.substring(0, index).trim())), lexicon.from)
                val to = stripLeading(Phrase(lexicon.spaced, trimPunctuation(rest.text.substring(index + 1).trim())), lexicon.to)
                Route(from, to).takeIf { from.isNotEmpty() && to.isNotEmpty() }
            }.distinct().take(maxRoutes)
        // only abbreviations or numbers: a stop with a point in its name ("St. Gallen"), unless every cut is tried
        if (routes.isEmpty() || likely.isEmpty()) return null
        return Parsed(BotQuery.Journey(routes, timed.time, timed.arriveBy || arrival == true), structured = true)
    }

    /** `Lille → Paris`. */
    private fun arrowJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val arrow = ARROW.find(rest.text) ?: return null
        val from = stripLeading(Phrase(lexicon.spaced, rest.text.substring(0, arrow.range.first).trim()), lexicon.from)
        val to = stripLeading(Phrase(lexicon.spaced, rest.text.substring(arrow.range.last + 1).trim()), lexicon.to)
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
                        stripLeading(Phrase(lexicon.spaced, rest.text.substring(phrase.length).trim()), lexicon.from)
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
                val from = stripLeading(Phrase(lexicon.spaced, trimPunctuation(rest.text.substring(0, start).trim())), lexicon.from)
                val to = trimPunctuation(rest.text.substring(start + length).trim())
                Route(from, to).takeIf { from.isNotEmpty() && to.isNotEmpty() }
            }.distinct().take(maxRoutes)
        if (routes.isEmpty()) return null
        return Parsed(BotQuery.Journey(routes, timed.time, timed.arriveBy || arrival == true), structured = true)
    }

    /**
     * `paris nantes`: the ways of cutting a place written alone into two places at a space, the first ones first, not
     * next to a short word or a word of origin or destination ("Gare de Lyon", "Le Mans"). None in a language written
     * without spaces.
     */
    private fun spaceCuts(text: String, lexicon: Lexicon): List<Route> {
        if (!lexicon.spaced) return emptyList()
        val words = text.split(' ').filter(String::isNotEmpty)
        val particles = (lexicon.from + lexicon.to).map(::fold).toSet()
        fun joining(word: String): Boolean = fold(trimPunctuation(word)).let { it.length <= 2 || it in particles }
        return (1 until words.size)
            .filter { !joining(words[it - 1]) && !joining(words[it]) }
            .map { Route(words.subList(0, it).joinToString(" "), words.subList(it, words.size).joinToString(" ")) }
            .take(maxRoutes)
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
        // "now": the current time, as without time; removed from the text
        for (word in lexicon.now.sortedByDescending { it.length }) {
            val start = current.occurrences(fold(word)).firstOrNull() ?: continue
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
        // the characters that cannot touch an hour: letters too in a language written with spaces
        val near = if (lexicon.spaced) """\p{L}\p{N}""" else """\p{N}"""
        fun words(list: List<String>) = list.sortedByDescending { it.length }.joinToString("|") { Regex.escape(fold(it)) }
        val minutes = lexicon.minuteSuffixes.takeIf { it.isNotEmpty() }?.let { """(?: ?(?<m2>\d{1,2}) ?(?:${words(it)}))?""" }.orEmpty()
        val patterns =
            listOfNotNull(
                Regex("""(?<![$near])(?<h>\d{1,2})(?::(?<m>\d{2}))? ?(?<ap>am|pm)(?![$near])"""),
                Regex("""(?<![$near:])(?<h>\d{1,2}) ?(?:h|:) ?(?<m>\d{2})?(?![$near])"""),
                // 8.30, as written in German or Dutch
                Regex("""(?<![$near:.])(?<h>\d{1,2})\.(?<m>\d{2})(?![$near.])"""),
                lexicon.hourSuffixes.takeIf { it.isNotEmpty() }?.let {
                    Regex("""(?<![$near])(?<h>\d{1,2})(?:[.:](?<m>\d{2}))? ?(?:${words(it)})$minutes(?![$near])""")
                },
                // kl. 8, klo 8.30, saat 8
                lexicon.hourPrefixes.takeIf { it.isNotEmpty() }?.let {
                    Regex("""(?<![$near])(?:${words(it)})\.? ?(?<h>\d{1,2})(?:[.:](?<m>\d{2}))?(?![$near])""")
                },
            )
        return patterns.asSequence().flatMap { it.findAll(phrase.folded) }.sortedWith(compareBy({ it.range.first }, { -it.range.last })).firstNotNullOfOrNull { match ->
            fun group(name: String): String? = runCatching { match.groups[name]?.value }.getOrNull()
            val hour = group("h")!!.toInt()
            val minute = (group("m") ?: group("m2") ?: "0").toInt()
            val meridiem = group("ap").orEmpty()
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
     * words are found in the folded form, and cut from the text. In a language written without spaces between words
     * (not [spaced]: Chinese, Japanese, Korean particles), a word is found anywhere.
     */
    private class Phrase(val spaced: Boolean, val text: String) {
        val folded: String = text.map(::foldChar).joinToString("")

        /** True when a word ending at [end] ends there: the end of the text, or a character that is not a letter. */
        fun boundaryAt(end: Int, word: String): Boolean = !spaced || end >= folded.length || word.endsWith('\'') || !folded[end].isLetterOrDigit()

        /** True when a word starting at [start] starts there (anywhere in a language written without spaces). */
        fun boundaryBefore(start: Int): Boolean = !spaced || start <= 0 || !folded[start - 1].isLetterOrDigit()

        /** The starts of [word] (folded) as a whole word. */
        fun occurrences(word: String): List<Int> =
            generateSequence(folded.indexOf(word).takeIf { it >= 0 }) { previous -> folded.indexOf(word, previous + 1).takeIf { it >= 0 } }
                .filter { boundaryBefore(it) && boundaryAt(it + word.length, word) }
                .toList()

        /** The phrase without the characters from [start] to [end] (exclusive). */
        fun remove(start: Int, end: Int): Phrase = Phrase(spaced, (text.substring(0, start) + " " + text.substring(end)).replace(Regex(" +"), " ").trim())
    }

    companion object {
        /** Ways of cutting a text into an origin and a destination, tried in turn. */
        const val MAX_ROUTES = 3

        /** The flag of the short syntax at the end of the folded text: `,A` (arrivals) or `,D` (departures). */
        private val FLAG = Regex("""[,、،]\s*([adаα])\s*[.!?。？！]?$""")

        /** "A" or "D" after a day or an hour on its own line: "demain 18h A", "18h,A". */
        private val TRAILING_FLAG = Regex("""(?:^|[\s,、،])([adаα])$""")

        private val SPACES = Regex("""\s+""")

        /** The A of ",A": Latin, or the Cyrillic or Greek letter of the same look, typed without changing keyboard. */
        private val ARRIVAL_FLAG = setOf("a", "а", "α")

        /** The points between the two places of a journey: the one of the Latin keyboards, those of Chinese and Japanese. */
        private val POINTS = setOf('.', '。', '．')

        /** Abbreviations ending with a point in the names of places (folded): not a cut of a journey first. */
        private val ABBREVIATIONS = listOf("st", "ste", "sta", "sto", "mt", "ft", "dr", "hl", "kl")

        private val ARROW = Regex("""\s*(?:→|⟶|➡|➔|⇒|=>|—>|–>|->|>)\s*""")
        private val ISO_DATE = Regex("""(?<!\d)\d{4}-\d{2}-\d{2}(?!\d)""")
        /** Punctuation around a query or a place: question marks, quotes, commas. */
        private val PUNCTUATION = Regex("""(?:^[\s,;:!?.«»"“”'…\-–—，、。？！；：「」『』（）؟،؛]+)|(?:[\s,;:!?.«»"“”…\-–—，、。？！；：「」『』（）؟،؛]+$)""")

        internal fun trimPunctuation(text: String): String = text.replace(PUNCTUATION, "")

        internal fun fold(text: String): String = text.map(::foldChar).joinToString("")

        /**
         * One character folded into one: lower case, the digits of every script as ASCII, without its accents (only
         * those: a Hangul syllable or a kana keeps its parts), the width forms as the normal ones, and the dotless i
         * of Turkish and the final sigma of Greek as i and σ.
         */
        private fun foldChar(c: Char): Char {
            when (c) {
                '’', 'ʼ', '`' -> return '\''
                'ı', 'I', 'İ' -> return 'i'
                'ς' -> return 'σ'
            }
            if (c.isDigit()) return '0' + Character.getNumericValue(c).coerceIn(0, 9)
            val lower = c.lowercaseChar()
            if (Character.UnicodeBlock.of(lower) in KANA) return lower
            val decomposed = Normalizer.normalize(lower.toString(), Normalizer.Form.NFKD)
            val base = decomposed.first()
            val marks = decomposed.drop(1).all { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
            return if (decomposed.length == 1 || marks) base.lowercaseChar() else lower
        }

        private val KANA = setOf(Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA)
    }
}
