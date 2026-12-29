package org.litote.motis.mcp.tools

import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ResolvedPlace
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.toDto
import org.litote.motis.mcp.dto.withRealTimeOf
import kotlin.time.Instant

/**
 * A train followed: its trip [tripId], the same train in another data source giving its real time ([realTimeTripId], see
 * `trip_details`), and what finds it again when its trip is gone from the timetable, which the server imports again every
 * day: its [number], and a station where it stops ([stopId]) at its scheduled time ([stopTime]).
 */
data class TrackedTrain(val tripId: String, val realTimeTripId: String?, val number: String, val stopId: String, val stopTime: Instant)

/** The [itinerary] of a train followed now, and the [train] as found: with other trip ids when it was found again. */
class TrackedRun(val train: TrackedTrain, val itinerary: ItineraryDto)

/** The trains followed, read out of the tools: only their stops and times (see [MotisGateway.trackedTrip]). */
fun interface TrainTracker {
    /** The run of [train] now. Fails with a [MotisToolException] when it cannot be read. */
    suspend fun track(train: TrackedTrain): TrackedRun
}

/** The trains followed through [gateway]. */
class MotisTrainTracker(private val gateway: MotisGateway) : TrainTracker {
    override suspend fun track(train: TrackedTrain): TrackedRun =
        try {
            TrackedRun(train, itinerary(train))
        } catch (e: MotisToolException) {
            if (e.kind != ToolErrorKind.NOT_FOUND) throw e
            val again = findAgain(train) ?: throw e
            TrackedRun(again, itinerary(again))
        }

    private suspend fun itinerary(train: TrackedTrain): ItineraryDto {
        val own = gateway.trackedTrip(train.tripId).toDto()
        val twinId = train.realTimeTripId?.takeIf { it != train.tripId } ?: return own
        return try {
            own.withRealTimeOf(gateway.trackedTrip(twinId).toDto())
        } catch (_: MotisToolException) {
            // the twin is only for its real time
            own
        }
    }

    /** The same train under its new trip id: its number at its station, at the same scheduled time; null otherwise. */
    private suspend fun findAgain(train: TrackedTrain): TrackedTrain? {
        val stop = ResolvedPlace(train.stopId, train.stopId, 0.0, 0.0, isStop = true)
        val found = findTrain(gateway, train.number, stop, train.stopTime, language = null).stopTime
        val sameTime = found.scheduledTime?.let { runCatching { Instant.parse(it) }.getOrNull() } == train.stopTime
        return train.copy(tripId = found.tripId, realTimeTripId = found.realTimeTripId).takeIf { sameTime && found.tripId != train.tripId }
    }
}
