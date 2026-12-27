package org.litote.motis.mcp.dto

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Distance (m) of the stops of the same station in the other feeds: "Gare de Lyon" (IDFM) and "Paris Gare de Lyon Hall 1 - 2" (SNCF). */
const val STATION_RADIUS: Long = 200L

/**
 * Departures (or arrivals) of a stop merged with the trains of the stops of the same station in the other feeds ([nearby]),
 * both pages of at most about [n] stop times from the same cursor.
 *
 * Stop times are sorted by (real-time) time, as MOTIS does, and the page is cut where both lists are complete: its cursors are
 * those of MOTIS (see [StopTimesCursor]).
 */
fun DeparturesResult.withNearbyTrains(nearby: DeparturesResult, n: Int, earlier: Boolean): DeparturesResult {
    // the same train at the stop and nearby is kept once, with the real time of either (see distinctTrains)
    val all = (stopTimes + nearby.stopTimes).distinctTrains()
    val own = stopTimes.map { it.tripId }.toSet()
    if (all.all { it.tripId in own }) return if (all == stopTimes) this else copy(stopTimes = all)
    val pages = listOf(this, nearby).filter { it.stopTimes.size >= n }
    return if (earlier) previousPage(all, pages, n) else nextPage(all, pages, n)
}

/** The page of the [n] latest stop times of [all], the merged previous [pages] of the stop and of the nearby stops. */
private fun DeparturesResult.previousPage(all: List<StopTimeDto>, pages: List<DeparturesResult>, n: Int): DeparturesResult {
    // the earliest stop time of a full page: the ones before it may be missing from the other list
    val horizon = pages.maxOfOrNull { it.stopTimes.first().instant() }
    val complete = all.filter { horizon == null || it.instant() >= horizon }
    val cut = complete.size > n && complete[complete.size - n].instant() > complete.first().instant()
    // the stop times of the minute of the first kept one may be on both pages: keep them for the previous one
    val lastDropped = if (cut) complete[complete.size - n - 1].instant() else null
    val kept = if (lastDropped != null) complete.filter { it.instant() > lastDropped } else complete
    return copy(
        stopTimes = kept,
        previousPageCursor = (lastDropped ?: horizon?.minus(1.minutes))?.let(StopTimesCursor::earlier) ?: previousPageCursor,
        nextPageCursor = kept.lastOrNull()?.instant()?.plus(1.minutes)?.let(StopTimesCursor::later) ?: nextPageCursor,
    )
}

/** The page of the [n] earliest stop times of [all], the merged next [pages] of the stop and of the nearby stops. */
private fun DeparturesResult.nextPage(all: List<StopTimeDto>, pages: List<DeparturesResult>, n: Int): DeparturesResult {
    // the latest stop time of a full page: the ones after it may be missing from the other list
    val horizon = pages.minOfOrNull { it.stopTimes.last().instant() }
    val complete = all.filter { horizon == null || it.instant() <= horizon }
    val cut = complete.size > n && complete[n].instant() > complete.first().instant()
    // the stop times of the minute of the first dropped one are on the next page
    val firstDropped = if (cut) complete[n].instant() else null
    val kept = if (firstDropped != null) complete.filter { it.instant() < firstDropped } else complete
    return copy(
        stopTimes = kept,
        previousPageCursor = kept.firstOrNull()?.instant()?.minus(1.minutes)?.let(StopTimesCursor::earlier) ?: previousPageCursor,
        nextPageCursor = (firstDropped ?: horizon?.plus(1.minutes))?.let(StopTimesCursor::later) ?: nextPageCursor,
    )
}

internal fun StopTimeDto.instant(): Instant = Instant.parse(time ?: scheduledTime ?: error("stop time without time: $tripId"))

/**
 * The same train in two feeds has two trip ids, but the same scheduled time and number: the trip_short_name, or the headsign
 * of the SNCF regional trains ("847447" for the train "C17"). A number is compared without the category written before it
 * by some feeds: the ICE 225 Amsterdam - Munich is "ICE 225" in the German feed and "225" in the Dutch one.
 * Without a digit it is not a number: the feed of Île-de-France gives "RATP" to all the metros and trams of the RATP, which
 * would be one train a minute.
 */
internal fun StopTimeDto.key(): String {
    val number =
        trainNumber?.takeIf { it.any(Char::isDigit) }?.let(::bareTrainNumber)
            ?: headsign.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    // a trip without number at each of its stops of the station: the next ones kept or not by firstOfConsecutiveStops
    return "$scheduledTime ${number ?: tripId}"
}

/**
 * The digits of a train number after its category, "225" for "ICE 225" and "15540" for "RB51 (15540)"; the number as is
 * otherwise, a code without space kept whole ("ZUMO83", a mission of the RER).
 */
internal fun bareTrainNumber(number: String): String =
    CATEGORY_AND_NUMBER.matchEntire(number.trim())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: number

/**
 * [bareTrainNumber] as every feed writes it: without the zeros before it ("087410" of the German feed for the TER 87410) nor
 * the name of the train after it ("407 Chopin" of the Polish feed for the IC 407).
 */
internal fun plainTrainNumber(number: String): String {
    val bare = bareTrainNumber(number).trim()
    val digits = NUMBER_AND_NAME.matchEntire(bare)?.groupValues?.get(1) ?: bare
    return if (digits.all(Char::isDigit)) digits.trimStart('0').ifEmpty { digits } else digits
}

/** The [plainTrainNumber] of a train, or its line when it is a number: "1040" of the Swedish feed for the Öresundståg 1040. */
internal fun StopTimeDto.trainDigits(): String? =
    listOfNotNull(trainNumber, headsign.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }, line.takeIf { it.length >= 3 })
        .firstOrNull()
        ?.let(::plainTrainNumber)
        ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

private val CATEGORY_AND_NUMBER: Regex = Regex("""\p{L}[\p{L}\d]*\s+(?:(\d+)|\((\d+)\))""")

private val NUMBER_AND_NAME: Regex = Regex("""(\d+)\s+\p{L}{2,}.*""")
