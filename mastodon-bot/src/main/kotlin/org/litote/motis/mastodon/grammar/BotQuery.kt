package org.litote.motis.mastodon.grammar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay

/** What a mention asks the bot. */
sealed interface BotQuery {
    /**
     * The next departures (or arrivals) of [stop]; those of [line] only, and through [via] only (after the stop, or
     * before it for the arrivals), when given; [journeys], the ways of cutting a place written alone into two places
     * ("paris nantes"), tried as a journey when [stop] is not found or is ambiguous.
     */
    data class Departures(
        val stop: String,
        val arrivals: Boolean = false,
        val time: QueryTime? = null,
        val journeys: List<Route> = emptyList(),
        val line: String? = null,
        val via: String? = null,
    ) : BotQuery

    /**
     * A journey: its origin and destination, among [routes] (the ways of cutting the text into two places, the most
     * likely first, see [QueryParser]), leaving (or arriving with [arriveBy]) at [time].
     */
    data class Journey(val routes: List<Route>, val time: QueryTime? = null, val arriveBy: Boolean = false) : BotQuery

    /**
     * The stops of the train numbered [number] (`/train 8414 Bordeaux`), found at the station [stop] (null when not
     * written: the bot tells how to ask), the closest to [time] (now when null).
     */
    data class Train(val number: String, val stop: String?, val time: QueryTime? = null) : BotQuery

    /**
     * The images of the replies to the account, kept for it: on ([on], `/image`) or off again (`/texte`, the results as
     * text, by default).
     */
    data class Images(val on: Boolean) : BotQuery

    /**
     * The train numbered [number] followed for the account (`/suivre 8414 Paris.Bordeaux`): from [boarding], the station
     * where it is taken, when written, to [destination], where it is left (null when not written: the bot tells how to
     * ask), the closest to [time] (now when null).
     */
    data class Follow(val number: String?, val boarding: String?, val destination: String?, val time: QueryTime? = null) : BotQuery

    /**
     * The [request] of departures or of a journey, as written, answered at [time] each working day, or [everyDay]
     * (`/alerte 8h 7/7 Paris.Avignon`): null without one, or without a time: the bot tells how to ask.
     */
    data class Recurring(val time: LocalTime?, val everyDay: Boolean, val request: String?) : BotQuery

    /** The list of the alerts of the account (`/alertes`). */
    data object Alerts : BotQuery

    /** The alert numbered [number] in that list stopped (`/stop 2`), all of them when null (`/stop`). */
    data class Stop(val number: Int?) : BotQuery

    /** The [text] written after the semicolon of a time (`Avignon;lundi`), not read as one: the bot tells it. */
    data class UnknownTime(val text: String) : BotQuery

    /** Nothing understood: the bot answers with its help. */
    data object Help : BotQuery
}

/** An origin and a destination, as written. */
data class Route(val from: String, val to: String)

/**
 * A time of a query: a day ([date], else [monthDay] of this year or of the next one when already past, else
 * [dayOffset] days after today) and an hour ([time]), each one optional.
 */
data class QueryTime(val dayOffset: Int = 0, val date: LocalDate? = null, val time: LocalTime? = null, val monthDay: MonthDay? = null) {
    /**
     * The local date-time asked, [now] being the current local time: an hour without day already passed by more than
     * an hour is the one of the next day ("8h" written at 22:00); a day without hour keeps the hour of now.
     */
    fun resolve(now: LocalDateTime): LocalDateTime {
        val today = now.toLocalDate()
        val day =
            date
                ?: monthDay?.let { it.atYear(today.year).takeUnless { day -> day.isBefore(today) } ?: it.atYear(today.year + 1) }
                ?: today.plusDays(dayOffset.toLong())
        val hour = time ?: now.toLocalTime()
        val asked = LocalDateTime.of(day, hour)
        val explicitDay = date != null || monthDay != null || dayOffset != 0
        return if (!explicitDay && asked.isBefore(now.minusHours(1))) asked.plusDays(1) else asked
    }
}
