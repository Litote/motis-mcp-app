package org.litote.motis.mcp.realtime

import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.StopTime

/**
 * Real time of another source applied to the stop times of a MOTIS feed, when MOTIS has none for them (e.g. its import
 * of the real time of the feed is broken). It never replaces the real time of MOTIS: when MOTIS has it again, the
 * overlay patches nothing.
 */
interface RealtimeOverlay {
    /** Name of the source, given with the stop times it gave the real time of (not only a track). */
    val source: String

    /** The stop times it patched, by index in [stopTimes], the others left as they are. Never fails: empty instead. */
    suspend fun patch(stopTimes: List<StopTime>): Map<Int, StopTime>

    /**
     * The transit [leg] of a trip (trip_details) with the real time of the source, null when it patched nothing: the trip
     * shown with the delays and cancellations of its departures. Never fails: null instead.
     */
    suspend fun patch(leg: Leg): Leg? = null

    /** Starts loading its data in the background, e.g. when a Lambda instance starts, without waiting for it. */
    fun prefetch() {
        // nothing to load by default: a source without data of its own, or loading them only when called
    }
}
