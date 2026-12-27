package org.litote.motis.mcp.dto

private val WORD: Regex = Regex("""\p{L}+""")

private const val VOWELS: String = "AEIOUYÀÂÄÁÉÈÊËÍÌÎÏÓÒÔÖÚÙÛÜŸ"

/** Small words of the place names, in lowercase but at the start: "Paris Gare de Lyon", "Saint-Germain-en-Laye". */
private val SMALL_WORDS: Set<String> =
    setOf(
        "de", "du", "des", "la", "le", "les", "et", "en", "sur", "sous", "au", "aux", "lès", "lez",
        "di", "del", "della", "dei", "degli", "da", "al", "am", "im", "an", "der", "bei",
    )

/** Abbreviations without vowel that are not acronyms. */
private val ABBREVIATIONS: Set<String> = setOf("ST", "MT")

/** Spanish prefix of the stops of the Spain-France high-speed feed: "Estación de tren Valence", "Estación de tren NIMES". */
private val SPANISH_STATION_PREFIX: Regex = Regex("""^Estaci[oó]n de tren\s+""", RegexOption.IGNORE_CASE)

/**
 * Feeds that start the name of every station with "Gare de " ("Gare de Clisson" of TER BreizhGo), by the prefix of their
 * stop ids. Not the others: "Gare de Lyon" or "Gare du Nord" is the full name of a metro or RER stop.
 */
private val GARE_PREFIX_FEEDS: List<String> = listOf("fr-breizhgo-ter_")

/** "Gare de " or "Gare d'" at the start of a name: "Gare de La Baule-Escoublac" is "La Baule-Escoublac". */
private val GARE_PREFIX: Regex = Regex("""^Gare\s+(?:de\s+|d['’]\s*)(?=\S)""", RegexOption.IGNORE_CASE)

/** Names cut by their feed at 30 characters, and entire. */
private val CUT_NAMES: Map<String, String> =
    mapOf(
        "Moûtiers-Salins-Brides-les-Bai" to "Moûtiers-Salins-Brides-les-Bains",
        "Moûtiers-Salins-Brides-les-B." to "Moûtiers-Salins-Brides-les-Bains",
    )

/** An empty part of a name, between a comma and a hyphen: "Visakhapatnam,  -", "Karahia,  -Zamania" of FlixBus in India. */
private val EMPTY_PART: Regex = Regex("""\s*,\s*-\s*""")

/** [name] without its empty parts, those of the feeds that join the parts of an address without checking them. */
internal fun withoutEmptyParts(name: String): String {
    if (!EMPTY_PART.containsMatchIn(name)) return name
    return name.split(EMPTY_PART).filter { it.isNotBlank() }.joinToString(", ") { it.trim() }.ifEmpty { name }
}

/** An internal code at the end of a name: "RAIL_5241" of "TransDev RAIL_5241". */
private val TRAILING_CODE: Regex = Regex("""\s+\p{Lu}+_\d+$""")

/** Name of an operator as displayed: without the internal code of its feed ("TransDev RAIL_5241", "CAL_CIRCUMETNEA"). */
fun displayAgency(name: String): String = name.replace(TRAILING_CODE, "").replace('_', ' ').trim()

/** Names of lines that are codes, by their raw name: the slow Ouigo of the SNCF. */
private val LINE_CODES: Map<String, String> = mapOf("OUIGO_TC" to "OUIGO Train Classique")

/** A missing name written by a feed: "NULL" of "NULL 205D". */
private val NULL_NAME: Regex = Regex("""^NULL(\s+|$)""")

/** Raw name of a line of a feed as displayed (see [LINE_CODES], [NULL_NAME]), its number kept: "OUIGO_TC 4080". */
internal fun displayLine(name: String): String {
    val line = name.trim().replace(NULL_NAME, "")
    val code = LINE_CODES.entries.firstOrNull { line == it.key || line.startsWith("${it.key} ") } ?: return line
    return code.value + line.removePrefix(code.key)
}

/** Codes of the stops given as headsigns by a feed, with its operator: "XPB", a coach of BlaBlaCar to Paris Bercy. */
private val STOP_CODE: Regex = Regex("""\p{Lu}{3}""")

/** Whether the [headsign] of a trip of [agency] is the code of its terminus, not a name. */
fun isStopCode(headsign: String, agency: String): Boolean = STOP_CODE.matches(headsign.trim()) && agency.contains("blablacar", ignoreCase = true)

