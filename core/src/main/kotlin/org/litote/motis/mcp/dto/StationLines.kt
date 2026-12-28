package org.litote.motis.mcp.dto

import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Line name of a stop time, without the number of the train: "TGV INOUI 6633" is the line "TGV INOUI". */
fun StopTimeDto.lineName(): String = TRAIN_NUMBER.replace(line.trim(), "")

private val TRAIN_NUMBER: Regex = Regex("""\s+\d+$""")

/** Distinct lines of the stop times of [results], in the order of their first stop time. */
fun stationLines(results: List<DeparturesResult>): List<StationLineDto> =
    results
        .flatMap { it.stopTimes }
        .distinctBy { Triple(it.mode, it.lineName(), it.agency) }
        .map { StationLineDto(it.mode, it.lineName(), it.agency, it.routeColor, it.routeTextColor) }

internal val TRAIN_MODES: Set<String> = setOf("RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")

/**
 * The same train in two feeds of the station is kept once, also when a feed has no train number: the Trenitalia trains of
 * the French feed, numbered in the Italian one, are the numbered train of the same company and line at the same time. The
 * kept one takes the real time of the other when only the other has it: the Italian feed has no real time in France.
 * Also when the feeds do not give the same minute (see [withoutTwins]).
 */
fun DeparturesResult.distinctTrains(): DeparturesResult = copy(stopTimes = stopTimes.distinctTrains())

/**
 * The stop times of the same train in several feeds kept once, sorted by time (see [DeparturesResult.distinctTrains]), a
 * trip through several stops of the station in a row at the first one only (see [firstOfConsecutiveStops]).
 */
internal fun List<StopTimeDto>.distinctTrains(): List<StopTimeDto> {
    val unique = groupBy { it.key() }.values.map { same -> same.maxWith(MOST_COMPLETE).withRealTimeOf(same) }
    fun StopTimeDto.slot() = Triple(scheduledTime, agency.lowercase(), lineName())
    val unnumbered = unique.filter { it.mode in TRAIN_MODES && it.trainNumber == null }.groupBy { it.slot() }
    val numbered = unique.filter { it.mode in TRAIN_MODES && it.trainNumber != null }.map { it.slot() }.toSet()
    val kept =
        unique.mapNotNull {
            when {
                it.mode !in TRAIN_MODES -> it
                it.trainNumber != null -> it.withRealTimeOf(unnumbered[it.slot()].orEmpty())
                it.slot() in numbered -> null
                else -> it
            }
        }
    return kept.withoutInternalLines().withoutTwins().withoutUnnumberedTwins().sortedBy { it.instant() }.firstOfConsecutiveStops().withoutBusTwins()
}

/** An internal id as the name of a line: "458530", the Yamanote line of the national feed of Japan. */
private val INTERNAL_LINE: Regex = Regex("""\d{5,}""")

/** Prefix of the trips of the feeds of Japan, in their id ("20261228_10:00_jp-japan-rail_732131"). */
private val JAPANESE_TRIP: Regex = Regex("""^\d+_[\d:]+_(jp-[^_]+)_""")

/**
 * These stop times without the trains of a Japanese feed whose line is an internal id, when another one has the same train:
 * the Yamanote line of Tokyo, "JY" in the feed of the city and a number in the national one. Not the other countries: a TER
 * is named by its number.
 */
private fun List<StopTimeDto>.withoutInternalLines(): List<StopTimeDto> {
    fun StopTimeDto.feed() = JAPANESE_TRIP.find(tripId)?.groupValues?.get(1)
    val internal = filter { INTERNAL_LINE.matches(it.line.trim()) && it.feed() != null }
    if (internal.isEmpty()) return this
    val named = (this - internal.toSet()).filter { it.mode in TRAIN_MODES && it.feed() != null }.groupBy { it.scheduledTime }
    return this - internal.filter { train -> named[train.scheduledTime].orEmpty().any { it.feed() != train.feed() && it.hasEveryStopOf(train) } }.toSet()
}

/**
 * Whether every stop of [other] is one of this train, at the same minute. Not only most of them: the Keihin-Tohoku line runs
 * beside the Yamanote line, with 6 of its 7 next stops at the same minutes from Tokyo. False when the stops are not known.
 */
