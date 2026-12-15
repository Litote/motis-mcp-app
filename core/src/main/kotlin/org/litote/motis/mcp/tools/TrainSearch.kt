package org.litote.motis.mcp.tools

import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.StopTimesQuery
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.dto.OtherTrainDto
import org.litote.motis.mcp.dto.STATION_RADIUS
import org.litote.motis.mcp.dto.StopTimeDto
import org.litote.motis.mcp.dto.distinctTrains
import org.litote.motis.mcp.dto.toDto
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** No train numbered [number] stops at [stop] around the time asked. */
class TrainNotFoundException(val number: String, val stop: String) :
    MotisToolException("No train $number found at $stop in the day around the requested time.", ToolErrorKind.NOT_FOUND)

/**
 * A train found by its number at a stop: its [stopTime] there (a departure, or its arrival where it ends), and the
 * [others], trains of the same number but distinct (another operator, another destination), the nearest of each.
 */
internal class FoundTrain(val stopTime: StopTimeDto, val others: List<OtherTrainDto>)

/**
 * The train numbered [number] at the station [stop], the closest in time to [time] (now when null): MOTIS has no search
 * of a trip by its number, the stop times of the trains of the station are read and filtered by their number, in a
 * window around the time then in the rest of the day after it, departures first, arrivals for a train ending there.
 */
internal suspend fun findTrain(
    gateway: MotisGateway,
    number: String,
    stop: ResolvedPlace,
    time: Instant?,
    language: List<String>?,
    now: () -> Instant = { Clock.System.now() },
): FoundTrain {
    val wanted = trainKey(number) ?: throw MotisToolException("Invalid argument: 'train' must be a train number (e.g. 8414) or the mission code of a RER or Transilien train (e.g. JUJU)")
    val asked = time ?: now()
    for ((from, length) in TRAIN_WINDOWS) {
        for (arriveBy in listOf(false, true)) {
            val stopTimes =
                gateway
                    .stopTimes(
                        StopTimesQuery(
                            stopId = stop.id,
                            time = asked + from,
                            arriveBy = arriveBy,
                            n = 1,
                            window = length.inWholeSeconds,
                            modes = TRAIN_MODES,
                            language = language,
                            radius = STATION_RADIUS,
                            fetchStops = false,
                        ),
                    ).toDto(arriveBy)
                    .distinctTrains()
                    .stopTimes
                    .filter { wanted in trainKeys(it) }
            closest(stopTimes, asked)?.let { found -> return FoundTrain(found, others(stopTimes, found, asked)) }
        }
    }
    throw TrainNotFoundException(number, stop.name)
}

/** The stop time of [stopTimes] closest in time to [asked], by its scheduled time. */
private fun closest(stopTimes: List<StopTimeDto>, asked: Instant): StopTimeDto? = stopTimes.minByOrNull { distance(it, asked) }

private fun distance(st: StopTimeDto, asked: Instant): Duration =
    (st.scheduledTime ?: st.time)?.let { runCatching { (Instant.parse(it) - asked).absoluteValue }.getOrNull() } ?: Duration.INFINITE

/**
 * The trains of [stopTimes] other than [found]: of another operator or destination (the same train another day is not
 * another one), the closest to [asked] of each.
 */
private fun others(stopTimes: List<StopTimeDto>, found: StopTimeDto, asked: Instant): List<OtherTrainDto> =
    stopTimes
        .filter { distinctKey(it) != distinctKey(found) }
        .groupBy(::distinctKey)
        .values
        .mapNotNull { closest(it, asked) }
        .sortedBy { distance(it, asked) }
        .take(MAX_OTHER_TRAINS)
        .map { OtherTrainDto(tripId = it.tripId, time = it.scheduledTime ?: it.time, line = it.line, headsign = it.headsign, agency = it.agency) }

private fun distinctKey(st: StopTimeDto) = st.agency.lowercase() to st.headsign.lowercase()

/**
 * The number of a train asked, without its leading zeros nor the case, or the mission code of an Île-de-France RER or
 * Transilien train (4 letters, "JUJU"); null otherwise.
 */
internal fun trainKey(number: String): String? =
    number.trim().lowercase().trimStart('0').takeIf { key -> key.all(Char::isLetterOrDigit) && (key.any(Char::isDigit) || MISSION_CODE.matches(key)) }

/**
 * The numbers of the train of [st] (see [trainKey]): those of its trip short name (two for a RER changing direction on
 * its way, "145044-145045"), else the last word of its line ("TGV INOUI 6633"), and the mission code of a RER or
 * Transilien train, its headsign ("JUJU").
 */
private fun trainKeys(st: StopTimeDto): Set<String> =
    buildSet {
        (st.trainNumber ?: st.line.substringAfterLast(' ')).split('-', '/', ' ').mapNotNullTo(this) { part -> trainKey(part)?.takeIf { key -> key.any(Char::isDigit) } }
        st.headsign.trim().takeIf { MISSION_HEADSIGN.matches(it) }?.let { add(it.lowercase()) }
    }

/** A mission code asked, folded (see [trainKey]). */
private val MISSION_CODE: Regex = Regex("[a-z]{4}")

/** The mission code of a RER or Transilien train as its headsign: four capital letters. */
private val MISSION_HEADSIGN: Regex = Regex("[A-Z]{4}")

/**
 * Windows of the stop times read, from the time asked: two hours before it to six after it (the train running, or the
 * next one), then the rest of the day after it.
 */
private val TRAIN_WINDOWS: List<Pair<Duration, Duration>> = listOf((-2).hours to 8.hours, 6.hours to 18.hours)

/** Other trains of the same number listed at most. */
private const val MAX_OTHER_TRAINS: Int = 3
