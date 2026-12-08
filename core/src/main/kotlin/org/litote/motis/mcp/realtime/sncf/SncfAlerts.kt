@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.ExperimentalSerializationApi
import org.litote.motis.client.model.Alert
import org.litote.motis.client.model.AlertCause
import org.litote.motis.client.model.AlertEffect
import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.StopTime
import org.litote.motis.client.model.TimeRange
import org.litote.motis.mcp.realtime.AlertSource
import org.litote.motis.mcp.realtime.CachedFeed
import org.litote.motis.mcp.realtime.FEED_REFRESH_SCOPE
import org.litote.motis.mcp.realtime.FeedMessage
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.GtfsAlert
import org.litote.motis.mcp.realtime.TranslatedString
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * Service alerts of the SNCF trains (TGV, Intercités, TER) from the GTFS-RT feed of the SNCF: Transitous has none for
 * them. They are added to the alerts of their trips in the results of MOTIS (stop times, legs), then filtered and mapped
 * as the others (see [org.litote.motis.mcp.dto.activeAlerts]).
 *
 * The alerts of the feed name a train (its trip id, without date, e.g. `OCESN849606F`), sometimes with the stops concerned:
 * these stops are not matched (the stop ids of Transitous are not those of the feed), the alert is given to the whole
 * trip, its text names the stations. The texts are translated (fr, en, de, es, it, nl): the language asked is chosen,
 * else French.
 *
 * The feed (about 700 kB) is downloaded at most once every 2 minutes by a process or a Lambda instance, only for a
 * result with SNCF trains, then served stale while it is downloaded again in the background (up to 30 minutes old: the
 * alerts change slowly); when it fails or is too slow without a value to serve, it is not used for 5 minutes.
 *
 * With a [store] ([org.litote.motis.mcp.ServerStores.sncfFeeds]), the feed is read from it, refreshed out of the tool calls (see [SncfFeedRefresher]), kept 1
 * minute, then served stale while it is read again in the background, up to 10 minutes after its read; not refreshed,
 * it is downloaded as without a store (see [SncfFeedReader]), only by a call, and kept 2 minutes. [prefetch] reads it
 * from the store when an instance starts.
 */
class SncfAlerts(
    private val httpClient: HttpClient,
    private val userAgent: String?,
    private val url: String = FEED_URL,
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Scope of the background downloads of the feed. */
    backgroundScope: CoroutineScope = FEED_REFRESH_SCOPE,
    /** Store of the feeds refreshed out of the tool calls, null to download them. */
    store: FeedStore? = null,
    clock: Clock = Clock.System,
) : SncfAlertSource() {
    private val reader = SncfFeedReader(store, clock)

    private val feed =
        CachedFeed(
            "SNCF GTFS-RT alerts",
            ttl = if (reader.fromStore) 1.minutes else 2.minutes,
            timeout = 3.seconds,
            timeSource,
            staleFor = if (reader.fromStore) 9.minutes else 28.minutes,
            backgroundScope = backgroundScope,
        ) {
            SncfAlertIndex(
                reader.read(SncfFeed.ALERTS, ::logged, FeedMessage::feedTime) {
                    // in the background (a refresh or a prefetch), only the store: not a download by every instance
                    if (inBackground && reader.fromStore) skip()
                    ttl = 2.minutes
                    logged(downloadSncfFeed(httpClient, url, userAgent))
                },
            )
        }

    /**
     * Reads the feed from the [store], without downloading it (without a store, or a stored feed missing or too old): not
     * a download of the feed by every instance.
     */
    override fun prefetch() {
        if (reader.fromStore) feed.prefetch()
    }

    override suspend fun index(numbers: Set<String>): SncfAlertIndex? = feed.get()

    private fun logged(bytes: ByteArray): FeedMessage =
        decodeGtfsRt(bytes).also { feed -> logger.info { "SNCF alerts: ${feed.entity.count { it.alert != null }} alerts (feed of ${feed.feedTime()})" } }

    companion object {
        const val FEED_URL = SNCF_FEED_BASE_URL + "sncf-gtfs-rt-service-alerts"
    }
}

/**
 * Alerts of the SNCF trains added to those of the results of MOTIS, from the [index] of the alerts of their trains (see
 * [SncfAlerts], [SncfTrainAlerts]).
 */
abstract class SncfAlertSource : AlertSource {
    /** The alerts of the trains of [numbers] (at least), null when not known. */
    internal abstract suspend fun index(numbers: Set<String>): SncfAlertIndex?

    /** [stopTimes] with the alerts of their SNCF trains added to those of their place. Never fails: unchanged instead. */
    override suspend fun addToStopTimes(stopTimes: List<StopTime>, language: List<String>?): List<StopTime> {
        val numbers = stopTimes.filter { SncfTrains.isSncfTrip(it.tripId) }.mapNotNull { SncfTrains.number(it.tripShortName) }.toSet()
        if (numbers.isEmpty()) return stopTimes
        val index = index(numbers) ?: return stopTimes
        return stopTimes.map { st ->
            val alerts = if (SncfTrains.isSncfTrip(st.tripId)) index.alerts(st.tripShortName, language) else emptyList()
            if (alerts.isEmpty()) st else st.copy(place = st.place.copy(alerts = st.place.alerts.orEmpty() + alerts))
        }
    }

