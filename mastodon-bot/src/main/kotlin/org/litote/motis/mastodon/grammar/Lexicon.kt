package org.litote.motis.mastodon.grammar

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The words of a language that the [QueryParser] reads (resource `bot/grammar/<language>.json`), and the texts of the
 * answers of the bot in that language. Words are matched ignoring case and accents.
 */
@Serializable
data class Lexicon(
    val language: String,
    /** Words asking the next departures, e.g. "départs". */
    val departures: List<String> = emptyList(),
    /** Words asking the next arrivals, e.g. "arrivées". */
    val arrivals: List<String> = emptyList(),
    /** Words before the origin, e.g. "de", "depuis", "d'". */
    val from: List<String> = emptyList(),
    /** Words between the origin and the destination, e.g. "à", "vers". */
    val to: List<String> = emptyList(),
    /** Words before an hour, e.g. "à", "vers". */
    val at: List<String> = emptyList(),
    /** Words before an hour of arrival, e.g. "arrivée avant". */
    val arriveBy: List<String> = emptyList(),
    /** Words before an hour of departure, e.g. "départ à", "après". */
    val departAt: List<String> = emptyList(),
    /** Words after a number of hours, e.g. "uhr" (besides "h", ":" and "am"/"pm", read in every language). */
    val hourSuffixes: List<String> = emptyList(),
    /** Words after the minutes of an hour with a suffix, e.g. "分" of "8時30分". */
    val minuteSuffixes: List<String> = emptyList(),
    /** Words before a number of hours, e.g. "kl" of "kl. 8". */
    val hourPrefixes: List<String> = emptyList(),
    /** Words asking the current time, e.g. "maintenant": the same as no time, removed from the place. */
    val now: List<String> = emptyList(),
    val today: List<String> = emptyList(),
    val tomorrow: List<String> = emptyList(),
    val dayAfterTomorrow: List<String> = emptyList(),
    /** Words before the name of a line, e.g. "ligne" of "ligne 14". */
    val line: List<String> = emptyList(),
    /**
     * Words before the place where the departures go (or the arrivals come from), e.g. "vers", "direction". Those that
     * are also words of [to] ("vers") only when the request asks departures (or arrivals) explicitly: else a journey.
     */
    val towards: List<String> = emptyList(),
    /** Words asking the help of the bot. */
    val help: List<String> = emptyList(),
    /** False for a language written without spaces between its words (Chinese, Japanese), or its particles (Korean). */
    val spaced: Boolean = true,
    /** Particles after a place, removed from it, e.g. "まで" of "大阪まで" (to Osaka). */
    val placeEndings: List<String> = emptyList(),
    val messages: Messages,
) {
    /** Texts of the answers: `{name}` replaced by the values given to [Messages.format]. */
    @Serializable
    data class Messages(
        val help: String,
        val departures: String,
        val arrivals: String,
        val journey: String,
        /** A place found nowhere: `{place}` as written. */
        val notFound: String,
        /** Another request the tools could not answer (their error, in English, is not shown): a train. */
        val failed: String,
        /** A journey the tools could not answer: from `{from}` to `{to}`, as written, at `{when}` (see [whenAt]). */
        val failedJourney: String,
        /** Departures the tools could not answer: at `{stop}`, as written, at `{when}`. */
        val failedDepartures: String,
        /** Arrivals the tools could not answer: at `{stop}`, as written, at `{when}`. */
        val failedArrivals: String,
        /** After a request not answered: how to write it one item a line, if the bot read it otherwise. */
        val rephrase: String,
        /** No itinerary from `{from}` to `{to}` at `{when}`. */
        val noJourney: String,
        /** No departure at `{stop}` at `{when}`. */
        val noDepartures: String,
        /** No arrival at `{stop}` at `{when}`. */
        val noArrivals: String,
        /** The server of the timetables not answering. */
        val unavailable: String,
        /** A place matching several ones: `{place}` as written, `{candidates}` one per line. */
        val ambiguous: String,
        /** A failure of the bot itself, answering `{request}`, as written. */
        val error: String,
        val tooMany: String,
        /** Nothing matched the line or the place asked (`{filter}`) among the next departures of `{stop}`. */
        val noMatch: String,
        /** The destinations of the departures read, `{names}`. */
        val directions: String,
        /** The origins of the arrivals read, `{names}`. */
        val origins: String,
        /** The lines of the departures read, `{names}`. */
        val lines: String,
        /** `/train {train}` without a station: how to ask the stops of a train. */
        val trainUsage: String,
        /** No train `{train}` found at `{stop}`. */
        val trainNotFound: String,
        /** Other trains of the number `{train}` at the station: `{trains}`, their time and destination. */
        val otherTrains: String,
        /** `/texte`: the replies to the account as text again, `/image` to get the images back. */
        val imagesOff: String,
        /** `/image`: the replies to the account with images from now on, `/texte` to get the text alone back. */
        val imagesOn: String,
        /** The time of a request: its `{day}` ([today], [tomorrow] or [onDate]) and its `{time}` ([fromTime] or [byTime]). */
        val whenAt: String,
        /** A request without time. */
        val fromNow: String,
        val today: String,
        /** Tomorrow, its `{date}` ([dateFormat]). */
        val tomorrow: String,
        /** Another day, its `{date}` ([dateFormat]). */
        val onDate: String,
        /** Leaving from `{time}` ([timeFormat]). */
        val fromTime: String,
        /** Arriving by `{time}` ([timeFormat]). */
        val byTime: String,
        /** Pattern of a day and month (`DateTimeFormatter`), e.g. `dd/MM`. */
        val dateFormat: String,
        /** Pattern of an hour (`DateTimeFormatter`), e.g. `H'h'mm`. */
        val timeFormat: String,
        /** The text written after the semicolon of a time, `{time}`, not read as one; how to write a time. */
        val unknownTime: String,
        /** To the account of a bot installed in self-service, no longer marked as automated: its mentions ignored until it is again. */
        val paused: String,
        /** To the account of a bot installed in self-service answering no mention for five months: purged in a month. */
        val idle: String,
        /** The texts of the alerts, null in a language where they are not translated: in English then ([Lexicon.alerts]). */
        val alerts: AlertMessages? = null,
    ) {
        fun format(template: String, vararg values: Pair<String, String>): String =
            values.fold(template) { text, [name, value] -> text.replace("{$name}", value) }
    }

    /**
     * Texts of the alerts (a train followed): `{train}` its number, `{stop}` a station, `{time}` the hour expected there,
     * `{scheduled}` the one of the timetable.
     */
    @Serializable
    data class AlertMessages(
        /** The alerts not offered by this bot. */
        val unavailable: String,
        /** `/suivre` without a train or a station: how to ask it. */
        val followUsage: String,
        /** A train followed from now on until `{stop}`, its arrival there `{day}` at `{time}`; what the account will be told. */
        val followed: String,
        /** The train already arrived at `{stop}`. */
        val alreadyArrived: String,
        /** The train does not stop at `{stop}` (after the station where it is taken): its `{stops}`. */
        val notServed: String,
        /** After an alert asked in a message that is not private: how to receive the private messages of the bot. */
        val privateNotice: String,
        /** The train late of `{delay}` minutes at `{stop}`. */
        val late: String,
        /** The train leaving late of `{delay}` minutes from `{stop}`, where it is taken. */
        val lateDeparture: String,
        /** The train on time again at `{stop}`. */
        val onTime: String,
        /** The train leaving on time again from `{stop}`. */
        val onTimeDeparture: String,
        val cancelled: String,
        /** The train no longer stopping at `{stop}`. */
        val stopCancelled: String,
        /** The train arriving at `{stop}` in `{minutes}` minutes. */
        val arriving: String,
        /** As [arriving], by the timetable: the train has no real time. */
        val arrivingScheduled: String,
        /** As [arriving], by the last real time known: there is none any more. */
        val arrivingLastKnown: String,
        /** The train runs without real time, never known: its delays cannot be told, its arrival by the timetable is. */
        val noRealTime: String,
        /** No more real time of the train: its arrival by the last one known. */
        val realTimeLost: String,
        /** The train no longer in the timetables: not followed any more. */
        val lost: String,
        /** `/alerte` without an hour or a request: how to ask it. */
        val recurringUsage: String,
        /** `{request}` answered each working day at `{time}`, the first one `{day}`, until `{end}`. */
        val recurringWorkingDays: String,
        /** The same every day. */
        val recurringEveryDay: String,
        /** A request answered each day in the list: `{request}` at `{time}`, on working days. */
        val listedWorkingDays: String,
        val listedEveryDay: String,
        /** After six months: `{request}` no longer sent, how to ask it again. */
        val ended: String,
        /** Before the list of the alerts. */
        val list: String,
        /** A train followed in the list: until `{stop}`, `{day}` at `{time}`. */
        val listedTrain: String,
        /** After the list: how to stop one. */
        val listFooter: String,
        /** The list asked in a message that is not private: to ask in private. */
        val listPrivately: String,
        val none: String,
        /** The alert `{number}` stopped. */
        val stopped: String,
        val allStopped: String,
        /** No alert `{number}`. */
        val unknown: String,
        /** The account has `{max}` alerts already. */
        val tooMany: String,
        /** Too many alerts of all the accounts. */
        val full: String,
    )

    /** The texts of the alerts in this language, else in English. */
    val alerts: AlertMessages get() = messages.alerts ?: checkNotNull(default.messages.alerts) { "No text of the alerts in English" }

    /** The language of a post (ISO 639-1, as Mastodon takes it): `zh` for both scripts of Chinese. */
    val postLanguage: String get() = language.substringBefore('-')

    companion object {
        /**
         * Languages of the bot, the first one the default: those of motis-mcp-app (see `Messages.PAGE_LANGUAGES`),
         * Portuguese once.
         */
        val LANGUAGES: List<String> =
            listOf(
                "en", "fr", "de", "es", "it", "nl", "pt", "pl", "cs", "da", "sv", "nb", "fi", "hu", "ro", "tr", "el", "ru", "uk", "ar",
                "ja", "ko", "zh-Hans", "zh-Hant",
            )

        private val json: Json = Json { ignoreUnknownKeys = true }

        private val lexicons: Map<String, Lexicon> =
            LANGUAGES.associateWith { language ->
                val text =
                    Lexicon::class.java.getResource("/bot/grammar/$language.json")?.readText()
                        ?: error("bot/grammar/$language.json not found")
                json.decodeFromString(serializer(), text).also { require(it.language == language) }
            }

        /**
         * The lexicon of [language] (a BCP 47 tag such as `fr-CA`, `zh-TW`), null when the bot does not speak it: the
         * traditional script of Chinese for Taiwan, Hong Kong and Macao, Norwegian Bokmål for Norwegian.
         */
        fun of(language: String?): Lexicon? {
            val tag = language?.replace('_', '-')?.lowercase() ?: return null
            val id =
                when (val base = tag.substringBefore('-')) {
                    "zh" -> if (listOf("-hant", "-tw", "-hk", "-mo").any { tag.contains(it) }) "zh-Hant" else "zh-Hans"
                    "no", "nn" -> "nb"
                    else -> base
                }
            return lexicons[id]
        }

        /** The lexicons, those of [preferred] first. */
        fun ordered(preferred: String?): List<Lexicon> {
            val first = of(preferred)
            return listOfNotNull(first) + LANGUAGES.mapNotNull(lexicons::get).filter { it != first }
        }

        val default: Lexicon get() = lexicons.getValue(LANGUAGES.first())

        /** The message [message] of [language], in English when the language has no lexicon. */
        fun message(language: String?, message: (Messages) -> String): String = message((of(language) ?: default).messages)
    }
}