/**
 * Name of a stop or of a destination as displayed: some feeds write them in capitals ("LYON PERRACHE" of Trenitalia),
 * the others in mixed case ("Lyon Perrache"). A name in capitals gets the mixed case, except its acronyms (words without
 * vowel: "TGV", "CDG"); a name already in mixed case is kept as is. The Spanish prefix "Estación de tren" of the AVE feed is dropped ("Valence", not
 * "Estación de tren Valence"), and so is the "Gare de " of the feeds of [GARE_PREFIX_FEEDS], given the [stopId] of the
 * stop (or of the terminus of a destination): "Clisson", not "Gare de Clisson", as on the boards of the stations.
 */
fun displayName(rawName: String, stopId: String? = null): String {
    val gare = stopId != null && GARE_PREFIX_FEEDS.any { stopId.startsWith(it) }
    CUT_NAMES[rawName]?.let { return it }
    val name =
        withoutEmptyParts(rawName)
            .replace(SPANISH_STATION_PREFIX, "")
            .let { if (gare) it.replace(GARE_PREFIX, "").replaceFirstChar(Char::titlecase) else it }
            .ifBlank { rawName }
    if (name.any(Char::isLowerCase) || name.count(Char::isLetter) < 2) return name
    return WORD.replace(name) { match ->
        val word = match.value
        val lower = word.lowercase()
        val first = name.substring(0, match.range.first).none(Char::isLetter)
        // d'Abeau, l'Isle
        val elision = word.length == 1 && name.getOrNull(match.range.last + 1).let { it == '\'' || it == '’' }
        when {
            !first && (elision || lower in SMALL_WORDS) -> lower
            elision -> word
            word !in ABBREVIATIONS && word.none { it in VOWELS } -> word
            else -> lower.replaceFirstChar { it.titlecase() }
        }
    }
}

/** Four capital letters: the mission code of an Île-de-France RER or Transilien train ("JUJU"), given as its headsign. */
private val MISSION_CODE: Regex = Regex("""\p{Lu}{4}""")

/**
 * [headsign] of a trip going to [tripTo] (of stop id [tripToStopId]) as displayed: a mission code ("JUJU", not a word of the name of the terminus
 * "Juvisy", unlike the "ROMA" of "ROMA TERMINI") kept in capitals, as on the screens of the stations; else as
 * [displayName].
 */
fun displayHeadsign(headsign: String, tripTo: String?, tripToStopId: String? = null): String {
    val code = headsign.trim()
    val terminusWords = WORD.findAll(tripTo.orEmpty()).map { it.value.uppercase() }.toSet()
    return if (MISSION_CODE.matches(code) && code !in terminusWords) code else displayName(headsign, tripToStopId)
}

/** Names of the services of the Shinkansen, in hiragana in the Japanese feed: "のぞみ340号" is the Nozomi 340. */
private val SHINKANSEN_SERVICES: Map<String, String> =
    mapOf(
        "のぞみ" to "Nozomi", "ひかり" to "Hikari", "こだま" to "Kodama", "みずほ" to "Mizuho", "さくら" to "Sakura",
        "つばめ" to "Tsubame", "はやぶさ" to "Hayabusa", "はやて" to "Hayate", "やまびこ" to "Yamabiko", "なすの" to "Nasuno",
        "こまち" to "Komachi", "つばさ" to "Tsubasa", "とき" to "Toki", "たにがわ" to "Tanigawa", "かがやき" to "Kagayaki",
        "はくたか" to "Hakutaka", "あさま" to "Asama", "つるぎ" to "Tsurugi", "かもめ" to "Kamome",
    )

/** A Shinkansen service and its number, "号" meaning "number": "のぞみ340号". */
private val SHINKANSEN_TRAIN: Regex = Regex("""^(${SHINKANSEN_SERVICES.keys.joinToString("|")})\s*(\d*)\s*号?$""")

/** [name] of a line with the service of a Shinkansen in Latin letters ("のぞみ340号" -> "Nozomi 340"), else as is. */
fun romanizedServiceName(name: String): String {
    val match = SHINKANSEN_TRAIN.matchEntire(name.trim()) ?: return name
    val (service, number) = match.destructured
    return listOf(SHINKANSEN_SERVICES.getValue(service), number).filter { it.isNotEmpty() }.joinToString(" ")
}
