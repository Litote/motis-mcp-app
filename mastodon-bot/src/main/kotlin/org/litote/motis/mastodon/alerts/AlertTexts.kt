package org.litote.motis.mastodon.alerts

import org.litote.motis.mastodon.BotReply
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.grammar.Lexicon
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** The messages of the alerts in the language of [lexicon]: the hours in the time zone of their station, else in [zone]. */
internal class AlertTexts(private val lexicon: Lexicon, private val zone: ZoneId) {
    private val messages: Lexicon.Messages = lexicon.messages
    private val alerts: Lexicon.AlertMessages = lexicon.alerts

    private fun zone(stop: FollowedStop): ZoneId = stop.zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone

    private fun hour(time: Instant, zone: ZoneId): String = time.atZone(zone).format(DateTimeFormatter.ofPattern(messages.timeFormat))

    /** The day of [time]: "aujourd'hui", "demain (17/12)", "le 24/12". */
    private fun day(time: Instant, zone: ZoneId, now: Instant): String {
        val day = time.atZone(zone).toLocalDate()
        val date = day.format(DateTimeFormatter.ofPattern(messages.dateFormat))
        return when (ChronoUnit.DAYS.between(LocalDate.ofInstant(now, zone), day)) {
            0L -> messages.today
            1L -> messages.format(messages.tomorrow, "date" to date)
            else -> messages.format(messages.onDate, "date" to date)
        }
    }

    private fun arrival(template: String, train: FollowedTrain, now: Instant, maxName: Int = Int.MAX_VALUE): String {
        val stop = train.destination
        val time = Instant.ofEpochSecond(stop.time)
        return messages.format(template, "train" to train.train, "stop" to cut(stop.name, maxName), "day" to day(time, zone(stop), now), "time" to hour(time, zone(stop)))
    }

    fun followed(train: FollowedTrain, now: Instant): String = arrival(alerts.followed, train, now)

    /** The message of [event] of [train]. */
    fun event(train: FollowedTrain, event: TripEvent): String {
        fun text(template: String, stop: FollowedStop? = null, expected: Instant? = null, vararg values: Pair<String, String>): String =
            messages.format(
                template,
                "train" to train.train,
                "stop" to stop?.name.orEmpty(),
                "time" to if (stop != null && expected != null) hour(expected, zone(stop)) else "",
                "scheduled" to if (stop != null) hour(Instant.ofEpochSecond(stop.time), zone(stop)) else "",
                *values,
            )
        return when (event) {
            is TripEvent.Late -> text(if (event.leaving) alerts.lateDeparture else alerts.late, event.stop, event.expected, "delay" to event.minutes.toString())
            is TripEvent.OnTime -> text(if (event.leaving) alerts.onTimeDeparture else alerts.onTime, event.stop, event.expected)
            is TripEvent.Arriving -> {
                val template =
                    when (event.source) {
                        TripEvent.Source.REAL_TIME -> alerts.arriving
                        TripEvent.Source.LAST_KNOWN -> alerts.arrivingLastKnown
                        TripEvent.Source.TIMETABLE -> alerts.arrivingScheduled
                    }
                text(template, event.stop, event.expected, "minutes" to event.minutes.toString())
            }
            is TripEvent.NoRealTime -> text(alerts.noRealTime, event.stop, event.expected)
            is TripEvent.RealTimeLost -> text(alerts.realTimeLost, event.stop, event.expected)
            is TripEvent.StopCancelled -> text(alerts.stopCancelled, event.stop)
            TripEvent.Cancelled -> text(alerts.cancelled)
            TripEvent.Lost -> text(alerts.lost)
        }
    }

    private fun recurring(template: String, recurring: RecurringRequest, day: String = "", maxName: Int = MAX_NAME): String {
        val end = Instant.ofEpochSecond(recurring.endsAt).atZone(ZoneId.of(recurring.zone)).toLocalDate()
        return messages.format(
            template,
            "time" to recurring.time.format(DateTimeFormatter.ofPattern(messages.timeFormat)),
            "day" to day,
            "end" to end.format(DateTimeFormatter.ofPattern(messages.dateFormat)),
            // last: the text of the account, where nothing is replaced
            "request" to cut(recurring.request.lines().map(String::trim).filter(String::isNotEmpty).joinToString(" "), maxName),
        )
    }

    fun recurring(recurring: RecurringRequest, now: Instant): String {
        val day = day(Instant.ofEpochSecond(recurring.dueAt), ZoneId.of(recurring.zone), now)
        return recurring(if (recurring.everyDay) alerts.recurringEveryDay else alerts.recurringWorkingDays, recurring, day)
    }

    fun ended(recurring: RecurringRequest): String = recurring(alerts.ended, recurring)

    private fun cut(name: String, max: Int): String = if (name.length <= max) name else name.take(max - 1) + "…"

    /** The list of [all] the alerts of an account, each with its number: their requests and stations cut to fit in a post. */
    fun list(all: List<Alert>, now: Instant): String {
        if (all.isEmpty()) return alerts.none
        val texts = (MAX_NAME downTo MIN_NAME).asSequence().map { list(all, now, it) }
        return texts.firstOrNull { it.length <= BotResponder.MAX_TEXT } ?: list(all, now, MIN_NAME)
    }

    private fun list(all: List<Alert>, now: Instant, maxName: Int): String {
        val lines =
            all.map { alert ->
                val text =
                    when (val content = alert.content) {
                        is FollowedTrain -> arrival(alerts.listedTrain, content, now, maxName)
                        is RecurringRequest -> recurring(if (content.everyDay) alerts.listedEveryDay else alerts.listedWorkingDays, content, maxName = maxName)
                    }
                "${alert.number}. $text"
            }
        return (listOf(alerts.list) + lines + alerts.listFooter).joinToString("\n")
    }

    /** The train [train] not stopping at [stop], its [stops] cut to fit in a post. */
    fun notServed(train: String, stop: String, stops: List<String>): String {
        fun text(names: String) = messages.format(alerts.notServed, "train" to train, "stop" to stop.take(MAX_NAME), "stops" to names)
        var kept = stops
        while (kept.size > 1 && text(kept.joinToString(", ") + "…").length > BotResponder.MAX_TEXT) kept = kept.dropLast(1)
        return text(kept.joinToString(", ") + if (kept.size < stops.size) "…" else "")
    }

    companion object {
        private const val MAX_NAME: Int = 100
        private const val MIN_NAME: Int = 10

        fun reply(text: String, link: String? = null): BotReply = BotReply(listOfNotNull(text, link).joinToString("\n"))
    }
}
