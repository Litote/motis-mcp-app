package org.litote.motis.mcp.dto

/** Letters without decomposition, by the ones typed without the keyboard of the country: "Wroclaw Glowny" for "Wrocław Główny". */
private val PLAIN_LETTERS: Map<Char, String> =
    mapOf('ł' to "l", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ı' to "i", 'þ' to "th")

/** Abbreviations of the names of places, normalized. */
private val PLACE_ABBREVIATIONS: Map<String, String> = mapOf("st" to "saint", "ste" to "sainte", "av" to "avenue", "bd" to "boulevard", "hbf" to "hauptbahnhof", "bf" to "bahnhof")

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

/**
 * An address typed with its city: "7 rue de la Paix, 75002 Paris". The geocoder takes the name of the city for any other
 * word: the best number 7 is in Le Touquet-Paris-Plage, and the "12 rue Victor Hugo, Lyon" in Givors, district of Lyon.
 */
data class CityAddress(val street: String, val city: String, val postcode: String?) {
    /** The text to search, without the postcode: the geocoder does not find the street with it. */
    val text: String get() = "$street, $city"

    /** The street without its number, before or after its name: "rue du 8 mai 1945" for "8 rue du 8 mai 1945". */
    val streetWithoutNumber: String
        get() = street.replace(NUMBER_BEFORE, "").takeIf { it != street } ?: street.replace(NUMBER_AFTER, "")
}

/** The address of a [text] with a number and a city after a comma or a postcode, its street without abbreviation; null for another text. */
fun cityAddress(text: String): CityAddress? {
    val parts = text.split(',').map(String::trim).filter { it.isNotEmpty() }
    val [typed, end] =
        if (parts.size > 1) {
            parts[0] to parts.drop(1).firstOrNull { part -> part.any(Char::isLetter) }
        } else {
            POSTCODE_CITY.matchEntire(text.trim())?.destructured?.let { (street, city) -> street to city } ?: return null
        }
    val postcode = parts.drop(1).plus(end.orEmpty()).firstNotNullOfOrNull { POSTCODE.find(it)?.value }
    val city = end?.replace(POSTCODE, "")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (typed.none(Char::isLetter) || typed.none(Char::isDigit)) return null
    return CityAddress(fullStreet(typed), city, postcode)
}

private val NUMBER_BEFORE: Regex = Regex("""^\d+\p{L}?\s+((bis|ter|quater)\s+)?""", RegexOption.IGNORE_CASE)

private val NUMBER_AFTER: Regex = Regex("""\s+\d+\s?\p{L}?$""")

private val POSTCODE: Regex = Regex("""(?<!\S)\d{4,5}(?!\S)""")

/** The street, then the postcode and the city: "7 rue de la Paix 75002 Paris". */
private val POSTCODE_CITY: Regex = Regex("""(.*\S)\s+(\d{4,5}\s+\p{L}.*)""")

/** The abbreviations of streets the geocoder does not know, each meaning one word only (not "av.", an "avenida" too). */
private val STREET_ABBREVIATIONS: Map<String, String> =
    mapOf("bd" to "boulevard", "bld" to "boulevard", "blvd" to "boulevard", "boul" to "boulevard", "ave" to "avenue")

/** The quarter of a city at the end of a street of North America: "700 14th St NW". */
private val QUARTERS: Map<String, String> = mapOf("NW" to "Northwest", "NE" to "Northeast", "SW" to "Southwest", "SE" to "Southeast")

private val NUMBERED_STREET: Regex = Regex("""(\d+(?:st|nd|rd|th)) st\b\.?""", RegexOption.IGNORE_CASE)

/** The [street] with its abbreviations in full: "45 bd Gambetta", "700 14th St NW". */
private fun fullStreet(street: String): String {
    val words = street.replace(NUMBERED_STREET, "$1 Street").split(Regex("""\s+"""))
    return words
        .mapIndexed { i, word ->
            STREET_ABBREVIATIONS[word.lowercase().removeSuffix(".")] ?: QUARTERS[word].takeIf { i == words.lastIndex && i > 1 } ?: word
        }.joinToString(" ")
}

/** The rank of a name without the words typed (see [placeRank]). */
const val LOOKS_LIKE: Int = 4

/** The last rank of a name with all the words typed, in it or in its area (see [placeRank]). */
const val WITH_ALL_WORDS: Int = 2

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
