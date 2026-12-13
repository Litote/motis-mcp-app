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
    val today: List<String> = emptyList(),
    val tomorrow: List<String> = emptyList(),
    val dayAfterTomorrow: List<String> = emptyList(),
    /** Words asking the help of the bot. */
    val help: List<String> = emptyList(),
    val messages: Messages,
) {
    /** Texts of the answers: `{name}` replaced by the values given to [Messages.format]. */
    @Serializable
    data class Messages(
        val help: String,
        val departures: String,
        val arrivals: String,
        val journey: String,
        val notFound: String,
        val error: String,
        val tooMany: String,
    ) {
        fun format(template: String, vararg values: Pair<String, String>): String =
            values.fold(template) { text, (name, value) -> text.replace("{$name}", value) }
    }

    companion object {
        /** Languages of the bot, the first one the default. */
        val LANGUAGES = listOf("en", "fr", "de", "es", "it", "nl")

        private val json = Json { ignoreUnknownKeys = true }

        private val lexicons: Map<String, Lexicon> =
            LANGUAGES.associateWith { language ->
                val text =
                    Lexicon::class.java.getResource("/bot/grammar/$language.json")?.readText()
                        ?: error("bot/grammar/$language.json not found")
                json.decodeFromString(serializer(), text).also { require(it.language == language) }
            }

        /** The lexicon of [language] (a BCP 47 tag such as `fr-CA`), null when the bot does not speak it. */
        fun of(language: String?): Lexicon? = language?.substringBefore('-')?.substringBefore('_')?.lowercase()?.let(lexicons::get)

        /** The lexicons, those of [preferred] first. */
        fun ordered(preferred: String?): List<Lexicon> {
            val first = of(preferred)
            return listOfNotNull(first) + LANGUAGES.mapNotNull(lexicons::get).filter { it != first }
        }

        val default: Lexicon get() = lexicons.getValue(LANGUAGES.first())
    }
}
