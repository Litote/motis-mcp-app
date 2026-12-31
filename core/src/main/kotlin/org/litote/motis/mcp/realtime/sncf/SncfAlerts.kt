@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.ExperimentalSerializationApi
import org.litote.motis.client.model.Alert
import org.litote.motis.client.model.AlertCause
import org.litote.motis.client.model.AlertEffect
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.StopTime
import org.litote.motis.client.model.TimeRange
import org.litote.motis.mcp.dto.StationNames
import org.litote.motis.mcp.dto.plainText
import org.litote.motis.mcp.realtime.AlertSource
import org.litote.motis.mcp.realtime.CachedFeed
import org.litote.motis.mcp.realtime.FEED_REFRESH_SCOPE
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.GtfsTimeRange
import org.litote.motis.mcp.realtime.TranslatedString
import java.time.ZoneId
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Service alerts of the SNCF trains (TGV, Intercités, TER) from the GTFS-RT feed of the SNCF: Transitous has none for
 * them. They are added to the alerts of their trips in the results of MOTIS (stop times, legs), then filtered and mapped
 * as the others (see [org.litote.motis.mcp.dto.activeAlerts]).
 *
 * The alerts of the feed name a train (its trip id, without date, e.g. `OCESN849606F`), sometimes with the stops concerned:
 * these stops are not matched (the stop ids of Transitous are not those of the feed), the alert is given to the whole
 * trip, its text names the stations. The other ones name stations only (e.g. `StopArea:OCE87473009`: a ticket office
 * closed, a storm): they are given to the SNCF trains there, at the stop of a board, at the first and last ones of a leg,
 * the station known by its UIC code from the place of the stop (see [StationNames.codesNear]). The texts are translated (fr, en, de, es, it, nl): the language asked is chosen,
 * else French.
 *
 * The feed (about 700 kB) is downloaded at most once every 2 minutes by a process or a Lambda instance, only for a
 * result with SNCF trains, then served stale while it is downloaded again in the background (up to 30 minutes old: the
 * alerts change slowly); when it fails or is too slow without a value to serve, it is not used for 5 minutes. The Lambda
 * reads the alerts of the trains refreshed out of the tool calls instead (see [SncfTrainAlerts]).
 */
class SncfAlerts(
    private val httpClient: HttpClient,
    private val userAgent: String?,
    private val url: String = FEED_URL,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Scope of the background downloads of the feed. */
    backgroundScope: CoroutineScope = FEED_REFRESH_SCOPE,
) : SncfAlertSource() {
    private val feed: CachedFeed<SncfAlertIndex> =
        CachedFeed("SNCF GTFS-RT alerts", ttl = 2.minutes, timeout = 3.seconds, timeSource, staleFor = 28.minutes, backgroundScope = backgroundScope) {
            SncfAlertIndex(fetch())
        }

    override suspend fun index(numbers: Set<String>, stations: Set<String>): SncfAlertIndex? = feed.get()

    private suspend fun fetch(): FeedMessage =
        decodeGtfsRt(downloadSncfFeed(httpClient, url, userAgent)).also { feed ->
            logger.info { "SNCF alerts: ${feed.entity.count { it.alert != null }} alerts (feed of ${feed.feedTime()})" }
        }

    companion object {
        const val FEED_URL: String = SNCF_FEED_BASE_URL + "sncf-gtfs-rt-service-alerts"
    }
}

/**
 * Alerts of the SNCF trains added to those of the results of MOTIS, from the [index] of the alerts of their trains (see
 * [SncfAlerts], [SncfTrainAlerts]).
 */
abstract class SncfAlertSource : AlertSource {
    /** The alerts of the trains of [numbers] and of the [stations] (UIC codes), at least, null when not known. */
    internal abstract suspend fun index(numbers: Set<String>, stations: Set<String>): SncfAlertIndex?

    /** [stopTimes] with the alerts of their SNCF trains added to those of their place. Never fails: unchanged instead. */
    override suspend fun addToStopTimes(stopTimes: List<StopTime>, language: List<String>?): List<StopTime> {
        val sncf = stopTimes.filter { SncfTrains.isSncfTrip(it.tripId) }
        if (sncf.isEmpty()) return stopTimes
        val index = index(sncf.trainNumbers(), sncf.stationCodes()) ?: return stopTimes
        return stopTimes.map { st ->
            val alerts =
                if (SncfTrains.isSncfTrip(st.tripId)) {
                    index.alerts(st.tripId, st.tripShortName, language, cancelled = st.cancelled || st.tripCancelled) + index.stationAlerts(st.place, language)
                } else {
                    emptyList()
                }
            if (alerts.isEmpty()) st else st.copy(place = st.place.copy(alerts = st.place.alerts.orEmpty() + alerts))
        }
    }

