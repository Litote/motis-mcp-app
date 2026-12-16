package org.litote.motis.mcp.dto

import kotlin.math.abs
import kotlin.time.Duration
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

private val TRAIN_MODES: Set<String> = setOf("RAIL", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL", "SUBURBAN")

/**
 * The same train in two feeds of the station is kept once, also when a feed has no train number: the Trenitalia trains of
 * the French feed, numbered in the Italian one, are the numbered train of the same company and line at the same time. The
 * kept one takes the real time of the other when only the other has it: the Italian feed has no real time in France.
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
    return kept.sortedBy { it.instant() }.firstOfConsecutiveStops()
}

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

/** This stop time with the real time of one of its [twins] (the same train in other feeds), when it has none. */
private fun StopTimeDto.withRealTimeOf(twins: List<StopTimeDto>): StopTimeDto {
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
 * ("Saint-Lazare" for "Gare Saint-Lazare"), when the request found nothing otherwise.
 */
fun DeparturesResult.via(name: String, names: LocalizedNames? = null, loose: Boolean = false): DeparturesResult {
    val wanted = normalizeName(name)
    if (wanted.isEmpty()) return this
    fun matches(stop: String, prefix: Boolean) =
        normalizeName(stop).let { it == wanted || prefix && it.startsWith("$wanted ") || loose && " $it ".contains(" $wanted ") }
    fun served(stop: String, prefix: Boolean) = matches(stop, prefix) || names?.stationName(stop)?.let { matches(it, prefix) } == true
    return copy(
        stopTimes =
            stopTimes.filter { st ->
                val stops = st.stops?.map { it.name } ?: listOfNotNull(st.headsign.takeIf { !arriveBy })
                val train = st.mode in TRAIN_MODES
                stops.any { served(it, train) }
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
