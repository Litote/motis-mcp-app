package org.litote.motis.mastodon.alerts

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.litote.motis.mastodon.BotReply
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.BotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryParser
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.reports.errorReported
import org.litote.motis.mcp.tools.TrackedRun
import org.litote.motis.mcp.tools.TrackedTrain
import org.litote.motis.mcp.tools.TrainTracker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

private val logger: KLogger = KotlinLogging.logger {}

/**
 * Checks the alerts due, every minute ([tick]), and sends their messages: a message is taken in [claims] first, then
 * marked there as sent, so that it is sent once by two ticks at the same time, or when a tick was cut before keeping its
 * alert; twice at worst, never lost.
 */
class AlertRunner(
    private val store: AlertStore,
    private val claims: BotStore,
    private val responder: BotResponder,
    private val tracker: TrainTracker,
    private val zone: ZoneId,
    private val parser: QueryParser = QueryParser(),
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Checks the alerts due of [bots], one failing not stopping the others. */
    suspend fun tick(bots: MastodonBots) {
        // one past its expiry, its last message never sent: given up
        val [expired, due] = store.due(clock.instant(), MAX_DUE).partition { it.expiresAt <= clock.instant() }
        expired.forEach { alert -> guarded { store.delete(alert) } }
        if (due.isEmpty()) return
        val checks = Semaphore(PARALLEL)
        // an alert whose bot is gone: later, until it expires; at the next tick when the bots could not be read
        val [known, orphans] = due.map { it to bots.find(it.bot)?.bot }.partition { it.second != null }
        if (!bots.unread) orphans.forEach { [alert, _] -> guarded { store.update(alert.copy(nextAt = clock.instant().plus(NO_BOT))) } }
        val recurring = known.mapNotNull { [alert, bot] -> (alert.content as? RecurringRequest)?.let { Triple(alert, it, checkNotNull(bot)) } }
        val follows = known.mapNotNull { [alert, bot] -> (alert.content as? FollowedTrain)?.let { Follow(alert, it, checkNotNull(bot)) } }
        coroutineScope {
            // the accounts following the same train: read once
            follows.groupBy { it.train.tripId to it.train.realTimeTripId }.values.forEach { group ->
                launch { checks.withPermit { guarded { follow(group) } } }
            }
            recurring.forEach { [alert, content, bot] -> launch { checks.withPermit { guarded { answer(alert, content, bot) } } } }
        }
        logger.info { "${due.size} alert(s) checked" }
    }

    /** An alert following a train, and the bot sending its messages. */
    private class Follow(val alert: Alert, val train: FollowedTrain, val bot: MastodonBot)

    /** Checks the alerts [group], following the same train. */
    private suspend fun follow(group: List<Follow>) {
        val first = group.first().train
        val start = first.start
        val number = first.train
        val asked = TrackedTrain(first.tripId, first.realTimeTripId, number, start.stopId.orEmpty(), kotlin.time.Instant.fromEpochSeconds(start.time))
        // the server of the timetables not answering: as a train without real time, its arrival still told
        var answered = true
        val found: TrackedRun? =
            try {
                tracker.track(asked)
            } catch (e: MotisToolException) {
                if (e.kind != ToolErrorKind.NOT_FOUND) {
                    logger.warn { "Train of ${group.size} alert(s) not read (${e.kind})" }
                    answered = false
                }
                null
            }
        val run = found?.let { Run.of(it.itinerary) }
        for (one in group) {
            guarded {
                val now = clock.instant()
                val train = if (found == null) one.train else one.train.copy(tripId = found.train.tripId, realTimeTripId = found.train.realTimeTripId)
                val check =
                    when {
                        run != null -> TripWatch.check(train, run, now)
                        answered -> TripWatch.missed(train, now)
                        else -> TripWatch.blind(train, now)
                    }
                tell(one, train, check)
            }
        }
    }

    /** Sends what [check] of [train] tells to the account of [one], then keeps its alert until the next check, or ends it. */
    private suspend fun tell(one: Follow, train: FollowedTrain, check: TripWatch.Check) {
        val event = check.event
        if (event != null) {
            val lexicon = lexicon(one.alert)
            val link = responder.tripLink(train.tripId, lexicon).takeUnless { event == TripEvent.Lost }
            val reply = AlertTexts.reply(AlertTexts(lexicon, zone).event(train, event), link)
            val sending = send(one.alert, one.bot, key(train, event), reply, lexicon)
            // near the arrival, tried at the next tick
            if (sending == Sending.FAILED && event !is TripEvent.Arriving) store.update(one.alert.copy(nextAt = clock.instant().plus(RETRY)))
            // checked, and sent, again by a next tick
            if (sending != Sending.SENT) return
        }
        val next = check.nextAt
        if (next == null) store.delete(one.alert) else store.update(one.alert.copy(nextAt = next, content = check.train))
    }

    /**
     * The message telling [event] of [train]: with its delay, another one being another message, when the tick having sent
     * it was cut before keeping the alert.
     */
    private fun key(train: FollowedTrain, event: TripEvent): String =
        listOfNotNull(train.sent, event.javaClass.simpleName, (event as? TripEvent.Late)?.minutes).joinToString("#")

    /**
     * Sends the answer of [recurring], due at its time: tried again every [RETRY] when the request is not answered, told
     * so at the last try; not sent [TOO_LATE] after its time, whose departures are gone, but for a last try planned just
     * before it. The last one, after six months, says so.
     */
    private suspend fun answer(alert: Alert, recurring: RecurringRequest, bot: MastodonBot) {
        val now = clock.instant()
        val dueAt = Instant.ofEpochSecond(recurring.dueAt)
        val limit = dueAt.plus(TOO_LATE)
        val lexicon = lexicon(alert)
        val tried = alert.nextAt > dueAt
        if (now <= if (tried) limit.plus(RETRY) else limit) {
            val reply = responder.reply(parser.parse(recurring.request, alert.language), lexicon, alert.language, recurring.images, recurring.request)
            val again = now.plus(RETRY)
            if (reply.answeredIn == null && again <= limit) {
                store.update(alert.copy(nextAt = again))
                return
            }
            val sending = send(alert, bot, "${recurring.dueAt}", reply, lexicon)
            if (sending == Sending.FAILED) store.update(alert.copy(nextAt = again))
            if (sending != Sending.SENT) return
        }
        prepareNext(alert, recurring, bot, now)
    }

    /** Keeps [alert] until the next time of [recurring] after [now], or ends it, told, after the last one. */
    private suspend fun prepareNext(alert: Alert, recurring: RecurringRequest, bot: MastodonBot, now: Instant) {
        val lexicon = lexicon(alert)
        val next = recurring.next(maxOf(now, Instant.ofEpochSecond(recurring.dueAt)))
        if (next.epochSecond <= recurring.endsAt) {
            store.update(alert.copy(nextAt = next, content = recurring.copy(dueAt = next.epochSecond)))
        } else {
            val sending = send(alert, bot, "end", BotReply(AlertTexts(lexicon, zone).ended(recurring)), lexicon)
            if (sending == Sending.SENT) store.delete(alert)
            if (sending == Sending.FAILED) store.update(alert.copy(nextAt = now.plus(RETRY)))
        }
    }

    private fun lexicon(alert: Alert): Lexicon = Lexicon.of(alert.language) ?: Lexicon.default

    /** What became of a message: sent, by this tick or another one; being sent by another one, maybe cut; or refused. */
    private enum class Sending { SENT, BUSY, FAILED }

    /**
     * Sends the message [event] of [alert], unless it was. It is taken for [SENDING] only, then marked as sent once it is:
     * a tick cut in between leaves it to a next one, which may send it twice rather than never.
     */
    private suspend fun send(alert: Alert, bot: MastodonBot, event: String, reply: BotReply, lexicon: Lexicon): Sending {
        val sent = "alert#${alert.id}#$event"
        val sending = "$sent#sending"
        if (claims.exists(sent)) return Sending.SENT
        if (!claims.claim(sending, SENDING)) return Sending.BUSY
        val failure =
            try {
                (bot.notify(alert.acct, alert.statusId, reply, lexicon) as? MastodonBot.Outcome.Failed)?.message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // not its text, which may quote the account
                e.javaClass.simpleName
            }
        if (failure != null) {
            claims.release(sending)
            logger.warn { "Bot failure: alert of bot ${alert.bot} not sent: $failure" }
            return Sending.FAILED
        }
        claims.put(sent, CLAIM_TTL)
        return Sending.SENT
    }

    /** Runs [check], its failure reported without the alert: neither its account nor its trip are logged. */
    private suspend fun guarded(check: suspend () -> Unit) {
        try {
            check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.errorReported(e) { "Bot failure: alert not checked" }
        }
    }

    companion object {
        /** Interval of the ticks. */
        val INTERVAL: Duration = Duration.ofMinutes(1)

        /** The alerts checked by a tick at most, the others by the next one. */
        private const val MAX_DUE: Int = 200

        /** The trains read at the same time. */
        private const val PARALLEL: Int = 8

        /** Between two tries of a request not answered or of a message refused, and how late its answer may be sent. */
        private val RETRY: Duration = Duration.ofMinutes(5)
        private val TOO_LATE: Duration = Duration.ofMinutes(30)

        private val NO_BOT: Duration = Duration.ofHours(1)
        private val CLAIM_TTL: Duration = Duration.ofDays(2)

        /** More than a tick lasts (the timeout of the function, a minute). */
        private val SENDING: Duration = Duration.ofMinutes(2)
    }
}