    /** [itineraries] with the alerts of their SNCF trains added to those of their legs. Never fails: unchanged instead. */
    override suspend fun addToItineraries(itineraries: List<Itinerary>, language: List<String>?): List<Itinerary> {
        val numbers = itineraries.flatMap { it.legs }.filter(Leg::isSncf).mapNotNull { SncfTrains.number(it.tripShortName) }.toSet()
        if (numbers.isEmpty()) return itineraries
        val index = index(numbers) ?: return itineraries
        return itineraries.map { if (it.legs.any(Leg::isSncf)) it.copy(legs = it.legs.map { leg -> leg.withAlerts(index, language) }) else it }
    }
}

private fun Leg.isSncf(): Boolean = SncfTrains.isSncfTrip(tripId)

private fun Leg.withAlerts(index: SncfAlertIndex, language: List<String>?): Leg {
    if (!isSncf()) return this
    val added = index.alerts(tripShortName, language)
    return if (added.isEmpty()) this else copy(alerts = alerts.orEmpty() + added)
}

/** Alerts of the SNCF by train number: of a GTFS-RT feed, or of the trains read (see [SncfTrainReader]). */
internal class SncfAlertIndex(private val byTrain: Map<String, List<GtfsAlert>>) {
    constructor(feed: FeedMessage) : this(
        feed.entity
            .mapNotNull { it.alert }
            .flatMap { alert ->
                alert.informedEntity.mapNotNull { e -> e.trip?.let { SncfTrains.feedNumber(it.tripId) } }.distinct().map { it to alert }
            }.groupBy({ it.first }, { it.second }),
    )

    /** Alerts of the train of [tripShortName] (Transitous), in the first of the [language]s translated, else in French. */
    fun alerts(tripShortName: String?, language: List<String>?): List<Alert> =
        SncfTrains.number(tripShortName)?.let { byTrain[it] }.orEmpty().map { it.toMotis(language) }
}

/** GTFS-RT `Cause` and `Effect` values (1 to 12, 1 to 11), in their order. */
private val CAUSES =
    listOf(
        AlertCause.UNKNOWN_CAUSE, AlertCause.OTHER_CAUSE, AlertCause.TECHNICAL_PROBLEM, AlertCause.STRIKE, AlertCause.DEMONSTRATION,
        AlertCause.ACCIDENT, AlertCause.HOLIDAY, AlertCause.WEATHER, AlertCause.MAINTENANCE, AlertCause.CONSTRUCTION,
        AlertCause.POLICE_ACTIVITY, AlertCause.MEDICAL_EMERGENCY,
    )
private val EFFECTS =
    listOf(
        AlertEffect.NO_SERVICE, AlertEffect.REDUCED_SERVICE, AlertEffect.SIGNIFICANT_DELAYS, AlertEffect.DETOUR,
        AlertEffect.ADDITIONAL_SERVICE, AlertEffect.MODIFIED_SERVICE, AlertEffect.OTHER_EFFECT, AlertEffect.UNKNOWN_EFFECT,
        AlertEffect.STOP_MOVED, AlertEffect.NO_EFFECT, AlertEffect.ACCESSIBILITY_ISSUE,
    )

/**
 * The alert as MOTIS gives it: its periods are open when 0 (an end of 0 is read as open, see the mapping of the alerts).
 * An alert of a train: its period, that of the train, is kept to filter the active alerts, as communication period
 * not to be told as end of the impact ("until Sun. 22 Nov. 13:00" tells nothing on a train).
 */
internal fun GtfsAlert.toMotis(language: List<String>?): Alert =
    Alert(
        headerText = headerText.text(language),
        descriptionText = descriptionText.text(language),
        url = url.text(language).ifBlank { null },
        cause = CAUSES.getOrNull(cause - 1),
        effect = EFFECTS.getOrNull(effect - 1),
        communicationPeriod = activePeriod.map { TimeRange(start = Instant.fromEpochSeconds(it.start), end = Instant.fromEpochSeconds(it.end)) },
    )

/** Text in the first of the [language]s translated (`fr-FR` read as `fr`), else in French, else the first one. */
internal fun TranslatedString?.text(language: List<String>?): String {
    val translations = this?.translation.orEmpty()
    fun of(lang: String) = translations.firstOrNull { it.language.substringBefore('-').equals(lang.substringBefore('-'), ignoreCase = true) }
    return (language.orEmpty().firstNotNullOfOrNull(::of) ?: of("fr") ?: translations.firstOrNull())?.text.orEmpty()
}