private fun StopTimeDto.hasEveryStopOf(other: StopTimeDto): Boolean {
    val calls = stops.orEmpty().mapTo(HashSet()) { stationKey(it.name) to it.schedule() }
    return !other.stops.isNullOrEmpty() && other.stops.all { (stationKey(it.name) to it.schedule()) in calls }
}

/** Name of a station of Japan without the prefecture one of the feeds adds: "神田(東京都)" is "神田", "Otsuka" is "Ōtsuka". */
private fun stationKey(name: String): String = normalizeName(name.replace(PREFECTURE, ""))

private val PREFECTURE: Regex = Regex("""\s*[(（][^)）]*[)）]$""")

/**
 * These stop times without the trains another feed gives with the same number written otherwise ("087410" and "87410"), or a
 * few minutes earlier or later: the Ouigo 65 of Paris Gare du Nord at 12:06 for the SNCB and at 12:15 for the SNCF. The best
 * named one is kept, else the most complete, else the first to leave, with the real time of the others; the one with real
 * time when their schedules differ.
 */
private fun List<StopTimeDto>.withoutTwins(): List<StopTimeDto> {
    fun StopTimeDto.number() = trainDigits().takeIf { mode in TRAIN_MODES }
    fun StopTimeDto.passage() = tripId to scheduledTime
    val kept = groupBy { it.number() }.flatMap { (number, trains) -> if (number != null && trains.size > 1) trains.twinsOnce() else trains }
    if (kept.size == size) return this
    val order = withIndex().associate { [index, train] -> train.passage() to index }
    return kept.sortedBy { order[it.passage()] }
}

/** These trains of one number, the same train in several feeds once. */
private fun List<StopTimeDto>.twinsOnce(): List<StopTimeDto> {
    val kept = mutableListOf<StopTimeDto>()
    for (train in sortedWith(compareByDescending<StopTimeDto> { it.isNamed() }.then(MOST_COMPLETE.reversed()).thenBy { it.instant() })) {
        val index = kept.indexOfFirst { it.isTwinOf(train) }
        when {
            index < 0 -> kept += train
            kept[index].scheduledTime == train.scheduledTime -> kept[index] = kept[index].withRealTimeOf(listOf(train))
            train.realTime && !kept[index].realTime -> kept[index] = train.withAlertsOf(listOf(kept[index]))
            else -> kept[index] = kept[index].withAlertsOf(listOf(train))
        }
    }
    return kept
}

/**
 * These stop times without the trains a feed gives without number and another one at the same minute with the same stops: the
 * Öresundståg of Malmö in the Norwegian feed. One is kept, see [mergedWith].
 */
private fun List<StopTimeDto>.withoutUnnumberedTwins(): List<StopTimeDto> {
    val replaced = HashMap<StopTimeDto, StopTimeDto?>()
    for (same in filter { it.mode in TRAIN_MODES }.groupBy { it.scheduledTime }.values) {
        val kept = same.filterTo(mutableListOf()) { it.trainDigits() != null }
        val origins = kept.toMutableList()
        for (train in same.filter { it.trainDigits() == null }.sortedWith(compareByDescending<StopTimeDto> { it.isNamed() }.then(MOST_COMPLETE.reversed()))) {
            // two trains with these stops, as the two parts of one: which one it is is not known
            val index = kept.indices.singleOrNull { kept[it].hasStopsOf(train) }
            if (index == null) {
                kept += train
                origins += train
            } else {
                kept[index] = kept[index].mergedWith(train)
                replaced[train] = null
                replaced[origins[index]] = kept[index]
            }
        }
    }
    return if (replaced.isEmpty()) this else mapNotNull { if (it in replaced) replaced[it] else it }
}

/**
 * This train with the real time of [twin], the same one without number; or the twin with the number, when its line tells it
 * and it is more complete: the "EIC 45" of the Polish feed goes to Warsaw, the IC 45 of the German one to the border.
 */
