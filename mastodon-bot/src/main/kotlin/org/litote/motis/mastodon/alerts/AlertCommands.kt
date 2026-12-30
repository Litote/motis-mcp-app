package org.litote.motis.mastodon.alerts

import org.litote.motis.mastodon.BotReply
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryParser
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mcp.dto.TripResult
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * A request of alerts: by the account [acct] to the bot [bot], in the status [statusId], of the [language] of the status,
 * answered in the one of [lexicon]; [direct], a private mention; [text], the request as written; [images], the results of
 * the account given with their image.
 */
class AlertRequest(
    val bot: String,
    val acct: String,
    val statusId: String,
    val direct: Boolean,
    val language: String?,
    val lexicon: Lexicon,
    val text: String,
    val images: Boolean = false,
)

/** The alerts an account can ask, and all the accounts together. */
data class AlertLimits(val perAccount: Int = 5, val total: Int = 200)

/** The commands of the alerts (`/suivre`, `/alerte`, `/alertes`, `/stop`): the alerts created, listed and deleted in [store]. */
class AlertCommands(
    private val store: AlertStore,
    private val responder: BotResponder,
    private val zone: ZoneId,
    private val limits: AlertLimits = AlertLimits(),
    private val parser: QueryParser = QueryParser(),
    private val clock: Clock = Clock.systemUTC(),
) {
    /** The reply to [query], null when it is not a command of the alerts. */
    suspend fun reply(query: BotQuery, request: AlertRequest): BotReply? =
        when (query) {
            is BotQuery.Follow -> follow(query, request)
            is BotQuery.Recurring -> recurring(query, request)
            BotQuery.Alerts -> list(request)
            is BotQuery.Stop -> stop(query, request)
            else -> null
        }

    private suspend fun follow(query: BotQuery.Follow, request: AlertRequest): BotReply {
        val alerts = request.lexicon.alerts
        val number = query.number
        val destination = query.destination
        if (number == null || destination == null) return BotReply(alerts.followUsage)
        val own = alertsOf(request)
        // the request read again by the sweep, its reply not posted: its alert is there already
        (own.firstOrNull { it.statusId == request.statusId }?.content as? FollowedTrain)?.let { return confirmed(it, request) }
        refused(own, request)?.let { return it }

        val answer = responder.findTrain(BotQuery.Train(number, query.boarding ?: destination, query.time), request.lexicon, request.text)
        val trip = answer.trip ?: return checkNotNull(answer.reply)
        val run = Run.of(trip.itinerary)
        val from = if (query.boarding == null) 0 else trip.atStop ?: 0
        val to =
            if (query.boarding == null) {
                trip.atStop ?: run.named(destination, after = 0)
            } else {
                run.named(destination, after = from) ?: destinationOf(query, trip, run.stops[from], request)
            }
        val texts = AlertTexts(request.lexicon, zone)
        val left = to?.takeIf { it > from }?.let { run.stops.getOrNull(it) }
        val origin = run.stops.firstOrNull()?.followed(leaving = true)
        val stop = left?.followed(leaving = false)
        if (origin == null || left == null || stop == null) {
            // the station where the train starts, given alone: not the one where it is left
            if (to == 0 && query.boarding == null) return BotReply(alerts.followUsage)
            return BotReply(texts.notServed(number, destination, run.stops.drop(from + 1).map { it.name }))
        }
        val now = clock.instant()
        if (left.arrival?.isAfter(now) != true) {
            return BotReply(request.lexicon.messages.format(alerts.alreadyArrived, "train" to number, "stop" to left.name))
        }
        val train =
            FollowedTrain(
                train = number,
                tripId = trip.tripId,
                realTimeTripId = trip.realTimeTripId,
                origin = origin,
                boarding = if (query.boarding == null) null else run.stops[from].followed(leaving = true),
                destination = stop,
            )
        val expiresAt = Instant.ofEpochSecond(stop.time).plus(AFTER_ARRIVAL)
        return if (create(request, own, train, TripWatch.firstCheck(train, now), expiresAt)) confirmed(train, request) else tooMany(request)
    }

    /** The request of [query] answered once now, to know that it can be, and the time zone of its place. */
    private suspend fun recurring(query: BotQuery.Recurring, request: AlertRequest): BotReply {
        val alerts = request.lexicon.alerts
        val time = query.time
        val written = query.request
        if (time == null || written == null || written.length > MAX_REQUEST) return BotReply(alerts.recurringUsage)
        val asked = parser.parse(written, request.language)
        if (asked is BotQuery.UnknownTime) return responder.reply(asked, request.lexicon)
        val askedTime =
            when (asked) {
                is BotQuery.Departures -> asked.time
                is BotQuery.Journey -> asked.time
                else -> return BotReply(alerts.recurringUsage)
            }
        // a date: the same day each time, past soon
        if (askedTime?.date != null || askedTime?.monthDay != null) return BotReply(alerts.recurringUsage)
        val own = alertsOf(request)
        (own.firstOrNull { it.statusId == request.statusId }?.content as? RecurringRequest)?.let { return confirmed(it, request) }
        refused(own, request)?.let { return it }
        val answer = responder.reply(asked, request.lexicon, request.language, images = false, request = written)
        val placeZone = answer.answeredIn ?: return answer
        val now = clock.instant()
        val first = RecurringRequest.next(now, time, query.everyDay, placeZone)
        val end = now.atZone(placeZone).plusMonths(MONTHS).toInstant()
        val recurring =
            RecurringRequest(written, time.hour, time.minute, placeZone.id, query.everyDay, request.images, end.epochSecond, first.epochSecond)
        return if (create(request, own, recurring, first, end.plus(AFTER_END))) confirmed(recurring, request) else tooMany(request)
    }

    private fun confirmed(recurring: RecurringRequest, request: AlertRequest): BotReply =
        BotReply(withNotice(AlertTexts(request.lexicon, zone).recurring(recurring, clock.instant()), request))

    /**
     * The index of the destination of [query] in [trip], found from its station: null when it is not a stop of this train.
     * Searched from its departure from [boarding]: by night, it arrives the day after the one asked, whose train there is
     * the one of the day before.
     */
    private suspend fun destinationOf(query: BotQuery.Follow, trip: TripResult, boarding: RunStop, request: AlertRequest): Int? {
        val leaving = boarding.scheduledDeparture?.atZone(boarding.zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone)
        val time = leaving?.let { QueryTime(date = it.toLocalDate(), time = it.toLocalTime()) } ?: query.time
        val there = responder.findTrain(BotQuery.Train(checkNotNull(query.number), query.destination, time), request.lexicon, request.text)
        return there.trip?.takeIf { it.tripId == trip.tripId }?.atStop
    }

    /** The first stop after the index [after] whose name has all the words of [place], an exact name first; null without one. */
    private fun Run.named(place: String, after: Int): Int? {
        fun words(name: String): List<String> = QueryParser.fold(name).split(NOT_LETTERS).filter { it.isNotEmpty() }
        val wanted = words(place)
        if (wanted.isEmpty()) return null
        val indices = stops.indices.filter { it > after }
        return indices.firstOrNull { words(stops[it].name) == wanted } ?: indices.firstOrNull { words(stops[it].name).containsAll(wanted) }
    }

    private fun confirmed(train: FollowedTrain, request: AlertRequest): BotReply =
        BotReply(withNotice(AlertTexts(request.lexicon, zone).followed(train, clock.instant()), request))

    /** [text], and how to receive the messages of the bot when the request was not private: Mastodon hides them otherwise. */
    private fun withNotice(text: String, request: AlertRequest): String = if (request.direct) text else "$text\n${request.lexicon.alerts.privateNotice}"

    private suspend fun alertsOf(request: AlertRequest): List<Alert> {
        val now = clock.instant()
        return store.of(Alert.owner(request.bot, request.acct)).filter { it.expiresAt > now }
    }

    private fun tooMany(request: AlertRequest): BotReply =
        BotReply(request.lexicon.messages.format(request.lexicon.alerts.tooMany, "max" to limits.perAccount.toString()))

    /** The reply to an alert that cannot be added to those of the account ([own]), null when it can. */
    private suspend fun refused(own: List<Alert>, request: AlertRequest): BotReply? =
        when {
            own.size >= limits.perAccount -> tooMany(request)
            store.count() >= limits.total -> BotReply(request.lexicon.alerts.full)
            else -> null
        }

    /** Keeps [content] under the first number free after [own], those of the account; false when all are taken meanwhile. */
    private suspend fun create(request: AlertRequest, own: List<Alert>, content: AlertContent, nextAt: Instant, expiresAt: Instant): Boolean {
        val taken = own.map { it.number }.toSet()
        for (number in (1..limits.perAccount).filter { it !in taken }) {
            val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
            val alert = Alert(request.bot, request.acct, number, request.statusId, request.language, now, nextAt, expiresAt, content)
            if (store.create(alert)) return true
        }
        return false
    }

    private suspend fun list(request: AlertRequest): BotReply {
        // where the account goes, and when: not in a reply anyone can read
        if (!request.direct) return BotReply(request.lexicon.alerts.listPrivately)
        return BotReply(AlertTexts(request.lexicon, zone).list(alertsOf(request), clock.instant()))
    }

    private suspend fun stop(query: BotQuery.Stop, request: AlertRequest): BotReply {
        val alerts = request.lexicon.alerts
        val own = alertsOf(request)
        val number = query.number
        if (number == null) {
            if (own.isEmpty()) return BotReply(alerts.none)
            own.forEach { store.delete(it) }
            return BotReply(alerts.allStopped)
        }
        val alert = own.firstOrNull { it.number == number } ?: return BotReply(request.lexicon.messages.format(alerts.unknown, "number" to number.toString()))
        store.delete(alert)
        return BotReply(request.lexicon.messages.format(alerts.stopped, "number" to number.toString()))
    }

    companion object {
        /** An alert not deleted by the bot is, this long after the scheduled arrival of its train. */
        private val AFTER_ARRIVAL: Duration = Duration.ofDays(1)

        /** How long a request is answered each day, and its alert kept after it if the bot did not delete it. */
        private const val MONTHS: Long = 6
        private val AFTER_END: Duration = Duration.ofDays(1)

        /** The characters of a request kept at most. */
        private const val MAX_REQUEST: Int = 200

        private val NOT_LETTERS: Regex = Regex("""[^\p{L}\p{M}\p{N}]+""")
    }
}
