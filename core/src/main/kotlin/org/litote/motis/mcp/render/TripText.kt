package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.LegDto
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.tools.hhmm
import java.time.Duration
import java.time.Instant

/**
 * The stops of a trip as text, in the language of [messages] (e.g. a reply of the Mastodon bot): its number and
 * terminus, then a line by stop, its time (the departure, the arrival at the terminus) and track, and its delay or
 * cancellation in real time:
 * ```
 * 8414 Paris Montparnasse Hall 1 - 2
 * 17:08 Bordeaux Saint-Jean voie 3
 * 19:11 Massy TGV
 * 19:21 Paris Montparnasse Hall 1 - 2
 * ```
 */
class TripText(private val result: TripResult, private val messages: Messages) {
    private val legs: List<LegDto> = result.itinerary.legs.filter { it.tripId != null }

    /** The lines of the stops, in the order of the trip. */
    private val stopLines: List<String> =
        legs.flatMap { leg ->
            val stops = listOf(leg.from) + leg.intermediateStops.orEmpty() + leg.to
            stops.mapIndexed { i, stop -> stopLine(stop, last = i == stops.lastIndex, leg.realTime) }
        }

    /** The title and all the stops. */
    fun text(): String = text(stopLines)

    /**
     * The title and the stops from the one where the train was asked ([TripResult.atStop]), for a text too long for its
     * place (a post): the stops after it, where the train goes; null when the train was asked at its first stop, or at
     * its last one (where it ends: the stops before it are where it comes from), or by its trip.
     */
    fun fromAskedStop(): String? {
        val at = result.atStop?.takeIf { it in 1 until stopLines.lastIndex } ?: return null
        return text(stopLines.drop(at))
    }

    private fun text(lines: List<String>): String = (listOf(title()) + lines).joinToString("\n")

    /** The number of the train (its line without one) and its terminus. */
    private fun title(): String {
        val leg = legs.firstOrNull() ?: return ""
        val name = leg.train?.mission ?: leg.train?.number ?: leg.trainNumber ?: leg.line
        return listOfNotNull(name, legs.last().to.name).joinToString(" ")
    }

    private fun stopLine(stop: PlaceDto, last: Boolean, realTime: Boolean): String {
        val scheduled = if (last) stop.scheduledArrival ?: stop.arrival else stop.scheduledDeparture ?: stop.departure ?: stop.scheduledArrival
        val expected = if (last) stop.arrival else stop.departure ?: stop.arrival
        return listOfNotNull(
            runCatching { hhmm(scheduled, stop.tz) }.getOrDefault("--:--"),
            stop.name,
            stop.track?.takeIf { it.isNotBlank() }?.let { messages.t("track", "track" to it) },
            state(stop, scheduled, expected, realTime),
        ).joinToString(" ")
    }

    private fun state(stop: PlaceDto, scheduled: String?, expected: String?, realTime: Boolean): String? {
        if (stop.cancelled == true) return "· " + messages.t("departures.cancelled")
        if (!realTime || scheduled == null || expected == null) return null
        // rounded to the minute, as in the views
        val delay = runCatching { Math.round(Duration.between(Instant.parse(scheduled), Instant.parse(expected)).toMillis() / 60_000.0) }.getOrDefault(0)
        return if (delay > 0) "· " + messages.t("departures.delay", "minutes" to delay) else null
    }

    companion object {
        /** The time zone of the first stop of [result], in which a local time of its request is read. */
        fun zone(result: TripResult): String? = result.itinerary.legs.firstOrNull { it.tripId != null }?.from?.tz
    }
}