private fun StopTimeDto.mergedWith(twin: StopTimeDto): StopTimeDto {
    val number = trainDigits()
    return if (number != null && MOST_COMPLETE.compare(twin, this) > 0 && number in twin.line.split(' ')) {
        twin.copy(trainNumber = trainNumber).withRealTimeOf(listOf(this))
    } else {
        withRealTimeOf(listOf(twin))
    }
}

/**
 * Whether [other], of the same minute, is this train in another feed, one of them without number: half of their stops in
 * common at the same minute, at least two of them, or their terminus.
 */
private fun StopTimeDto.hasStopsOf(other: StopTimeDto): Boolean {
    val feed = feedOfTrip(tripId)
    if (feed == null || feed == feedOfTrip(other.tripId) || !mayBeTwinOf(other)) return false
    val [number, otherNumber] = longNumber() to other.longNumber()
    if (number != null && otherNumber != null && number != otherNumber) return false
    val common = commonStops(other, gap = 1.minutes)
    val sameTerminus = other.stops?.lastOrNull()?.let { last -> stops?.lastOrNull()?.let { isSameStop(tripId, it.name, other.tripId, last.name) } } == true
    return isHalfOfStops(other, common) && (common >= 2 || sameTerminus)
}

/**
 * These stop times without the buses, trams and metros another feed gives with the same line, destination and minute: the
 * tram B of Brest in the feed of the city, with real time, and in the one of Brittany. As many as the feed with the most of
 * them are kept; those a few minutes apart are too, they may be the next ones.
 */
private fun List<StopTimeDto>.withoutBusTwins(): List<StopTimeDto> {
    val replaced = HashMap<StopTimeDto, StopTimeDto?>()
    val best = compareByDescending<StopTimeDto> { it.realTime }.thenBy { it.hasOperatorInLine() }.then(MOST_COMPLETE.reversed())
    for (same in filter { it.mode !in TRAIN_MODES }.groupBy { listOf(it.mode, it.publicLine(), normalizeName(it.headsign), it.scheduledTime) }.values) {
        val byFeed = same.groupBy { feedOfTrip(it.tripId) }
        if (byFeed.size < 2 || null in byFeed) continue
        val free = same.sortedWith(best).toMutableList()
        while (free.isNotEmpty()) {
            val kept = free.removeAt(0)
            // one twin by feed: two buses of a feed at the same minute are two buses
            val twins = free.filter { it.isBusTwinOf(kept) }.distinctBy { feedOfTrip(it.tripId) }
            if (twins.isEmpty()) continue
            free -= twins.toSet()
            twins.forEach { replaced[it] = null }
            replaced[kept] = kept.withRealTimeOf(twins)
        }
    }
    return if (replaced.isEmpty()) this else mapNotNull { if (it in replaced) replaced[it] else it }
}

/** Whether this bus, of the same line, destination and minute as [other], is it in another feed: half of their stops in common. */
private fun StopTimeDto.isBusTwinOf(other: StopTimeDto): Boolean =
    feedOfTrip(tripId) != feedOfTrip(other.tripId) && mayBeTwinOf(other) && isHalfOfStops(other, commonStops(other, TWIN_GAP))

/** The line without the operator some feeds write before it: "N303" for "ALSA - N303". */
private fun StopTimeDto.publicLine(): String = line.replace(OPERATOR_OF_LINE, "").trim().lowercase()

private fun StopTimeDto.hasOperatorInLine(): Boolean = OPERATOR_OF_LINE.containsMatchIn(line)

private val OPERATOR_OF_LINE: Regex = Regex("""^\p{L}[\p{L} ]+ - (?=\S)""")

/** The number written in the number or the line of the train among other words: 306 of "IC 306 Porta Moravica (P56)". */
private fun StopTimeDto.longNumber(): String? = LONG_NUMBER.find("${trainNumber.orEmpty()} $line")?.value?.trimStart('0')

private val LONG_NUMBER: Regex = Regex("""(?<!\d)\d{3,}(?!\d)""")

/** Whether the line is a name or the number of the train, not an internal code: "NJ 236" rather than the "62N" of the German feed. */
private fun StopTimeDto.isNamed(): Boolean = line.firstOrNull()?.isDigit() == false || line == trainDigits()

