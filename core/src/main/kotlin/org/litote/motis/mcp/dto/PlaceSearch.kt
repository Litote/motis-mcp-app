package org.litote.motis.mcp.dto

/** Letters without decomposition, by the ones typed without the keyboard of the country: "Wroclaw Glowny" for "Wrocław Główny". */
private val PLAIN_LETTERS: Map<Char, String> =
    mapOf('ł' to "l", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ı' to "i", 'þ' to "th")

/** Abbreviations of the names of places, normalized. */
private val PLACE_ABBREVIATIONS: Map<String, String> = mapOf("st" to "saint", "ste" to "sainte", "hbf" to "hauptbahnhof", "bf" to "bahnhof")

/** The words of [text] compared by the searches: without case, accent nor abbreviation. */
fun searchWords(text: String): List<String> =
    normalizeName(text.lowercase().map { PLAIN_LETTERS[it] ?: it.toString() }.joinToString(""))
        .split(' ')
        .filter { it.isNotEmpty() }
        .map { PLACE_ABBREVIATIONS[it] ?: it }

/**
 * How well the place [name], in [area], matches the [text] typed, the best first: its name, a name beginning with the text
 * (its last word maybe unfinished), all the words of the text in the name or its area, all but the number of an address when
 * the name has none, else a name that only looks like it ("Latores" for "Lahore").
 */
fun placeRank(text: String, name: String, area: String?): Int {
    val asked = searchWords(text)
    val words = searchWords(name)
    if (asked.isEmpty() || words.isEmpty()) return LOOKS_LIKE
    if (words == asked) return 0
    val last = asked.last()
    // a number is entire: 5 rue de Rivoli is not the 50
    fun matches(word: String, wanted: String) = word == wanted || (wanted === last && !wanted.first().isDigit() && word.startsWith(wanted))
    if (words.size >= asked.size && asked.indices.all { matches(words[it], asked[it]) }) return 1
    val all = words + searchWords(area.orEmpty())
    fun List<String>.found() = all { wanted -> all.any { matches(it, wanted) } } && any { wanted -> words.any { matches(it, wanted) } }
    if (asked.found()) return 2
    val withoutNumber = asked.filterNot { it.first().isDigit() }
    val street = withoutNumber.size < asked.size && withoutNumber.isNotEmpty() && words.none { it.first().isDigit() }
    return if (street && withoutNumber.found()) 3 else LOOKS_LIKE
}

/** The rank of a name without the words typed (see [placeRank]). */
const val LOOKS_LIKE: Int = 4

/** These places by [placeRank] for the [text] typed, the order of the geocoder kept between those of the same rank. */
fun <T> List<T>.rankedFor(text: String, name: (T) -> String, area: (T) -> String?): List<T> = sortedBy { placeRank(text, name(it), area(it)) }

/** Countries (ISO 3166-1 alpha-2) where each language is spoken, for the cities of the same name. */
private val COUNTRIES_OF_LANGUAGES: Map<String, Set<String>> =
    mapOf(
        "fr" to setOf("FR", "BE", "CH", "LU", "MC"),
        "de" to setOf("DE", "AT", "CH", "LI"),
        "it" to setOf("IT", "CH", "SM"),
        "nl" to setOf("NL", "BE"),
        "es" to setOf("ES"),
        "pl" to setOf("PL"),
        "cs" to setOf("CZ"),
        "pt" to setOf("PT", "BR"),
    )

/**
 * These places, the cities of the same name in the countries of the [language] before the others: "Brest" typed in French
 * is the one of Brittany, not of Belarus. Only the cities named as the [text] change places between them.
 */
fun <T> List<T>.nearestCitiesFirst(text: String, language: String?, isCity: (T) -> Boolean, name: (T) -> String, country: (T) -> String?): List<T> {
    val countries = COUNTRIES_OF_LANGUAGES[language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')] ?: return this
    val indexes = indices.filter { isCity(this[it]) && searchWords(name(this[it])) == searchWords(text) }
    if (indexes.size < 2) return this
    val sorted = indexes.map { this[it] }.sortedBy { country(it)?.uppercase() !in countries }
    val result = toMutableList()
    indexes.forEachIndexed { i, index -> result[index] = sorted[i] }
    return result
}
