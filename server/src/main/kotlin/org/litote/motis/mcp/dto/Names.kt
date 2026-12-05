package org.litote.motis.mcp.dto

private val WORD = Regex("""\p{L}+""")

private const val VOWELS = "AEIOUYÀÂÄÁÉÈÊËÍÌÎÏÓÒÔÖÚÙÛÜŸ"

/** Small words of the place names, in lowercase but at the start: "Paris Gare de Lyon", "Saint-Germain-en-Laye". */
private val SMALL_WORDS =
    setOf(
        "de", "du", "des", "la", "le", "les", "et", "en", "sur", "sous", "au", "aux", "lès", "lez",
        "di", "del", "della", "dei", "degli", "da", "al", "am", "im", "an", "der", "bei",
    )

/** Abbreviations without vowel that are not acronyms. */
private val ABBREVIATIONS = setOf("ST", "MT")

/** Spanish prefix of the stops of the Spain-France high-speed feed: "Estación de tren Valence", "Estación de tren NIMES". */
private val SPANISH_STATION_PREFIX = Regex("""^Estaci[oó]n de tren\s+""", RegexOption.IGNORE_CASE)

/**
 * Name of a stop or of a destination as displayed: some feeds write them in capitals ("LYON PERRACHE" of Trenitalia),
 * the others in mixed case ("Lyon Perrache"). A name in capitals gets the mixed case, except its acronyms (words without
 * vowel: "TGV", "CDG"); a name already in mixed case is kept as is. The Spanish prefix "Estación de tren" of the AVE feed is dropped ("Valence", not
 * "Estación de tren Valence").
 */
fun displayName(rawName: String): String {
    val name = rawName.replace(SPANISH_STATION_PREFIX, "").ifBlank { rawName }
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
private val MISSION_CODE = Regex("""\p{Lu}{4}""")

/**
 * [headsign] of a trip going to [tripTo] as displayed: a mission code ("JUJU", not a word of the name of the terminus
 * "Juvisy", unlike the "ROMA" of "ROMA TERMINI") kept in capitals, as on the screens of the stations; else as
 * [displayName].
 */
fun displayHeadsign(headsign: String, tripTo: String?): String {
    val code = headsign.trim()
    val terminusWords = WORD.findAll(tripTo.orEmpty()).map { it.value.uppercase() }.toSet()
    return if (MISSION_CODE.matches(code) && code !in terminusWords) code else displayName(headsign)
}

/** Names of the services of the Shinkansen, in hiragana in the Japanese feed: "のぞみ340号" is the Nozomi 340. */
private val SHINKANSEN_SERVICES =
    mapOf(
        "のぞみ" to "Nozomi", "ひかり" to "Hikari", "こだま" to "Kodama", "みずほ" to "Mizuho", "さくら" to "Sakura",
        "つばめ" to "Tsubame", "はやぶさ" to "Hayabusa", "はやて" to "Hayate", "やまびこ" to "Yamabiko", "なすの" to "Nasuno",
        "こまち" to "Komachi", "つばさ" to "Tsubasa", "とき" to "Toki", "たにがわ" to "Tanigawa", "かがやき" to "Kagayaki",
        "はくたか" to "Hakutaka", "あさま" to "Asama", "つるぎ" to "Tsurugi", "かもめ" to "Kamome",
    )

/** A Shinkansen service and its number, "号" meaning "number": "のぞみ340号". */
private val SHINKANSEN_TRAIN = Regex("""^(${SHINKANSEN_SERVICES.keys.joinToString("|")})\s*(\d*)\s*号?$""")

/** [name] of a line with the service of a Shinkansen in Latin letters ("のぞみ340号" -> "Nozomi 340"), else as is. */
fun romanizedServiceName(name: String): String {
    val match = SHINKANSEN_TRAIN.matchEntire(name.trim()) ?: return name
    val (service, number) = match.destructured
    return listOf(SHINKANSEN_SERVICES.getValue(service), number).filter { it.isNotEmpty() }.joinToString(" ")
}