/**
 * Whether [other], of the same number, is this train in another feed: a few minutes apart, half of their stops in common.
 * Two trains may have one number: the RE4 3165 and the S3 3165 of Berlin Hbf at the same minute. When a feed cancels it and
 * another one runs it, both are kept, unless only one of them has real time.
 */
private fun StopTimeDto.isTwinOf(other: StopTimeDto): Boolean {
    if (!mayBeTwinOf(other)) return false
    if (scheduledTime != other.scheduledTime) {
        val feed = feedOfTrip(tripId)
        if (feed == null || feed == feedOfTrip(other.tripId) || !isClose(scheduledTime, other.scheduledTime, TWIN_GAP)) return false
    }
    return isHalfOfStops(other, commonStops(other, TWIN_GAP))
}

/** Whether both are a S-Bahn, or none; and not cancelled by one of their feeds only, unless only one has real time. */
private fun StopTimeDto.mayBeTwinOf(other: StopTimeDto): Boolean =
    (mode == SUBURBAN) == (other.mode == SUBURBAN) && (realTime != other.realTime || cancelled == other.cancelled)

/** The number of stops of this train that are also stops of [other], at most [gap] apart. */
private fun StopTimeDto.commonStops(other: StopTimeDto, gap: Duration): Int =
    stops.orEmpty().count { stop ->
        other.stops.orEmpty().any { isClose(stop.schedule(), it.schedule(), gap) && isSameStop(tripId, stop.name, other.tripId, it.name) }
    }

private fun StopTimeDto.isHalfOfStops(other: StopTimeDto, common: Int): Boolean =
    common > 0 && common * 2 >= minOf(stops.orEmpty().size, other.stops.orEmpty().size)

private const val SUBURBAN: String = "SUBURBAN"

private fun StopCallDto.schedule(): String? = scheduledTime ?: time

private fun isClose(a: String?, b: String?, gap: Duration): Boolean = delay(a, b)?.let { it.absoluteValue <= gap } == true

/**
 * Whether the feeds of two trips name one stop: it has the same code in [StationCodes] ("Østerport" and "Köpenhamn
 * Österport"), else the proper words of a name are in the other, "Kalmar C" and "Kalmar Centralstation".
 */
private fun isSameStop(tripId: String, name: String, otherTripId: String, otherName: String): Boolean {
    val code = StationCodes.default.codeInTrip(tripId, name)
    if (code != null && code == StationCodes.default.codeInTrip(otherTripId, otherName)) return true
    val [words, others] = properWords(name) to properWords(otherName)
    return words.isNotEmpty() && others.isNotEmpty() && (others.containsAll(words) || words.containsAll(others))
}

private fun properWords(name: String): Set<String> =
    normalizeName(name).split(' ').filterTo(HashSet()) { it.length >= 4 && it !in STATION_WORDS && it !in COMMON_STATION_WORDS }

/** Words of the names of many stations, with [STATION_WORDS]. */
private val COMMON_STATION_WORDS: Set<String> = setOf("centralstation", "station", "hauptbahnhof", "bahnhof", "central", "centraal", "centrale", "ville")

/** The feed of a trip: "nl-OpenOV" for "20261226_07:23_nl-OpenOV_399211393". */
private fun feedOfTrip(tripId: String): String? = FEED_OF_TRIP.find(tripId)?.groupValues?.get(1)

private val FEED_OF_TRIP: Regex = Regex("""^\d{8}_\d{1,2}:\d{2}_([^_]+)_""")

/** Most time between the schedules of a train in two feeds: 9 minutes for the Ouigo 65 of Paris Gare du Nord. */
private val TWIN_GAP: Duration = 10.minutes

/**
 * Order of the twins of a train, the most complete last: the one with the most stops, then with its track; of equal twins,
 * the first one is kept. The German feed ends the ICE 225 Amsterdam - Munich at Arnhem, without track, the Dutch one runs it
 * to Munich.
 */
private val MOST_COMPLETE: Comparator<StopTimeDto> = compareBy({ it.stops?.size ?: 0 }, { it.track != null })

