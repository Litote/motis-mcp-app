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

    /** The text of [key], or null when no language has it. */
    fun optional(key: String): String? = messages[key] ?: fallback[key]

    /**
     * The text of [key] in the plural form of [count] (`key_one`, `key_few`, `key_many`, `key_other`, as the i18next
     * JSON of the views, chosen there by Intl.PluralRules), its `{count}` and other placeholders replaced.
     */
    fun plural(key: String, count: Long, vararg params: Pair<String, Any>): String {
        val form = sequenceOf(pluralCategory(language, count), "other").map { "${key}_$it" }.firstOrNull { it in messages || it in fallback }
        return t(form ?: key, "count" to count, *params)
    }

    companion object {
        /**
         * Languages of the images: those of the views written in the scripts of the embedded font (Latin, Greek,
         * Cyrillic); the others (Arabic, Chinese, Japanese, Korean) fall back to English.
         */
        val LANGUAGES: Set<String> =
            setOf("cs", "da", "de", "el", "en", "es", "fi", "fr", "hu", "it", "nb", "nl", "pl", "pt", "pt-PT", "ro", "ru", "sv", "tr", "uk")

        /** Languages of the pages of the views (ViewPages): all those of the web app, a page having the fonts of the browser. */
        val PAGE_LANGUAGES: Set<String> = LANGUAGES + setOf("ar", "ja", "ko", "zh-Hans", "zh-Hant")

        private const val IMAGE_LOCALES: String = "/render/locales"
        private const val PAGE_LOCALES: String = "/render/viewer"

        private val cache: ConcurrentHashMap<String, Map<String, String>> = ConcurrentHashMap()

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

        /**
         * Plural category of the integer [n] in [language], the CLDR rules of the languages of the images (those of
         * Intl.PluralRules in the views): no JDK API gives them.
         */
        internal fun pluralCategory(language: String, n: Long): String =
            when (language.substringBefore('-')) {
                // 0 and 1 are singular in French and in Brazilian Portuguese, not in European Portuguese
                "fr" -> oneOrOther(n == 0L || n == 1L)
                "pt" -> oneOrOther(n == 1L || (language == "pt" && n == 0L))
                "cs" -> czech(n)
                "pl" -> polish(n)
                "ru", "uk" -> eastSlavic(n)
                "ro" -> romanian(n)
                else -> oneOrOther(n == 1L)
            }

        private fun oneOrOther(one: Boolean) = if (one) "one" else "other"

        /** 2-4, 22-24…, not 12-14. */
        private fun slavicFew(n: Long) = n % 10 in 2..4 && n % 100 !in 12..14

        private fun czech(n: Long) =
            when (n) {
                1L -> "one"
                in 2..4 -> "few"
                else -> "other"
            }

        private fun polish(n: Long) =
            when {
                n == 1L -> "one"
                slavicFew(n) -> "few"
                else -> "many"
            }

        private fun eastSlavic(n: Long) =
            when {
                n % 10 == 1L && n % 100 != 11L -> "one"
                slavicFew(n) -> "few"
                else -> "many"
            }

        private fun romanian(n: Long) =
            when {
                n == 1L -> "one"
                n == 0L || n % 100 in 1..19 -> "few"
                else -> "other"
            }

        /** Languages under another tag, as in the web app (web/src/i18n.ts): Norwegian is written in Bokmål. */
        private val ALIASES: Map<String, String> = mapOf("no" to "nb")

        /** Regions of Chinese written in traditional characters, without a script in the tag. */
        private val TRADITIONAL_REGIONS: Set<String> = setOf("tw", "hk", "mo")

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
