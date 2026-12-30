package org.litote.motis.mastodon.grammar

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.MonthDay
import java.time.format.DateTimeParseException

/**
 * Reads the text of a mention (without the mentions and links, see `StatusText`) as a [BotQuery].
 *
 * On several lines, the Return key being on every keyboard, each line read for what it holds, in any order:
 * - a day or an hour (`demain`, `18h`, `maintenant`), with `A` or `D` after it if any;
 * - `A` (arrivals, or a journey arriving by its time) or `D` (departures), or the word of departures or arrivals alone;
 * - a line (`ligne 4`), or the place where the departures go (`> Gare du Nord`, `direction Gare du Nord`; with a word
 *   that also gives a journey, `vers Gare du Nord`, only with a line, `A` or `D`): filters of the departures of a place;
 * - else a place: one for its departures, two (the first and the last) for a journey.
 *
 * On one line, first the short syntax, the same in every language, `Place[.Place][;Time][,Flags][ line][>place]`:
 * - `Paris Gare de Lyon.Avignon;après-demain`: a journey, its two places separated by a point, its time after a
 *   semicolon (see [extractTime]; after a space, the words of a time are read too: `Paris.Avignon après-demain`);
 * - `Avignon TGV`, or `Avignon TGV,D`: the departures of a stop; `Avignon TGV,A`: its arrivals; `Avignon TGV;demain 8h`:
 *   those of that time;
 * - `Paris.Avignon;18h,A`: a journey arriving by 18:00;
 * - the time at the end, before the `,A` or `,D`;
 * - `Montparnasse,D 4>Gare du Nord`: the departures of line 4 towards Gare du Nord, the line and the place each optional
 *   (`Montparnasse,D 4`, `Avignon TGV,D>Lyon`); `Avignon TGV,A>Paris`: the arrivals coming from Paris;
 * - `,T` or `,I` at the end, before or after the `,A` or `,D`, or with it after a single comma (`Montparnasse,ID 4>Gare du
 *   Nord`): the reply without image, or with it (see [imageFlag]).
 *
 * The commands `/train <number> <station>` (see [train]), `/image` and `/texte` (the images of the replies to the account,
 * on or off again) are the same in every language.
 *
 * Then, as a fallback, the words of the [Lexicon] of its language, and the syntax that every language shares:
 * - `Lille → Paris` (or `->`, `>`): a journey;
 * - a hour: `8h`, `8h15`, `08:00`, `8.30`, `8am`, and the hour suffixes of the language (`8 Uhr`); a date `2026-12-24`, `24/12`,
 *   `24/12/2026`;
 * - a place alone: its next departures.
 *
 * In its language: `départs Gare de Lyon`, `de Lille à Paris demain à 8h`, `arrivée avant 9h`, `départs Montparnasse ligne 4
 * vers Gare du Nord`...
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
        images(text)?.let { return it }
        train(text, lexicons)?.let { return it }
        alerts(text, lexicons)?.let { return it }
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

    /**
     * The items of a request on several lines, read one line after the other: the A or D of a line alone ([arrival]), the
     * days and hours ([whens]), the filters of their own lines, and the places, each with the destination of a line with a
     * word that also gives a journey ("vers"), null otherwise ([entries]); [kindLines], the lines of a kind or a filter.
     */
    private class LineItems {
        var arrival: Boolean? = null
        var kindLines: Int = 0
        val whens: MutableList<String> = mutableListOf()
        val entries: MutableList<Pair<String, String?>> = mutableListOf()
        var filters: QueryParser.Filters = Filters()
    }

    /** Reads a [line] of a request on several lines into these items. */
    private fun LineItems.read(line: String, lexicon: Lexicon) {
        val phrase = Phrase(lexicon.spaced, line)
        val kind = kindOfLine(phrase, lexicon)
        if (kind != null) {
            arrival = kind
            kindLines++
            return
        }
        val filter = filterLine(phrase, lexicon)
        if (filter != null) {
            kindLines++
            if (filter.ambiguous) entries += line to filter.via else filters = filters.and(filter.filters)
            return
        }
        // a day or an hour alone, "A" or "D" after it if any: "demain 18h A"
        val flag = TRAILING_FLAG.find(phrase.folded)
        val time = flag?.let { Phrase(lexicon.spaced, trimPunctuation(line.substring(0, it.range.first))) } ?: phrase
        if (time.text.isEmpty() || trimPunctuation(extractTime(time, lexicon).rest.text).isNotEmpty()) {
            entries += line to null
            return
        }
        whens += time.text
        flag?.let { arrival = it.groupValues[1] in ARRIVAL_FLAG }
    }

    /** A request on several lines (see [QueryParser]). */
    private fun multiline(lines: List<String>, lexicon: Lexicon): Parsed {
        val items = LineItems()
        lines.forEach { items.read(it, lexicon) }
        val arrival = items.arrival
        var filters = items.filters
        val entries = items.entries
        val whens = items.whens
        val kindLines = items.kindLines
        // a destination with a word of a journey: a filter of departures asked explicitly, else a place
        val explicit = arrival != null || filters.line != null || filters.via != null
        val places = entries.map { [line, via] -> if (via != null && explicit) null else line }.filterNotNull()
        if (explicit) entries.mapNotNull { it.second }.firstOrNull()?.let { via -> filters = filters.and(Filters(via = via)) }
        val whenText = whens.joinToString(" ")
        // the lines of a day or a kind understood: the words of this language
        val understoodLines = whens.size + kindLines
        val understood = understoodLines > 0
        return when (places.size) {
            0 -> Parsed(BotQuery.Help, understood, understoodLines)
            // a place, perhaps on one line with its own syntax ("Paris.Avignon")
            1 -> {
                val parsed = onePlace(places.single(), whenText, arrival, filters, lexicon)
                Parsed(parsed.query, parsed.structured || understood, understoodLines)
            }
            // more than two places: perhaps a day in another language, read as a place
            else -> Parsed(journeyOf(places, whenText, arrival, lexicon), structured = places.size == 2 || understood, understoodLines)
        }
    }

    /**
     * The query of the single [place] of a request on several lines, at the time of [whenText], with the A or D of a line
     * alone ([arrival]) and the [filters] of the lines of their own.
     */
    private fun onePlace(place: String, whenText: String, arrival: Boolean?, filters: Filters, lexicon: Lexicon): Parsed {
        // the ",A" or ",D" of its own line replaced by the A or D of a line alone; a line with its own filters
        // ("Montparnasse,D 4"): its own "D" kept
        val filtered = FILTER_FLAG.find(Phrase(lexicon.spaced, place).folded) != null
        val kind = arrival?.takeUnless { filtered }
        val name = kind?.let { place.take(placeLine(place, lexicon).flagStart) } ?: place
        val flagText = kind?.let { if (it) ",A" else ",D" }.orEmpty()
        val parsed = line(listOf(trimPunctuation(name), whenText).filter(String::isNotEmpty).joinToString(" ") + flagText, lexicon)
        val query = (parsed.query as? BotQuery.Departures)?.let { filters.timed(lexicon).applyTo(it) } ?: parsed.query
        return Parsed(query, parsed.structured)
    }

    /** The journey between the first and the last of [places], at the time of [whenText]. */
    private fun journeyOf(places: List<String>, whenText: String, arrival: Boolean?, lexicon: Lexicon): BotQuery {
        val first = placeLine(places.first(), lexicon)
        val last = placeLine(places.last(), lexicon)
        (first.unknown ?: last.unknown)?.let { return BotQuery.UnknownTime(it) }
        val asked = extractTime(Phrase(lexicon.spaced, whenText), lexicon)
        val from = stripLeading(Phrase(lexicon.spaced, first.rest.text), lexicon.from)
        val to = stripLeading(Phrase(lexicon.spaced, last.rest.text), lexicon.to)
        val arriveBy = asked.arriveBy || first.arriveBy || last.arriveBy || (arrival ?: first.arrival ?: last.arrival) == true
        return withoutEndings(BotQuery.Journey(listOf(Route(from, to)), asked.time ?: last.time ?: first.time, arriveBy), lexicon)
    }

    /** A line of a place: its own time and "A" or "D" if any ("Avignon demain", "Avignon,A"). */
    private class PlaceLine(val rest: Phrase, val time: QueryTime?, val arriveBy: Boolean, val arrival: Boolean?, val flagStart: Int, val unknown: String?)

    private fun placeLine(line: String, lexicon: Lexicon): PlaceLine {
        val phrase = Phrase(lexicon.spaced, line)
        val flag = FLAG.find(phrase.folded)
        val cleaned = flag?.let { Phrase(lexicon.spaced, trimPunctuation(line.substring(0, it.range.first))) } ?: phrase
        val timed = extractTime(cleaned, lexicon)
        val rest = Phrase(lexicon.spaced, trimPunctuation(timed.rest.text)).takeIf { it.text.isNotEmpty() } ?: cleaned
        return PlaceLine(rest, timed.time, timed.arriveBy, flag?.let { it.groupValues[1] in ARRIVAL_FLAG }, flag?.range?.first ?: line.length, timed.unknown)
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

    /** The line and the place where the departures go (come from for arrivals), each one optional. */
    private data class Filters(val line: String? = null, val via: String? = null, val time: QueryTime? = null) {
        /** These filters, completed with [other]. */
        fun and(other: Filters) = Filters(line ?: other.line, via ?: other.via, time ?: other.time)

        /** The filters without a time written after them ("vers Gare du Nord demain"), and that time. */
        fun timed(lexicon: Lexicon, parser: QueryParser): Filters {
            var time = time
            fun value(text: String?): String? {
                text ?: return null
                val timed = parser.extractTime(Phrase(lexicon.spaced, text), lexicon)
                val rest = trimPunctuation(timed.rest.text)
                // nothing of a time, or only it ("ligne 8h": not a time)
                if (rest == text || rest.isEmpty()) return text
                time = time ?: timed.time
                return rest
            }
            val line = value(line)
            val via = value(via)
            return Filters(line, via, time)
        }

        /** [query] with these filters, those of the query first. */
        fun applyTo(query: BotQuery.Departures) =
            query.copy(line = query.line ?: line, via = query.via ?: via, time = query.time ?: time)
    }

    private fun Filters.timed(lexicon: Lexicon) = timed(lexicon, this@QueryParser)

    /** A filter on its own line, and whether it is a destination with a word that also gives a journey ("vers"). */
    private class FilterLine(val filters: Filters, val ambiguous: Boolean) {
        val via: String? get() = filters.via
    }

    /** A line of a request on several lines giving a line ("ligne 14") or a destination ("> Lyon", "direction Lyon"). */
    private fun filterLine(phrase: Phrase, lexicon: Lexicon): FilterLine? {
        ARROW_START.find(phrase.text)?.let { arrow ->
            val place = trimPunctuation(phrase.text.substring(arrow.range.last + 1))
            return if (place.isEmpty()) null else FilterLine(Filters(via = place), ambiguous = false)
        }
        val words = lexicon.line.map { it to true } + lexicon.towards.map { it to false }
        for ([word, isLine] in words.sortedByDescending { it.first.length }) {
            val folded = fold(word)
            if (!phrase.folded.startsWith(folded) || !phrase.boundaryAt(folded.length, folded)) continue
            val value = trimPunctuation(phrase.text.substring(folded.length).trim())
            if (value.isEmpty()) continue
            if (isLine) return FilterLine(Filters(line = value), ambiguous = false)
            return FilterLine(Filters(via = value), ambiguous = lexicon.to.any { fold(it) == folded })
        }
        return null
    }

    /**
     * [rest] cut at the words of a line ("ligne") and of a destination ("vers") after its start: the stop before them,
     * and the values after them; [explicit]: departures asked explicitly, the words of a destination that also give a
     * journey ("vers") read too; [atStart]: the words at the start read too, the stop then empty (the filters after the
     * flag of the short syntax: "vers Gare du Nord"). Null without such words.
     */
    private fun splitFilters(rest: Phrase, lexicon: Lexicon, explicit: Boolean, atStart: Boolean = false): Pair<String, Filters>? {
        val towards = lexicon.towards.filter { word -> explicit || lexicon.to.none { fold(it) == fold(word) } }
        val words = lexicon.line.map { it to true } + towards.map { it to false }
        // the longest word at each place ("en direction de" rather than "direction")
        val markers =
            words.flatMap { [word, isLine] -> fold(word).let { folded -> rest.occurrences(folded).filter { atStart || it > 0 }.map { Triple(it, folded.length, isLine) } } }
                .sortedWith(compareBy({ it.first }, { -it.second }))
                .fold(emptyList<Triple<Int, Int, Boolean>>()) { kept, marker ->
                    if (kept.none { marker.first < it.first + it.second }) kept + marker else kept
                }
        if (markers.isEmpty()) return null
        val stop = trimPunctuation(rest.text.substring(0, markers.first().first).trim())
        if (stop.isEmpty() && !atStart) return null
        var filters = Filters()
        markers.forEachIndexed { index, [start, length, isLine] ->
            val end = markers.getOrNull(index + 1)?.first ?: rest.text.length
            val value = trimPunctuation(rest.text.substring(start + length, end).trim()).takeIf { it.isNotEmpty() }
            filters = filters.and(if (isLine) Filters(line = value) else Filters(via = value))
        }
        return if (filters.line == null && filters.via == null) null else stop to filters
    }

    /**
     * `Montparnasse,D 4>Gare du Nord`, `Montparnasse,D>Gare du Nord`, `Montparnasse,A 4`: the departures (arrivals) of a line,
     * through a place, the time before the flag or after the line or the place.
     */
    private fun filteredDepartures(whole: Phrase, lexicon: Lexicon): Parsed? {
        val match = FILTER_FLAG.find(whole.folded) ?: return null
        val written = match.groups["line"]?.range?.let { trimPunctuation(whole.text.substring(it.first, it.last + 1).trim()) }?.takeIf { it.isNotEmpty() }
        val arrow = match.groups["via"]?.range?.let { trimPunctuation(whole.text.substring(it.first, it.last + 1).trim()) }?.takeIf { it.isNotEmpty() }
        // the words of the language after the flag: ",D vers Gare du Nord", ",D ligne 4 direction Gare du Nord", ",D 4 vers Gare du Nord"
        val words = written?.let { splitFilters(Phrase(lexicon.spaced, it), lexicon, explicit = true, atStart = true) }
        val line = if (words == null) written else words.first.ifEmpty { null } ?: words.second.line
        val via = arrow ?: words?.second?.via
        if (line == null && via == null) return null
        val timed = extractTime(Phrase(lexicon.spaced, trimPunctuation(whole.text.substring(0, match.range.first))), lexicon)
        timed.unknown?.let { return Parsed(BotQuery.UnknownTime(it), structured = false) }
        val stop = trimPunctuation(timed.rest.text.trim())
        if (stop.isEmpty()) return null
        val query = BotQuery.Departures(stop, match.groupValues[1] in ARRIVAL_FLAG, timed.time)
        return Parsed(withoutEndings(Filters(line, via).timed(lexicon).applyTo(query), lexicon), structured = true)
    }

    /** A request on one line (see [QueryParser]). */
    private fun line(text: String, lexicon: Lexicon): Parsed {
        val whole = Phrase(lexicon.spaced, trimPunctuation(text.replace(SPACES, " ").trim()))
        if (whole.text.isEmpty() || lexicon.help.any { fold(it) == whole.folded }) return Parsed(BotQuery.Help, structured = false)
        filteredDepartures(whole, lexicon)?.let { return it }
        // ",A" (arrivals, or a journey arriving by its time) or ",D" (departures) at the end
        val flag = FLAG.find(whole.folded)
        val arrival = flag?.let { it.groupValues[1] in ARRIVAL_FLAG }
        val cleaned = flag?.let { Phrase(lexicon.spaced, trimPunctuation(whole.text.substring(0, it.range.first))) } ?: whole
        val timed = extractTime(cleaned, lexicon)
        timed.unknown?.let { return Parsed(BotQuery.UnknownTime(it), structured = false) }
        val rest = Phrase(lexicon.spaced, trimPunctuation(timed.rest.text.trim()))
        if (rest.text.isEmpty()) return Parsed(BotQuery.Help, structured = flag != null)
        val parsed =
            pointJourney(rest, lexicon, timed, arrival)
                ?: arrowJourney(rest, lexicon, timed, arrival)
                ?: departures(rest, lexicon, timed, arrival)
                // a line ("Montparnasse ligne 4 vers Gare du Nord") or ",D" ("Montparnasse vers Gare du Nord,D"): departures,
                // not a journey; ",A" keeps the journey arriving by its time ("Lille vers Paris 18h,A")
                ?: filtered(rest, lexicon, timed, arrival, explicit = arrival == false || lexicon.line.any { rest.occurrences(fold(it)).any { start -> start > 0 } })
                ?: wordJourney(rest, lexicon, timed, arrival)
                ?: filtered(rest, lexicon, timed, arrival, explicit = false)
                // a time after its semicolon ("Avignon TGV;demain"): read by the words of this language
                ?: Parsed(BotQuery.Departures(rest.text, arrival == true, timed.time, spaceCuts(rest.text, lexicon)), structured = flag != null || timed.reserved)
        return Parsed(withoutEndings(parsed.query, lexicon), parsed.structured)
    }

    /**
     * The command `/train <number> <station> [day, hour]` (on one line or several), the same in every language: the
     * first word with a digit, or of four capital letters (the mission code of a RER or Transilien train, `JUJU`), is the
     * train, the rest the station, without the day and hour of the first of [lexicons] that reads one; [BotQuery.Help]
     * without a train; null when the text is not this command.
     */
    private fun train(text: String, lexicons: List<Lexicon>): BotQuery? {
        val words = text.split(SPACES).filter { it.isNotEmpty() }
        if (words.isEmpty() || fold(words.first()) !in TRAIN_COMMANDS) return null
        val asked = numberedTrain(words, lexicons) ?: return BotQuery.Help
        asked.timed?.unknown?.let { return BotQuery.UnknownTime(it) }
        return BotQuery.Train(asked.number, asked.place, asked.timed?.time)
    }

    /** A train of a command: its [number], and the [place] written with it, without its day and hour ([timed], read with [lexicon]). */
    private class NumberedTrain(val number: String, val place: String?, val timed: Timed?, val lexicon: Lexicon)

    /** The train of the [words] of a command (see [train]), null without one. */
    private fun numberedTrain(words: List<String>, lexicons: List<Lexicon>): NumberedTrain? {
        val numberIndex = words.indexOfFirst { word -> word.any(Char::isDigit) || MISSION_CODE.matches(trimPunctuation(word)) }.takeIf { it > 0 } ?: return null
        val number = trimPunctuation(words[numberIndex])
        val rest = trimPunctuation((words.subList(1, numberIndex) + words.drop(numberIndex + 1)).joinToString(" ").trim())
        if (rest.isEmpty()) return NumberedTrain(number, null, null, lexicons.first())
        val read = lexicons.map { it to extractTime(Phrase(it.spaced, rest), it) }
        val [lexicon, timed] = read.firstOrNull { it.second.time != null } ?: read.first()
        val place = trimPunctuation(timed.rest.text.replace(SPACES, " ").trim())
        return NumberedTrain(number, place.ifEmpty { null }, timed, lexicon)
    }

    /**
     * The commands of the alerts, the same in every language: `/suivre <number> [<station>.]<station> [day, hour]` (or
     * `/follow`), `/alerte <hour> [7/7] <request>` (`/alert`), `/alertes` (`/alerts`), `/stop [<number>]`; null when the text is none of them.
     */
    private fun alerts(text: String, lexicons: List<Lexicon>): BotQuery? {
        val words = text.split(SPACES).filter { it.isNotEmpty() }
        return when (words.firstOrNull()?.let { fold(trimPunctuation(it)) }) {
            in FOLLOW_COMMANDS -> follow(words, lexicons)
            in RECURRING_COMMANDS -> recurring(text, lexicons)
            in ALERTS_COMMANDS -> BotQuery.Alerts
            // a number that cannot be one of an alert is told as not found, not read as all of them
            in STOP_COMMANDS -> BotQuery.Stop(words.getOrNull(1)?.let { fold(trimPunctuation(it)).toIntOrNull() ?: 0 })
            else -> null
        }
    }

    /**
     * `/alerte 8h Montparnasse,D 4`, `/alerte 7/7 8h30 Paris.Avignon`: the hour first, `7/7` around it for every day, then a
     * request of departures or of a journey, kept as written (its lines too).
     */
    private fun recurring(text: String, lexicons: List<Lexicon>): BotQuery {
        val words = NOT_SPACES.findAll(text).drop(1).toList()
        var next = 0
        var everyDay = false
        fun skipEveryDay() {
            if (words.getOrNull(next)?.value?.let(::trimPunctuation) == EVERY_DAY) {
                everyDay = true
                next++
            }
        }
        skipEveryDay()
        // the fewest words of an hour ("8"), then each one after it changing it ("h", "30", "pm")
        var [time, length] =
            (1..MAX_HOUR_WORDS).firstNotNullOfOrNull { count -> hour(words, next, count, lexicons)?.let { it to count } }
                ?: return BotQuery.Recurring(null, everyDay, null)
        while (true) {
            val word = words.getOrNull(next + length)?.value ?: break
            if (word.first().isDigit() && !MINUTES.matches(trimPunctuation(word))) break
            time = hour(words, next, length + 1, lexicons) ?: break
            length++
        }
        next += length
        skipEveryDay()
        val request = words.getOrNull(next)?.let { text.substring(it.range.first).trim() }?.takeIf { it.isNotEmpty() }
        return BotQuery.Recurring(time, everyDay, request)
    }

    /**
     * The hour written by the [count] words from [start], and nothing else: neither a day nor a place, which the last word
     * may be when it is alone the word of a day or of now ("Most", a town, now in Hungarian).
     */
    private fun hour(words: List<MatchResult>, start: Int, count: Int, lexicons: List<Lexicon>): LocalTime? {
        if (start + count > words.size) return null
        val written = trimPunctuation(words.subList(start, start + count).joinToString(" ") { it.value })
        val last = trimPunctuation(words[start + count - 1].value)
        return lexicons.firstNotNullOfOrNull { lexicon ->
            val alone = wordsOfTime(Phrase(lexicon.spaced, last), lexicon)
            if (alone.time?.time == null && alone.rest.text.isBlank()) return@firstNotNullOfOrNull null
            val timed = wordsOfTime(Phrase(lexicon.spaced, written), lexicon)
            val time = timed.time ?: return@firstNotNullOfOrNull null
            time.time?.takeIf { time == QueryTime(time = it) && trimPunctuation(timed.rest.text).isEmpty() }
        }
    }

    /** `/suivre 8414 Bordeaux`, `/suivre 8414 Paris.Bordeaux;demain`, `/suivre 8414 Paris → Bordeaux`. */
    private fun follow(words: List<String>, lexicons: List<Lexicon>): BotQuery {
        val asked = numberedTrain(words, lexicons) ?: return BotQuery.Follow(null, null, null)
        val timed = asked.timed
        val place = asked.place
        if (timed == null || place == null) return BotQuery.Follow(asked.number, null, null)
        timed.unknown?.let { return BotQuery.UnknownTime(it) }
        val phrase = Phrase(asked.lexicon.spaced, place)
        val journey = (pointJourney(phrase, asked.lexicon, timed, null) ?: arrowJourney(phrase, asked.lexicon, timed, null))?.query as? BotQuery.Journey
        val route = journey?.routes?.first()
        return BotQuery.Follow(asked.number, route?.from, route?.to ?: place, timed.time)
    }

    /**
     * [text] without its `,T` or `,I` (at the end of a line, before another `,A` or `,D`, or with it after a single comma:
     * `,ID`, `,AT`), and the reply they ask:
     * without image (`,T`, which wins over `,I`), with it (`,I`), or null without them (the preference of the account).
     */
    fun imageFlag(text: String): Pair<String, Boolean?> {
        // ",ID", ",AT": the letter of the image taken out of the flag of the kind
        val combined = mutableListOf<String>()
        val single =
            COMBINED_FLAG.replace(text) { match ->
                fun group(first: String, second: String): String = (match.groups[first] ?: match.groups[second])!!.value
                combined += fold(group("i1", "i2"))
                match.groups["comma"]!!.value + group("k1", "k2")
            }
        val flags = combined + IMAGE_FLAG.findAll(single).map { fold(it.groupValues[1]) }
        if (flags.isEmpty()) return text to null
        return single.replace(IMAGE_FLAG, "").lines().joinToString("\n") { it.trimEnd() } to flags.none { it in TEXT_LETTERS }
    }

    /** The command `/image` (images on) or `/texte` (text again), the same in every language; null for another text. */
    private fun images(text: String): BotQuery? {
        val command = fold(trimPunctuation(text.trim().split(SPACES).first()))
        return when (command) {
            in TEXT_COMMANDS -> BotQuery.Images(on = false)
            in IMAGE_COMMANDS -> BotQuery.Images(on = true)
            else -> null
        }
    }

    /** The places of [query] without the particles that follow them ("大阪まで", "부산까지"). */
    private fun withoutEndings(query: BotQuery, lexicon: Lexicon): BotQuery {
        if (lexicon.placeEndings.isEmpty()) return query
        val endings = lexicon.placeEndings.sortedByDescending { it.length }
        fun place(name: String): String =
            endings.firstOrNull { name.length > it.length && fold(name).endsWith(fold(it)) }?.let { trimPunctuation(name.dropLast(it.length).trim()) } ?: name
        return when (query) {
            is BotQuery.Departures ->
                query.copy(stop = place(query.stop), journeys = query.journeys.map { Route(place(it.from), place(it.to)) }.distinct(), via = query.via?.let(::place))
            is BotQuery.Journey -> query.copy(routes = query.routes.map { Route(place(it.from), place(it.to)) }.distinct())
            is BotQuery.Train, is BotQuery.Images, is BotQuery.UnknownTime, is BotQuery.Follow, is BotQuery.Recurring, is BotQuery.Stop, BotQuery.Alerts, BotQuery.Help -> query
        }
    }

    /**
     * `Paris Gare de Lyon.Avignon`: a journey cut at a point, the points of the abbreviations (`St. Gallen`) and of the
     * numbers (`8.30`) last, each cut tried in turn as the words of a journey are.
     */
    private fun pointJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val points = rest.text.indices.filter { rest.text[it] in POINTS }
        if (points.isEmpty()) return null
        val [likely, unlikely] =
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
        for ([word, arrivals] in kinds.sortedByDescending { it.first.length }) {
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
            val query = BotQuery.Departures(name, arrival ?: arrivals, timed.time)
            val split = splitFilters(Phrase(lexicon.spaced, name), lexicon, explicit = true)
            return Parsed(split?.let { [place, filters] -> filters.timed(lexicon).applyTo(query.copy(stop = place)) } ?: query, structured = true)
        }
        return null
    }

    /** The departures of a stop with filters (see [splitFilters]), when [explicit] or without the words of a journey. */
    private fun filtered(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?, explicit: Boolean): Parsed? {
        val [stop, filters] = splitFilters(rest, lexicon, explicit) ?: return null
        return Parsed(filters.timed(lexicon).applyTo(BotQuery.Departures(stop, arrival == true, timed.time)), structured = true)
    }

    /** `de Lille à Paris`, `from Lille to Paris`: every way of cutting at a word of destination, the first ones first. */
    private fun wordJourney(rest: Phrase, lexicon: Lexicon, timed: Timed, arrival: Boolean?): Parsed? {
        val cuts =
            lexicon.to.flatMap { word ->
                val phrase = fold(word)
                rest.occurrences(phrase).filter { it > 0 }.map { it to phrase.length }
            }.sortedBy { it.first }
        val routes =
            cuts.mapNotNull { [start, length] ->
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

    /**
     * The text without its time, and that time; [reserved] when written after its semicolon, [unknown] the text
     * written there when not read as a time.
     */
    private class Timed(val rest: Phrase, val time: QueryTime?, val arriveBy: Boolean, val reserved: Boolean = false, val unknown: String? = null)

    /**
     * The time of [phrase]: all that follows its semicolon (`Avignon TGV;demain 8h`), never a place, the words before
     * it left as written; without semicolon, the words of a time anywhere in it (`Avignon TGV demain 8h`).
     */
    private fun extractTime(phrase: Phrase, lexicon: Lexicon): Timed {
        val separator = phrase.text.indexOfFirst { it in TIME_SEPARATORS }
        if (separator < 0) return wordsOfTime(phrase, lexicon)
        val place = Phrase(lexicon.spaced, trimPunctuation(phrase.text.substring(0, separator).trim()))
        val written = trimPunctuation(phrase.text.substring(separator + 1).trim())
        // nothing after it: the question mark of Greek
        if (written.isEmpty()) return Timed(place, null, arriveBy = false)
        val timed = wordsOfTime(Phrase(lexicon.spaced, written), lexicon)
        val understood = timed.time != null && trimPunctuation(timed.rest.text).isEmpty()
        return Timed(place, timed.time, timed.arriveBy, reserved = true, unknown = written.takeUnless { understood })
    }

    private fun wordsOfTime(phrase: Phrase, lexicon: Lexicon): Timed {
        var current = phrase
        var dayOffset = 0
        var dayGiven = false
        var date: LocalDate? = null
        // the longest words first: "après-demain" contains "demain", "esta mañana" (this morning) "mañana" (tomorrow)
        val days =
            (lexicon.dayAfterTomorrow.map { it to 2 } + lexicon.tomorrow.map { it to 1 } + lexicon.today.map { it to 0 })
                .sortedByDescending { it.first.length }
        for ([word, offset] in days) {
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
        var monthDay: MonthDay? = null
        if (date == null) {
            SLASH_DATE.find(current.text)?.let { match ->
                val written = slashDate(match, lexicon) ?: return@let
                written.first?.let { date = it }
                monthDay = written.second
                current = current.remove(match.range.first, match.range.last + 1)
            }
        }
        var time: LocalTime? = null
        var arriveBy = false
        hourMatch(current, lexicon)?.let { [hour, range] ->
            time = hour
            val [start, isArrival] = precedingWords(current, range.first, lexicon)
            arriveBy = isArrival
            current = current.remove(start, range.last + 1)
        }
        val asked = if (time != null || date != null || monthDay != null || dayGiven) QueryTime(dayOffset, date, time, monthDay) else null
        return Timed(current, asked, arriveBy)
    }

    /**
     * The date of `24/12/2026` (with its year, the first of the pair), or of `24/12` (without it, the second): the day
     * and the month in the order of the dates of the language ([Lexicon.Messages.dateFormat]: the month first in
     * Hungarian, Japanese...), or in the other order when only it gives a date (`12/24`); null for no date (`31/02`).
     */
    private fun slashDate(match: MatchResult, lexicon: Lexicon): Pair<LocalDate?, MonthDay?>? {
        val (first, second) = match.groupValues[1].toInt() to match.groupValues[2].toInt()
        val format = lexicon.messages.dateFormat
        val monthFirst = format.indexOf('M').let { it >= 0 && it < format.indexOf('d') }
        val year = match.groupValues[3].takeIf { it.isNotEmpty() }?.toInt()?.let { if (it < 100) 2000 + it else it }
        fun of(month: Int, day: Int): Pair<LocalDate?, MonthDay?>? =
            runCatching {
                val monthDay = MonthDay.of(month, day)
                if (year == null) null to monthDay else LocalDate.of(year, month, day) to null
            }.getOrNull()
        return if (monthFirst) of(first, second) ?: of(second, first) else of(second, first) ?: of(first, second)
    }

    /** The first hour of [phrase] and where it is written. */
    private fun hourMatch(phrase: Phrase, lexicon: Lexicon): Pair<LocalTime, IntRange>? {
        // the characters that cannot touch an hour: letters too in a language written with spaces
        val near = if (lexicon.spaced) """\p{L}\p{N}""" else """\p{N}"""
        fun words(list: List<String>) = list.sortedByDescending { it.length }.joinToString("|") { Regex.escape(fold(it)) }
        // after the word of the hour: "8時30分", else "8 heures 30"
        val minutes = lexicon.minuteSuffixes.takeIf { it.isNotEmpty() }?.let { """(?: ?(?<m2>\d{1,2}) ?(?:${words(it)}))?""" } ?: """(?: (?<m2>[0-5]\d))?"""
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
     * when there are none. `<` before an hour (`<18h`, `< 18h`) asks an arrival by that time in every language.
     */
    private fun precedingWords(phrase: Phrase, end: Int, lexicon: Lexicon): Pair<Int, Boolean> {
        val before = phrase.folded.substring(0, end).trimEnd()
        if (before.endsWith(ARRIVE_BY)) return before.length - 1 to true
        val words = lexicon.arriveBy.map { it to true } + lexicon.departAt.map { it to false } + lexicon.at.map { it to false }
        for ([word, arrival] in words.sortedByDescending { it.first.length }) {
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
        const val MAX_ROUTES: Int = 3

        /** The flag of the short syntax at the end of the folded text: `,A` (arrivals) or `,D` (departures). */
        private val FLAG: Regex = Regex("""[,、،]\s*([adаα])\s*[.!?。？！]?$""")

        /**
         * The `,T` of a reply without image, the `,I` of a reply with it (Latin, or the Cyrillic or Greek letter of the same
         * look): at the end of a line, before its final punctuation, or before another flag (`Châtelet,T,D`); not
         * `Lille, Tours`.
         */
        private val IMAGE_FLAG: Regex = Regex("""\s*[,、،]\s*([tTтТτΤiIıİіІιΙ])\s*(?=[,、،]|(?:[.!?。？！]?\s*$))""", RegexOption.MULTILINE)

        /**
         * The flag of the kind and the one of the image after a single comma, in any order (`,ID`, `,DI`, `,AT`), the
         * letters right after the comma (`London, at 8am` is not one), followed by the end, a space, an arrow or a comma.
         */
        private val COMBINED_FLAG: Regex =
            Regex(
                """(?<comma>[,、،])(?:(?<k1>[aAаАαΑdD])(?<i1>[tTтТτΤiIıİіІιΙ])|(?<i2>[tTтТτΤiIıİіІιΙ])(?<k2>[aAаАαΑdD]))(?=[\s>→,、،]|(?:[.!?。？！]?\s*$))""",
                RegexOption.MULTILINE,
            )

        /** The letters of `,T`, folded. */
        private val TEXT_LETTERS: Set<String> = setOf("t", "т", "τ")

        /** The commands of the images of the replies to an account (see [images]), folded. */
        private val TEXT_COMMANDS: Set<String> = setOf("/texte", "/text")
        private val IMAGE_COMMANDS: Set<String> = setOf("/image", "/images")

        /** "A" or "D" after a day or an hour on its own line: "demain 18h A", "18h,A". */
        private val TRAILING_FLAG: Regex = Regex("""(?:^|[\s,、،])([adаα])$""")

        /**
         * The flag of the short syntax followed by filters, at the end of the folded text: `,D 4>Gare du Nord`, `,D 4`,
         * `,A>Paris`; the letter right after the comma (`Lille, à Paris` is a journey).
         */
        private val FILTER_FLAG: Regex = Regex("""[,、،]([adаα])(?=[\s>→])\s*(?<line>[^>→]*?)\s*(?:[>→]\s*(?<via>.*?))?\s*[.!?。？！]?$""")

        /** An arrow at the start of a line of a request on several lines: the place where the departures go. */
        private val ARROW_START: Regex = Regex("""^\s*(?:→|⟶|➡|➔|⇒|=>|—>|–>|->|>)\s*""")

        private val SPACES: Regex = Regex("""\s+""")
        private val NOT_SPACES: Regex = Regex("""\S+""")

        /** Every day of the week, in a request answered each day (see [recurring]). */
        private const val EVERY_DAY: String = "7/7"

        /** The words of an hour at most: `8 heures 30`. */
        private const val MAX_HOUR_WORDS: Int = 3

        /** The minutes of an hour written apart, with their unit or not ("30", "30分"): not the number of a place ("4"). */
        private val MINUTES: Regex = Regex("[0-5]\\d\\p{L}{0,3}")

        /** The command of the stops of a train by its number (see [train]), folded. */
        private val TRAIN_COMMANDS: Set<String> = setOf("/train")

        /** The commands of the alerts (see [alerts]), folded. */
        private val FOLLOW_COMMANDS: Set<String> = setOf("/suivre", "/follow")
        private val RECURRING_COMMANDS: Set<String> = setOf("/alerte", "/alert")
        private val ALERTS_COMMANDS: Set<String> = setOf("/alertes", "/alerts")
        private val STOP_COMMANDS: Set<String> = setOf("/stop")

        /** The mission code of a RER or Transilien train, as written: four capital letters (`JUJU`). */
        private val MISSION_CODE: Regex = Regex("""\p{Lu}{4}""")

        /** The A of ",A": Latin, or the Cyrillic or Greek letter of the same look, typed without changing keyboard. */
        private val ARRIVAL_FLAG: Set<String> = setOf("a", "а", "α")

        /** Before an hour, an arrival by that time (`Paris.Avignon <18h`), the same in every language. */
        private const val ARRIVE_BY = '<'


        /** Before the time of a request, never in the name of a place: the semicolon, its full width and Arabic forms. */
        private val TIME_SEPARATORS: Set<Char> = setOf(';', '；', '؛')

        /** The points between the two places of a journey: the one of the Latin keyboards, those of Chinese and Japanese. */
        private val POINTS: Set<Char> = setOf('.', '。', '．')

        /** Abbreviations ending with a point in the names of places (folded): not a cut of a journey first. */
        private val ABBREVIATIONS: List<String> = listOf("st", "ste", "sta", "sto", "mt", "ft", "dr", "hl", "kl")

        private val ARROW: Regex = Regex("""\s*(?:→|⟶|➡|➔|⇒|=>|—>|–>|->|>)\s*""")
        private val ISO_DATE: Regex = Regex("""(?<!\d)\d{4}-\d{2}-\d{2}(?!\d)""")

        /** `24/12`, `24/12/2026`, `24/12/26`: a day and a month, in the order of the language, and a year. */
        private val SLASH_DATE: Regex = Regex("""(?<![\d/])(\d{1,2})/(\d{1,2})(?:/(\d{4}|\d{2}))?(?![\d/])""")
        /** Punctuation around a query or a place: question marks, quotes, commas. */
        private val PUNCTUATION: Regex = Regex("""(?:^[\s,;:!?.«»"“”'…\-–—，、。？！；：「」『』（）؟،؛]+)|(?:[\s,;:!?.«»"“”…\-–—，、。？！；：「」『』（）؟،؛]+$)""")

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

        private val KANA: Set<Character.UnicodeBlock> = setOf(Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA)
    }
}