/**
 * A trip through several stops of the station in a row, as a bus at the stops around a square (the 91 at Gare Montparnasse
 * and Place de Catalogne), kept at the first one only: the stop of the next one is its next stop (its previous stop for an
 * arrival), the trip has one stop less (one more) after it. A trip back at the station after a loop is kept again.
 */
private fun List<StopTimeDto>.firstOfConsecutiveStops(): List<StopTimeDto> {
    val lastPassage = mutableMapOf<String, StopTimeDto>()
    return filter { st ->
        val previous = lastPassage.put(st.tripId, st)?.stops?.size
        val stops = st.stops?.size
        previous == null || stops == null || abs(previous - stops) != 1
    }
}

/**
 * This stop time with the alerts of its [twins] (the same train in other feeds: only the feed of the SNCF has the reason of
 * a cancellation), and the real time of one of them when it has none.
 */
private fun StopTimeDto.withRealTimeOf(twins: List<StopTimeDto>): StopTimeDto = withAlertsOf(twins).withTimesOf(twins)

private fun StopTimeDto.withAlertsOf(twins: List<StopTimeDto>): StopTimeDto {
    val alerts = (pendingAlerts + twins.flatMap { it.pendingAlerts }).distinctBy { it.header to it.description }
    return if (alerts.size == pendingAlerts.size) this else copy(pendingAlerts = alerts)
}

private fun StopTimeDto.withTimesOf(twins: List<StopTimeDto>): StopTimeDto {
    if (realTime) return this
    val twin = twins.firstOrNull { it.realTime } ?: return this
    return copy(
        time = twin.time,
        realTime = true,
        cancelled = twin.cancelled,
        track = track ?: twin.track,
        realTimeSource = twin.realTimeSource,
        stops = stops?.withTimesOf(twin) ?: twin.stops,
        realTimeTripId = twin.realTimeTripId ?: twin.tripId.takeIf { it != tripId },
    )
}

/**
 * These stops with the real times of the same stops of [twin], matched by scheduled time: the feeds name them differently
 * ("PARIS GARE DE LYON", "Paris-Gare-de-Lyon") and do not list the same ones (Modane in one only). A stop missing from the
 * twin keeps the delay of the stop before it (of the departure for the first one).
 */
private fun List<StopCallDto>.withTimesOf(twin: StopTimeDto): List<StopCallDto> {
    val times = twin.stops.orEmpty().filter { it.scheduledTime != null && it.time != null }.associate { it.scheduledTime to it.time }
    var delay = delay(twin.time, twin.scheduledTime) ?: Duration.ZERO
    return map { stop ->
        val scheduled = stop.scheduledTime ?: return@map stop
        val time = times[scheduled]
        if (time != null) {
            delay = delay(time, scheduled) ?: delay
            stop.copy(time = time)
        } else {
            stop.copy(time = (Instant.parse(scheduled) + delay).toString())
        }
    }
}

/** Delay of a [time] on its [scheduled] time, if both are known. */
internal fun delay(time: String?, scheduled: String?): Duration? =
    if (time == null || scheduled == null) null else Instant.parse(time) - Instant.parse(scheduled)

/**
 * Stop times of these [lines] (see [lineName]) only; [loose]: also of the lines named so without the case, the spaces nor
 * the word of their mode ("14" for "M14", "rer a" for "RER A"), when none is named exactly so.
 */
fun DeparturesResult.onLines(lines: Set<String>, loose: Boolean = false): DeparturesResult {
    val keys = if (loose) lines.mapTo(HashSet(), ::lineKey) else emptySet()
    return copy(stopTimes = stopTimes.filter { it.lineName() in lines || loose && lineKey(it.lineName()) in keys })
}

/**
 * The names among [known] (the lines of a station) of the [wanted] lines, as a person writes them: the same names, else
 * the same without the case and the spaces ("rer a"), else without the word of their mode ("14" for "M14", "ligne 4");
 * empty when none matches.
 */
