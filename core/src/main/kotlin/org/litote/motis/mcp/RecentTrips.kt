package org.litote.motis.mcp

/**
 * The trip ids given recently (departures, plan_journey), to find the one a model meant when it copied it with another
 * start time: a small model often writes the departure time of the stop instead (`20261210_11:44_…SN6611…` for
 * `20261210_11:00_…SN6611…`). MOTIS ids are `YYYYMMDD_HH:MM_<feed>_<trip>`: the trip is known by its day and the rest.
 * The runs of a trip by frequency differ by their start time only: several given, none is guessed.
 */
internal class RecentTrips(private val maxSize: Int = 20_000) {
    // the id given for each trip, or SEVERAL; access order: the first entry is the least recently used
    private val ids: LinkedHashMap<String, String> =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > maxSize
        }

    fun remember(tripIds: Sequence<String>) {
        synchronized(ids) { tripIds.forEach { id -> key(id)?.let { key -> ids.merge(key, id) { given, new -> if (given == new) given else SEVERAL } } } }
    }

    /** The only trip id given recently for the day and the trip of [tripId], if it differs from it. */
    fun resolve(tripId: String): String? = key(tripId)?.let { key -> synchronized(ids) { ids[key] } }?.takeIf { it != tripId && it != SEVERAL }

    private companion object {
        /** Instead of an id: trips given with several start times. */
        const val SEVERAL: String = ""

        val ID: Regex = Regex("""(\d{8})_\d{1,2}:\d{2}_(.+)""")

        fun key(tripId: String): String? = ID.matchEntire(tripId)?.let { "${it.groupValues[1]}_${it.groupValues[2]}" }
    }
}
