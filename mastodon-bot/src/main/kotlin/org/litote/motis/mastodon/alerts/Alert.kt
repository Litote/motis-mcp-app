package org.litote.motis.mastodon.alerts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * An alert asked by the account [acct] to the bot [bot], checked at [nextAt]: its [number] in the list of the account,
 * the lowest one free; [statusId], the request, to which its messages reply; [language], that of the request.
 *
 * It says where someone goes, and when: sent in direct messages only, its account never logged, deleted once over or stopped, at
 * [expiresAt] at the latest.
 */
data class Alert(
    val bot: String,
    val acct: String,
    val number: Int,
    val statusId: String,
    val language: String?,
    val createdAt: Instant,
    val nextAt: Instant,
    val expiresAt: Instant,
    val content: AlertContent,
) {
    /** The account for this bot: its alerts are listed, and counted, together. */
    val owner: String get() = owner(bot, acct)

    /** The key of this alert, not reused by the next one of the same [number]. */
    val id: String get() = "$owner#$number#${createdAt.epochSecond}"

    companion object {
        fun owner(bot: String, acct: String): String = "$bot#$acct"
    }
}

/** What an alert watches. */
@Serializable
sealed interface AlertContent

/** A stop of a train followed: its [name], its scheduled [time] there (epoch seconds) in the time zone [zone]. */
@Serializable
data class FollowedStop(val name: String, val stopId: String?, val time: Long, val zone: String?)

/**
 * A train followed until [destination]: its number as asked ([train]), its trip ([tripId], [realTimeTripId], see
 * `TrackedTrain`), its [origin], and the stop where it is taken ([boarding]) when known.
 *
 * @property announced The delay last told, in minutes: another one is told when 5 minutes from it.
 * @property sent The messages sent, numbering the next one: sent once, their count bounded.
 * @property reminded True once the arrival is told.
 * @property arrivalDelay The delay at [destination] when its real time was last known, in minutes: null when never.
 * @property departureDelay The same at [boarding].
 * @property blind The checks in a row without real time, and [blindTold] once the account knows it.
 * @property misses The checks in a row that did not find the train.
 */
@Serializable
@SerialName("train")
data class FollowedTrain(
    val train: String,
    val tripId: String,
    val realTimeTripId: String? = null,
    val origin: FollowedStop,
    val boarding: FollowedStop? = null,
    val destination: FollowedStop,
    val announced: Int = 0,
    val sent: Int = 0,
    val reminded: Boolean = false,
    val arrivalDelay: Int? = null,
    val departureDelay: Int? = null,
    val blind: Int = 0,
    val blindTold: Boolean = false,
    val misses: Int = 0,
) : AlertContent {
    /** The stop from which it is watched: where it is taken, else its origin. */
    val start: FollowedStop get() = boarding ?: origin
}

/**
 * The [request] of departures or of a journey, as written, answered at [hour]:[minute] in the time zone [zone] of its
 * place, each working day or [everyDay], until [endsAt] (epoch seconds); with their image when [images].
 *
 * @property dueAt The time of the answer to send, or being tried again: the alert is checked later than it then.
 */
@Serializable
@SerialName("recurring")
data class RecurringRequest(
    val request: String,
    val hour: Int,
    val minute: Int,
    val zone: String,
    val everyDay: Boolean,
    val images: Boolean,
    val endsAt: Long,
    val dueAt: Long,
) : AlertContent {
    val time: LocalTime get() = LocalTime.of(hour, minute)

    /** The first answer after [instant]: at the same local time whatever the clock change between two days. */
    fun next(instant: Instant): Instant = next(instant, time, everyDay, ZoneId.of(zone))

    companion object {
        /** The first [time] after [instant] in [zone], on a working day unless [everyDay]. */
        fun next(instant: Instant, time: LocalTime, everyDay: Boolean, zone: ZoneId): Instant {
            val today = instant.atZone(zone).toLocalDate()
            return generateSequence(today) { it.plusDays(1) }
                .filter { everyDay || it.dayOfWeek !in WEEK_END }
                .map { ZonedDateTime.of(it, time, zone).toInstant() }
                .first { it > instant }
        }

        private val WEEK_END: Set<DayOfWeek> = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
    }
}