    /** [itineraries] with the alerts of their SNCF trains added to those of their legs. Never fails: unchanged instead. */
    override suspend fun addToItineraries(itineraries: List<Itinerary>, language: List<String>?): List<Itinerary> {
        val sncf = itineraries.flatMap { it.legs }.filter(Leg::isSncf)
        if (sncf.isEmpty()) return itineraries
        val numbers = sncf.mapNotNull { SncfTrains.number(it.tripId, it.tripShortName) }.toSet()
        val index = index(numbers, sncf.flatMap { it.from.stationCodes() + it.to.stationCodes() }.toSet()) ?: return itineraries
        return itineraries.map { if (it.legs.any(Leg::isSncf)) it.copy(legs = it.legs.map { leg -> leg.withAlerts(index, language) }) else it }
    }
}

/** The numbers of the SNCF trains of these stop times. */
internal fun List<StopTime>.trainNumbers(): Set<String> = mapNotNull { SncfTrains.number(it.tripId, it.tripShortName) }.toSet()

/** The UIC codes of the stations of these stop times, most often a single one: their places read once. */
internal fun List<StopTime>.stationCodes(): Set<String> = map { it.place }.distinctBy { it.lat to it.lon }.flatMap { it.stationCodes() }.toSet()

/** The UIC codes of the French stations at this place, those the SNCF gives alerts for. */
private fun Place.stationCodes(): Set<String> = StationNames.default.codesNear(lat, lon).filter { it.startsWith(FRANCE) }.toSet()

/** UIC code of France, beginning the ones of its stations. */
private const val FRANCE: String = "87"

private fun Leg.isSncf(): Boolean = SncfTrains.isSncfTrip(tripId)

private fun Leg.withAlerts(index: SncfAlertIndex, language: List<String>?): Leg {
    if (!isSncf()) return this
    val added = index.alerts(tripId, tripShortName, language, cancelled = cancelled == true)
    return copy(
        alerts = if (added.isEmpty()) alerts else alerts.orEmpty() + added,
        from = from.withStationAlerts(index, language),
        to = to.withStationAlerts(index, language),
    )
}

private fun Place.withStationAlerts(index: SncfAlertIndex, language: List<String>?): Place {
    val added = index.stationAlerts(this, language)
    return if (added.isEmpty()) this else copy(alerts = alerts.orEmpty() + added)
}

/** The train numbers informed by the alert. */
internal fun GtfsAlert.informedTrains(): List<String> = informedEntity.mapNotNull { e -> e.trip?.let { SncfTrains.feedNumber(it.tripId) } }.distinct()

/** The UIC codes of the stations informed by an alert of stations only: the stops of an alert of trains are those of the trains. */
internal fun GtfsAlert.informedStations(): List<String> =
    if (informedEntity.any { it.trip != null }) emptyList() else informedEntity.mapNotNull { SncfTrains.feedStation(it.stopId) }.distinct()

/**
 * Alerts of the SNCF by train number, and those of stations only by UIC code: of a GTFS-RT feed, or of the trains and
 * stations read (see [SncfTrainReader]).
 */
internal class SncfAlertIndex(private val byTrain: Map<String, List<GtfsAlert>>, private val byStation: Map<String, List<GtfsAlert>> = emptyMap()) {
    constructor(feed: FeedMessage) : this(
        byTrain = feed.alertsBy(GtfsAlert::informedTrains),
        byStation = feed.alertsBy(GtfsAlert::informedStations),
    )

    /** Alerts of the stations at [place], translated as [alerts]. */
    fun stationAlerts(place: Place, language: List<String>?): List<Alert> =
        if (byStation.isEmpty()) emptyList() else place.stationCodes().flatMap { byStation[it].orEmpty() }.distinct().map { it.toMotis(language) }

    /**
     * Alerts of the train of [tripId] and [tripShortName] (Transitous), [cancelled] or not by the real time, in the first of
     * the [language]s translated, else in French.
     */
    fun alerts(tripId: String?, tripShortName: String?, language: List<String>?, cancelled: Boolean): List<Alert> =
        SncfTrains.number(tripId, tripShortName)?.let { byTrain[it] }.orEmpty().map { it.toMotis(language, cancelled) }
}

private fun FeedMessage.alertsBy(informed: (GtfsAlert) -> List<String>): Map<String, List<GtfsAlert>> =
    entity.mapNotNull { it.alert }.flatMap { alert -> informed(alert).map { it to alert } }.groupBy({ it.first }, { it.second })

