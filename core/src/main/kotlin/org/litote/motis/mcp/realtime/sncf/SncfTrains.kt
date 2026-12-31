package org.litote.motis.mcp.realtime.sncf

/**
 * Trains of the SNCF in Transitous and in the open data feeds of the SNCF: Transitous imports the timetable of the SNCF
 * from its NeTEx export, its trip ids are not those of the feeds, and the TER of some regions from feeds of their own. A
 * trip is matched by its train number.
 */
internal object SncfTrains {
    /**
     * Trip of the SNCF in Transitous, of the `fr-horaires-sncf` feed or of a regional one: its NeTEx id is a service
     * journey of the SNCF, e.g. `<date>_<time>_fr-horaires-sncf_FR:ServiceJourney::SN6823FERRE_…` or
     * `<date>_<time>_fr-trains-express-regionaux-zou-…_SNC:FR:ServiceJourney::SN17703FERRE_…`.
     */
    private val TRANSITOUS_TRIP: Regex = Regex("""ServiceJourney::SN\d""")

    /**
     * Trip of the SNCF in a regional feed of Transitous keeping the ids of the GTFS of the SNCF (see [FEED_TRIP]), without
     * trip short name: the TER of Hauts-de-France, e.g. `<date>_<time>_fr-horaires-theoriques-…_OCESN847633F1187_F:TER:…`,
     * and of Brittany, e.g. `<date>_<time>_fr-breizhgo-ter_OCESN854333F12860616`.
     */
    private val TRANSITOUS_OCE_TRIP: Regex = Regex("""_OCE(?:[A-Z]{2}|\d{4}(?=\d))0*(\d+)""")

    /**
     * `OCE` + 2 letters (SN: train, SA, EA, LO: TER and coaches) + train number, e.g. `OCESN5537F…`, or the 4 digits of
     * the company instead of the letters, e.g. `OCE5733891400F` for the TER 891400 of Bourgogne-Franche-Comté, run by a
     * company of its own since December 2026.
     */
    private val FEED_TRIP: Regex = Regex("""^OCE(?:[A-Z]{2}|\d{4}(?=\d))0*(\d+)""")

    /**
     * NeTEx service journey, as the feeds may name the trips once the SNCF takes its sources from NeTEx and SIRI
     * (announced for the API of the SNCF on 2026-11-24), e.g. `FR:ServiceJourney::SN6823FERRE_…`.
     */
    private val NETEX_FEED_TRIP: Regex = Regex("""ServiceJourney::[A-Z]{2}0*(\d+)""")

    /** Stop of the GTFS of the SNCF: `OCE`, then the UIC code of its station and a check digit, e.g. `StopArea:OCE87473009`. */
    private val FEED_STOP: Regex = Regex("""OCE\D*(\d{7})\d$""")

    /** UIC code (7 digits) of the station of a stop of the feeds of the SNCF, null when it has none. */
    fun feedStation(feedStopId: String): String? = FEED_STOP.find(feedStopId)?.groupValues?.get(1)

    fun isSncfTrip(tripId: String?): Boolean =
        tripId != null && (TRANSITOUS_TRIP.containsMatchIn(tripId) || TRANSITOUS_OCE_TRIP.containsMatchIn(tripId))

    /**
     * Train number of a trip of Transitous, without leading zeros: from its id when it is one of the GTFS of the SNCF
     * (these trips have no short name), else from its short name; null when not a number.
     */
    fun number(tripId: String?, tripShortName: String?): String? =
        tripId?.let(TRANSITOUS_OCE_TRIP::find)?.groupValues?.get(1)
            ?: tripShortName?.trimStart('0')?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

    /**
     * Train number of a trip of the feeds of the SNCF, from its trip id (`OCE…` or NeTEx service journey), without
     * leading zeros; null when not an SNCF train.
     */
    fun feedNumber(feedTripId: String): String? =
        (FEED_TRIP.find(feedTripId) ?: NETEX_FEED_TRIP.find(feedTripId))?.groupValues?.get(1)
}
