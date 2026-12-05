package org.litote.motis.mcp.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/**
 * Texts of the images in a language: the translations of the views (ui/src/shared/locales, copied in the resources
 * render/locales by the build), so that an image says the same words as its view. English for a missing key.
 */
class Messages private constructor(val language: String, private val messages: Map<String, String>, private val fallback: Map<String, String>) {
    /** The text of [key], its `{name}` placeholders replaced by [params]. */
    fun t(key: String, vararg params: Pair<String, Any>): String =
        params.fold(messages[key] ?: fallback[key] ?: key) { text, (name, value) -> text.replace("{$name}", value.toString()) }

    companion object {
        /**
         * Languages of the images: those of the views written in the scripts of the embedded font (Latin, Greek,
         * Cyrillic); the others (Arabic, Chinese, Japanese, Korean) fall back to English.
         */
        val LANGUAGES: Set<String> =
            setOf("cs", "da", "de", "el", "en", "es", "fi", "fr", "hu", "it", "nb", "nl", "pl", "pt", "pt-PT", "ro", "ru", "sv", "tr", "uk")

        private val cache = ConcurrentHashMap<String, Map<String, String>>()

        /** Messages of the first language of [preferred] (e.g. `fr-CH,fr;q=0.9`, or `fr`) an image can be written in, else English. */
        fun of(preferred: String?): Messages {
            val language = supported(preferred) ?: "en"
            return Messages(language, load(language), load("en"))
        }

        /** The language of [preferred] an image can be written in, or null. */
        fun supported(preferred: String?): String? =
            preferred.orEmpty().split(',').asSequence()
                .map { it.substringBefore(';').trim() }
                .filter { it.isNotEmpty() }
                .flatMap { tag ->
                    val exact = LANGUAGES.firstOrNull { it.equals(tag, ignoreCase = true) }
                    sequenceOf(exact, LANGUAGES.firstOrNull { it.equals(tag.substringBefore('-'), ignoreCase = true) })
                }
                .filterNotNull()
                .firstOrNull()

        private fun load(language: String): Map<String, String> =
            cache.getOrPut(language) {
                val text =
                    Messages::class.java.getResourceAsStream("/render/locales/$language.json")?.use { it.readBytes().decodeToString() }
                        ?: return@getOrPut emptyMap()
                (Json.parseToJsonElement(text) as JsonObject).mapNotNull { (key, value) -> (value as? JsonPrimitive)?.content?.let { key to it } }.toMap()
            }
    }
}