/** GTFS-RT `Cause` and `Effect` values (1 to 12, 1 to 11), in their order. */
private val CAUSES: List<AlertCause> =
    listOf(
        AlertCause.UNKNOWN_CAUSE, AlertCause.OTHER_CAUSE, AlertCause.TECHNICAL_PROBLEM, AlertCause.STRIKE, AlertCause.DEMONSTRATION,
        AlertCause.ACCIDENT, AlertCause.HOLIDAY, AlertCause.WEATHER, AlertCause.MAINTENANCE, AlertCause.CONSTRUCTION,
        AlertCause.POLICE_ACTIVITY, AlertCause.MEDICAL_EMERGENCY,
    )
private val EFFECTS: List<AlertEffect> =
    listOf(
        AlertEffect.NO_SERVICE, AlertEffect.REDUCED_SERVICE, AlertEffect.SIGNIFICANT_DELAYS, AlertEffect.DETOUR,
        AlertEffect.ADDITIONAL_SERVICE, AlertEffect.MODIFIED_SERVICE, AlertEffect.OTHER_EFFECT, AlertEffect.UNKNOWN_EFFECT,
        AlertEffect.STOP_MOVED, AlertEffect.NO_EFFECT, AlertEffect.ACCESSIBILITY_ISSUE,
    )

/**
 * The alert as MOTIS gives it: its periods are open when 0 (an end of 0 is read as open, see the mapping of the alerts).
 * An alert of a train: its period, that of the train, is kept to filter the active alerts, as communication period
 * not to be told as end of the impact ("until Sun. 22 Nov. 13:00" tells nothing on a train). A train [cancelled] by the
 * real time keeps the whole period of a cancellation without its day, which tells its reason.
 */
internal fun GtfsAlert.toMotis(language: List<String>?, cancelled: Boolean = false): Alert =
    Alert(
        headerText = headerText.text(language),
        descriptionText = descriptionText.text(language),
        url = url.text(language).ifBlank { null },
        cause = CAUSES.getOrNull(cause - 1),
        effect = EFFECTS.getOrNull(effect - 1),
        communicationPeriod = (if (cancelled) activePeriod else periods()).map { TimeRange(start = Instant.fromEpochSeconds(it.start), end = Instant.fromEpochSeconds(it.end)) },
    )

/** Header of the alerts telling that their trains are cancelled, without their day. */
private val UNDATED_CANCELLATION: Regex = Regex("""trains? supprimés?\s*[.!]?""", RegexOption.IGNORE_CASE)

/** The days of a cancellation told by its description, e.g. "supprimé les 30 et 31/12". */
private val CANCELLATION_DAYS: Regex = Regex("""supprimée?s?\s+(?:le|les|du|jusqu|à partir|à compter)(?!\p{L})""", RegexOption.IGNORE_CASE)

private val SNCF_ZONE: ZoneId = ZoneId.of("Europe/Paris")

/** A period ending in the night is that of the trains of the day before. */
private const val NIGHT_HOURS: Long = 4

/**
 * The active periods, that of an undated cancellation from its last day only. The feed does not tell the day of the trains
 * cancelled: its period starts when the alert is published, the day before for a storm, and ends on the day of the
 * cancellation. The alert "Train supprimé" of the TGV 8630 of 2027-01-01, published on 12-31, was so given to the one of
 * 12-31 too; the other trains of such alerts were running on that day, by the trip updates. An alert telling its days
 * keeps its whole period.
 */
private fun GtfsAlert.periods(): List<GtfsTimeRange> {
    val period = activePeriod.singleOrNull()?.takeIf { it.end > it.start } ?: return activePeriod
    val french = listOf("fr")
    if (!UNDATED_CANCELLATION.matches(plainText(headerText.text(french)))) return activePeriod
    if (CANCELLATION_DAYS.containsMatchIn(plainText(descriptionText.text(french)))) return activePeriod
    val lastDay = java.time.Instant.ofEpochSecond(period.end).atZone(SNCF_ZONE).minusHours(NIGHT_HOURS).toLocalDate()
    return listOf(period.copy(start = maxOf(period.start, lastDay.atStartOfDay(SNCF_ZONE).toEpochSecond())))
}

/** Text in the first of the [language]s translated (`fr-FR` read as `fr`), else in French, else the first one. */
internal fun TranslatedString?.text(language: List<String>?): String {
    val translations = this?.translation.orEmpty()
    fun of(lang: String) = translations.firstOrNull { it.language.substringBefore('-').equals(lang.substringBefore('-'), ignoreCase = true) }
    return (language.orEmpty().firstNotNullOfOrNull(::of) ?: of("fr") ?: translations.firstOrNull())?.text.orEmpty()
}