fun matchingLines(known: Collection<String>, wanted: Set<String>): Set<String> {
    known.filterTo(LinkedHashSet()) { it in wanted }.takeIf { it.isNotEmpty() }?.let { return it }
    fun compact(name: String) = normalizeName(name).replace(" ", "")
    val compacts = wanted.mapTo(HashSet(), ::compact)
    known.filterTo(LinkedHashSet()) { compact(it) in compacts }.takeIf { it.isNotEmpty() }?.let { return it }
    val keys = wanted.mapTo(HashSet(), ::lineKey)
    return known.filterTo(LinkedHashSet()) { lineKey(it) in keys }
}

/**
 * A line name without the case, the spaces, nor the word of its mode or of "line" before it, in a few languages:
 * "M 14", "Métro 14" and "ligne 14" are "14". The name itself when nothing is left ("M").
 */
internal fun lineKey(name: String): String {
    var words = normalizeName(name).split(' ').filter { it.isNotEmpty() }
    while (words.size > 1 && words.first() in LINE_WORDS) words = words.drop(1)
    val compact = words.joinToString("")
    // "M14", "T3a", "RER": a mode letter glued to a number
    return LINE_PREFIX.matchEntire(compact)?.groupValues?.get(1) ?: compact
}

/** Words before the name of a line (normalized): its mode, or "line" in a few languages. */
private val LINE_WORDS: Set<String> =
    setOf(
        "ligne", "line", "linie", "linea", "lijn", "linha", "linia", "linka", "linje", "linja", "metro", "metropolitain", "tram", "tramway", "bus",
        "rer", "train", "m", "t", "u", "s", "b",
    )

/** A mode letter glued to the number of a line: "M14", "T3a", "U2", "S1". */
private val LINE_PREFIX: Regex = Regex("""(?:m|t|u|s|b|rer)(\d.*)""")

/**
 * Stop times of the trips through the station [name]: after the stop for a departure (its destination or a stop on the
 * way), before it for an arrival (where it comes from); the headsign of a departure without its stops. A name matches
 * without accent nor punctuation, as written by the feed or in the language of [names] (the names shown by the view). For
 * a train, also as the first words of the name of a station ("Lyon" for "Lyon Part-Dieu"): the stops of the buses are
 * named after streets ("Dijon - Lachambeaudie" in Paris). [loose]: also as words of the name, for every mode
 * ("Saint-Lazare" for "Gare Saint-Lazare"), when the request found nothing otherwise. The same station named otherwise by
 * the feed of a train ("Brussel-Zuid" for "Bruxelles-Midi") matches by its code in [codes].
 */
fun DeparturesResult.via(
    name: String,
    names: LocalizedNames? = null,
    loose: Boolean = false,
    codes: StationCodes = StationCodes.default,
): DeparturesResult {
    val wanted = normalizeName(name)
    if (wanted.isEmpty()) return this
    val wantedCodes = codes.codes(name)
    fun matches(stop: String, prefix: Boolean) =
        normalizeName(stop).let { it == wanted || prefix && it.startsWith("$wanted ") || loose && " $it ".contains(" $wanted ") }
    fun served(stop: String, prefix: Boolean) = matches(stop, prefix) || names?.stationName(stop)?.let { matches(it, prefix) } == true
    return copy(
        stopTimes =
            stopTimes.filter { st ->
                val stops = st.stops?.map { it.name } ?: listOfNotNull(st.headsign.takeIf { !arriveBy })
                val train = st.mode in TRAIN_MODES
                stops.any { served(it, train) || train && wantedCodes.isNotEmpty() && codes.codeInTrip(st.tripId, it) in wantedCodes }
            },
    )
}

/**
 * This page followed by the [next] one in the paging direction ([earlier]: the previous page): the stop times of both, a
 * train of two feeds kept once also when its twins are on the two pages (see [distinctTrains]), the cursors of the pages
 * at both ends.
 */
fun DeparturesResult.followedBy(next: DeparturesResult, earlier: Boolean): DeparturesResult =
    copy(
        stopTimes = (stopTimes + next.stopTimes).distinctTrains(),
        previousPageCursor = if (earlier) next.previousPageCursor else previousPageCursor,
        nextPageCursor = if (earlier) nextPageCursor else next.nextPageCursor,
    )
