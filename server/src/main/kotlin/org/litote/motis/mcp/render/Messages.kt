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

        /** Languages of the pages of the views (ViewPages): all those of the web app, a page having the fonts of the browser. */
        val PAGE_LANGUAGES: Set<String> = LANGUAGES + setOf("ar", "ja", "ko", "zh-Hans", "zh-Hant")

        private const val IMAGE_LOCALES = "/render/locales"
        private const val PAGE_LOCALES = "/render/viewer"

        private val cache = ConcurrentHashMap<String, Map<String, String>>()

        /** Messages of the first language of [preferred] (e.g. `fr-CH,fr;q=0.9`, or `fr`) an image can be written in, else English. */
        fun of(preferred: String?): Messages {
            val language = supported(preferred) ?: "en"
            return Messages(language, load(IMAGE_LOCALES, language), load(IMAGE_LOCALES, "en"))
        }

        /** Messages of the web viewer (web/src/locales) in the first language of [preferred] it is translated in, else English. */
        fun page(preferred: String?): Messages {
            val language = supported(preferred, PAGE_LANGUAGES) ?: "en"
            return Messages(language, load(PAGE_LOCALES, language), load(PAGE_LOCALES, "en"))
        }

        /** The language of [preferred] among [languages] (by default those an image can be written in), or null. */
        fun supported(preferred: String?, languages: Set<String> = LANGUAGES): String? =
            preferred.orEmpty().split(',').asSequence()
                .map { it.substringBefore(';').trim() }
                .filter { it.isNotEmpty() }
                .flatMap { tag ->
                    val base = tag.substringBefore('-')
                    sequenceOf(tag, base, ALIASES[base.lowercase()]).filterNotNull()
                        .map { candidate -> languages.firstOrNull { it.equals(candidate, ignoreCase = true) } } +
                        chinese(tag, languages)
                }
                .filterNotNull()
                .firstOrNull()

        /** Languages under another tag, as in the web app (web/src/i18n.ts): Norwegian is written in Bokmål. */
        private val ALIASES = mapOf("no" to "nb")

        /** Regions of Chinese written in traditional characters, without a script in the tag. */
        private val TRADITIONAL_REGIONS = setOf("tw", "hk", "mo")

        /** Chinese of [tag] (`zh`, `zh-TW`, `zh-Hans-HK`…) in its script, else the one of its region, if one of [languages]. */
        private fun chinese(tag: String, languages: Set<String>): String? {
            val subtags = tag.lowercase().split('-')
            if (subtags.first() != "zh") return null
            val traditional = "hant" in subtags || ("hans" !in subtags && subtags.any { it in TRADITIONAL_REGIONS })
            return (if (traditional) "zh-Hant" else "zh-Hans").takeIf { it in languages }
        }

        private fun load(directory: String, language: String): Map<String, String> =
            cache.getOrPut("$directory/$language") {
                val text =
                    Messages::class.java.getResourceAsStream("$directory/$language.json")?.use { it.readBytes().decodeToString() }
                        ?: return@getOrPut emptyMap()
                (Json.parseToJsonElement(text) as JsonObject).mapNotNull { (key, value) -> (value as? JsonPrimitive)?.content?.let { key to it } }.toMap()
            }
    }
}
