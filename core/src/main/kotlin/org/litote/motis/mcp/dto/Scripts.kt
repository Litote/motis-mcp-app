package org.litote.motis.mcp.dto

import org.litote.motis.client.model.Itinerary
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Place
import org.litote.motis.client.model.RouteInfo
import org.litote.motis.client.model.StopTime

/** Scripts of the letters of a name written in Latin letters ("Gérone", "Brux.-Midi/Brus.-Zuid"). */
private val LATIN_SCRIPTS: Set<Character.UnicodeScript> = setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.COMMON, Character.UnicodeScript.INHERITED)

/** Whether [this] has a letter in another script than the Latin one: "新大阪", "Αθήνα". */
fun String.hasNonLatinLetters(): Boolean =
    codePoints().anyMatch { Character.isLetter(it) && Character.UnicodeScript.of(it) !in LATIN_SCRIPTS }

/** Languages written in another script than the Latin one (ISO 639-1): their users read the names of the feed. */
private val NON_LATIN_LANGUAGES: Set<String> =
    setOf(
        "ja", "zh", "ko", "ru", "uk", "be", "bg", "sr", "mk", "kk", "el", "ar", "fa", "ur", "he", "yi", "th", "hi", "mr", "ne",
        "bn", "ta", "te", "ka", "hy", "km", "lo", "my", "am", "si",
    )

private const val FALLBACK_LANGUAGE: String = "en"

/**
 * The languages to ask MOTIS again when its names are in another script than the Latin one (新大阪 of the Japanese feed,
 * translated in English only): [language] then English, MOTIS taking the first one the feed has a translation in ("SHIN-OSAKA").
 * Null when it is useless: a user reading another script (ja, zh-TW...), or English already asked. English is not asked
 * from the start: it would replace the names of the feeds translated in English but not in the language of the user
 * ("Brux.-Midi/Brus.-Zuid" of the SNCB in Italian, not "Bruxelles-Midi").
 */
fun latinFallback(language: List<String>?): List<String>? {
    val tags = language.orEmpty().map { it.trim().lowercase().substringBefore('-').substringBefore('_') }
    if (tags.firstOrNull() in NON_LATIN_LANGUAGES || FALLBACK_LANGUAGE in tags) return null
    return language.orEmpty() + FALLBACK_LANGUAGE
}

/** Names of the stops and of the destinations of a leg. */
fun Leg.names(): Sequence<String> =
    sequenceOf(from.name, to.name) + listOfNotNull(headsign, tripTo?.name) + intermediateStops.orEmpty().map(Place::name)

/** Names of the stops and of the destinations of an itinerary. */
fun Itinerary.names(): Sequence<String> = legs.asSequence().flatMap(Leg::names)

/** Names of the stops and of the destination of a stop time. */
fun StopTime.names(): Sequence<String> =
    sequenceOf(headsign, place.name, tripTo.name) + (previousStops.orEmpty() + nextStops.orEmpty()).map(Place::name)

/**
 * The leg with the name of its line in Latin letters, for the users reading the names asked again in English (see
 * [latinFallback]): the Japanese feed has no translation of its trains ("のぞみ340号" -> "Nozomi 340").
 */
fun Leg.romanized(): Leg = copy(displayName = displayName?.let(::romanizedServiceName), routeShortName = routeShortName?.let(::romanizedServiceName))

/** The itinerary with the names of its lines in Latin letters (see [Leg.romanized]). */
fun Itinerary.romanized(): Itinerary = copy(legs = legs.map(Leg::romanized))

/** The stop time with the name of its line in Latin letters (see [Leg.romanized]). */
fun StopTime.romanized(): StopTime = copy(displayName = romanizedServiceName(displayName), routeShortName = romanizedServiceName(routeShortName))

/** The route with the names of its lines in Latin letters (see [Leg.romanized]). */
fun RouteInfo.romanized(): RouteInfo = copy(transitRoutes = transitRoutes.map { it.copy(shortName = romanizedServiceName(it.shortName)) })
