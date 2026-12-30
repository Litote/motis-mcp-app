package org.litote.motis.mastodon.grammar

import org.litote.motis.mastodon.BotResponder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QueryParserTest {
    private val parser: QueryParser = QueryParser()

    /** The query of [text], without the cuts of a place alone into a journey (see `a place alone of several words...`). */
    private fun parse(text: String, language: String? = "fr") =
        parser.parse(text, language).let { if (it is BotQuery.Departures) it.copy(journeys = emptyList()) else it }

    private fun cuts(text: String, language: String? = "fr") = (parser.parse(text, language) as BotQuery.Departures).journeys

    private fun journey(vararg routes: Pair<String, String>, time: QueryTime? = null, arriveBy: Boolean = false) =
        BotQuery.Journey(routes.map { [from, to] -> Route(from, to) }, time, arriveBy)

    @Test
    fun `a place alone asks its departures, in any language`() {
        assertEquals(BotQuery.Departures("Gare de Lyon"), parse("Gare de Lyon"))
        assertEquals(BotQuery.Departures("Utrecht Centraal"), parse("Utrecht Centraal", null))
    }

    @Test
    fun `a place alone of several words is perhaps a journey, cut at a space not next to a short word`() {
        assertEquals(listOf(Route("paris", "nantes")), cuts("paris nantes demain"))
        assertEquals(listOf(Route("Paris", "Gare de Lyon Avignon"), Route("Paris Gare de Lyon", "Avignon")), cuts("Paris Gare de Lyon Avignon"))
        assertEquals(emptyList(), cuts("Gare de Lyon"))
        assertEquals(emptyList(), cuts("Le Mans"))
        assertEquals(emptyList(), cuts("Avignon"))
        assertEquals(listOf(Route("Lille", "Paris")), cuts("Lille Paris,A"))
        assertEquals(BotQuery.Departures("paris nantes", time = QueryTime(1), journeys = listOf(Route("paris", "nantes"))), parser.parse("paris nantes demain", "fr"))
        // the words of departures ask a stop
        assertEquals(emptyList(), (parser.parse("départs Paris Nantes", "fr") as BotQuery.Departures).journeys)
        // no space between the words
        assertEquals(emptyList(), cuts("東京大阪", "ja"))
    }

    @Test
    fun `the words of departures and arrivals, before or after the stop`() {
        assertEquals(BotQuery.Departures("Gare de Lyon"), parse("départs Gare de Lyon"))
        assertEquals(BotQuery.Departures("Gare de Lyon"), parse("Prochains départs de Gare de Lyon ?"))
        assertEquals(BotQuery.Departures("Gare de Lyon"), parse("DEPARTS Gare de Lyon"))
        assertEquals(BotQuery.Departures("Gare de Lyon", arrivals = true), parse("Gare de Lyon arrivées"))
        assertEquals(BotQuery.Departures("Berlin Hbf"), parse("Abfahrten ab Berlin Hbf", "de"))
        assertEquals(BotQuery.Departures("Madrid Atocha"), parse("próximas salidas desde Madrid Atocha", "es"))
        assertEquals(
            BotQuery.Departures("King's Cross", time = QueryTime(time = LocalTime.of(18, 30))),
            parse("departures from King's Cross at 6:30pm", "en"),
        )
    }

    @Test
    fun `the short syntax, two places separated by a point, a stop with A or D, in every language`() {
        assertEquals(journey("Paris gare de Lyon" to "Avignon", time = QueryTime(2)), parse("Paris gare de Lyon.Avignon après-demain"))
        // the point of the double space of a phone
        assertEquals(journey("Lille" to "Paris"), parse("Lille. Paris", "en"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true), parse("Avignon TGV,A"))
        assertEquals(BotQuery.Departures("avignon tgv", arrivals = true), parse("avignon tgv, a", "de"))
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV,D"))
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true, time = QueryTime(1, null, LocalTime.of(18, 0))), parse("Avignon TGV demain 18h,A"))
        // a journey arriving by its time
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(18, 0)), arriveBy = true), parse("Paris.Avignon 18h,A"))
        // < before the hour: a journey arriving by that time, with or without a space, in every language
        val arrivingBy = journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(18, 0)), arriveBy = true)
        assertEquals(arrivingBy, parse("Paris.Avignon <18h"))
        assertEquals(arrivingBy, parse("Paris.Avignon < 18h", "ja"))
        assertEquals(arrivingBy, parse("Paris\nAvignon\n<18h"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1, null, LocalTime.of(8, 0)), arriveBy = true), parse("Paris.Avignon demain <8h"))
        assertEquals(journey("Lille" to "Paris", time = QueryTime(time = LocalTime.of(9, 30)), arriveBy = true), parse("from Lille to Paris <9:30", "en"))
        assertEquals(journey("Lille" to "Paris", time = QueryTime(time = LocalTime.of(9, 30)), arriveBy = true), parse("de Lille à Paris <9h30"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(8, 30))), parse("Paris.Avignon 8.30", "nl"))
    }

    @Test
    fun `the time after a semicolon, never a place`() {
        assertEquals(journey("Paris Gare de Lyon" to "Avignon", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("Paris Gare de Lyon.Avignon;demain 8h"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(18, 0)), arriveBy = true), parse("Paris.Avignon;<18h"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(18, 0)), arriveBy = true), parse("Paris.Avignon ; 18h,A"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(8, 30))), parse("Paris.Avignon;8.30", "nl"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(date = LocalDate.of(2026, 12, 24))), parse("Paris.Avignon;2026-12-24"))
        assertEquals(journey("東京" to "大阪", time = QueryTime(1)), parse("東京.大阪；明日", "ja"))
        // the departures and arrivals of a stop at a time to come, read in the language of the words of the time
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true, time = QueryTime(1, null, LocalTime.of(18, 0))), parse("Avignon TGV;demain 18h,A"))
        assertEquals(BotQuery.Departures("Avignon TGV", time = QueryTime(1)), parse("Avignon TGV;demain", "en"))
        assertEquals(
            BotQuery.Departures("Montparnasse", time = QueryTime(1, null, LocalTime.of(8, 0)), line = "4", via = "Gare du Nord"),
            parse("Montparnasse;demain 8h,D 4>Gare du Nord"),
        )
        // the words before it left as written
        assertEquals(BotQuery.Departures("Gare de Demain", time = QueryTime(time = LocalTime.of(8, 0))), parse("Gare de Demain;8h"))
        // not a time: told, not searched as a place
        assertEquals(BotQuery.UnknownTime("lundi 8h"), parse("Paris.Avignon;lundi 8h"))
        assertEquals(BotQuery.UnknownTime("lundi"), parse("Avignon TGV;lundi,A"))
        assertEquals(BotQuery.UnknownTime("lundi"), parse("Montparnasse;lundi,D 4"))
        assertEquals(BotQuery.UnknownTime("lundi"), parse("Paris\nAvignon;lundi"))
        // a date with slashes, in the order of the language, or the other one when only it gives a date
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(monthDay = MonthDay.of(12, 24))), parse("Paris.Avignon;24/12"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(monthDay = MonthDay.of(12, 24))), parse("Paris.Avignon;12/24", "en"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(monthDay = MonthDay.of(4, 3))), parse("Paris.Avignon;03/04"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(monthDay = MonthDay.of(3, 4))), parse("Paris.Avignon;03/04", "hu"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(date = LocalDate.of(2027, 1, 5), time = LocalTime.of(8, 0))), parse("Paris.Avignon;5/1/2027 8h"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(date = LocalDate.of(2027, 1, 5))), parse("Paris.Avignon;05/01/27"))
        assertEquals(BotQuery.Departures("Avignon TGV", time = QueryTime(monthDay = MonthDay.of(12, 24))), parse("Avignon TGV 24/12"))
        assertEquals(BotQuery.Train("8414", "Bordeaux", QueryTime(monthDay = MonthDay.of(12, 24))), parse("/train 8414 Bordeaux 24/12"))
        assertEquals(BotQuery.UnknownTime("31/02"), parse("Paris.Avignon;31/02"))
        // the day of a date without year: this year, or the next one when already past
        val december = LocalDateTime.of(2026, 12, 19, 10, 0)
        assertEquals(LocalDateTime.of(2026, 12, 24, 10, 0), QueryTime(monthDay = MonthDay.of(12, 24)).resolve(december))
        assertEquals(LocalDateTime.of(2027, 1, 5, 8, 0), QueryTime(time = LocalTime.of(8, 0), monthDay = MonthDay.of(1, 5)).resolve(december))
        assertEquals(LocalDateTime.of(2026, 12, 19, 8, 0), QueryTime(time = LocalTime.of(8, 0), monthDay = MonthDay.of(12, 19)).resolve(december))
        // the journey of the help of every language: its day after the semicolon of the language
        Lexicon.ordered(null).forEach { lexicon ->
            val help = lexicon.messages.help
            val example = Regex("""[^\s«“„”‘「]+[.。][^;；؛]+[;；؛][^»”“’」]+""").find(help)?.value ?: error("${lexicon.language}: $help")
            val query = parse(example, lexicon.language)
            assertTrue(query is BotQuery.Journey && query.time?.dayOffset == 1, "${lexicon.language}: $example → $query")
        }
        // nothing after it: the question mark of Greek
        assertEquals(BotQuery.Departures("Αθήνα"), parse("Αθήνα;", "el"))
    }

    @Test
    fun `one item per line, in any order - places, a day or an hour, A or D`() {
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1)), parse("Paris\nAvignon\ndemain"))
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1)), parse("demain\nParis\nAvignon"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true, time = QueryTime(time = LocalTime.of(18, 0))), parse("Avignon TGV\n18h A"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true), parse("Avignon TGV\nA"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true), parse("Avignon TGV\narrivées"))
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV\nmaintenant"))
        assertEquals(
            journey("Paris" to "Avignon", time = QueryTime(1, null, LocalTime.of(18, 0)), arriveBy = true),
            parse("Paris\nAvignon\ndemain 18h A"),
        )
        // the words of the language and the own time of a place line
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1)), parse("de Paris\nà Avignon demain"))
        // a single place keeps the syntax of one line
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1)), parse("Paris.Avignon\ndemain"))
        // more than two places: the first and the last; a line with a letter A that is not alone, a place
        assertEquals(journey("Paris" to "Avignon"), parse("Paris\nLyon\nAvignon"))
        assertEquals(journey("Terminal A" to "Paris"), parse("Terminal A\nParis"))
        // the day in French, the post said English: read in French
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(1)), parse("Paris\nAvignon\ndemain", "en"))
        assertEquals(journey("東京" to "大阪", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("東京\n大阪\n明日 8時", "ja"))
    }

    @Test
    fun `on several lines, the language understanding the most lines, else that of the post`() {
        // a day in French in a post said English: not a destination
        assertEquals(BotQuery.Departures("Avignon", time = QueryTime(1)), parse("Avignon\ndemain", "en"))
        assertEquals(BotQuery.Departures("Avignon TGV", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("Avignon TGV\ndemain 8h", "en"))
        assertEquals(BotQuery.Departures("Avignon TGV", time = QueryTime(1)), parse("Avignon TGV\ntomorrow", "fr"))
        // nothing but places: a journey, whatever the language
        assertEquals(journey("Paris" to "Avignon"), parse("Paris\nAvignon", "de"))
    }

    @Test
    fun `an A or D alone on its line replaces the one of the place`() {
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV,A\nD"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true), parse("Avignon TGV,D\nA"))
    }

    @Test
    fun `now is the current time, removed from the place`() {
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV maintenant"))
        assertEquals(journey("Paris" to "Avignon"), parse("Paris.Avignon now", "en"))
        assertEquals(BotQuery.Departures("Berlin Hbf", arrivals = true), parse("Berlin Hbf jetzt,A", "de"))
        assertEquals(BotQuery.Departures("Москва Курская"), parse("Москва Курская сейчас", "ru"))
        assertEquals(BotQuery.Departures("東京"), parse("東京 いま", "ja"))
    }

    @Test
    fun `the languages of motis-mcp-app, with their words, their hours and their scripts`() {
        val tomorrow8 = QueryTime(1, null, LocalTime.of(8, 0))
        assertEquals(journey("Москва" to "Тверь", time = tomorrow8), parse("Москва.Тверь завтра 8:00", "ru"))
        assertEquals(journey("Kraków" to "Warszawa", time = tomorrow8), parse("z Kraków do Warszawa jutro 8:00", "pl"))
        assertEquals(journey("København" to "Odense", time = QueryTime(1, null, LocalTime.of(8, 30))), parse("København.Odense i morgen kl. 8.30", "da"))
        assertEquals(BotQuery.Departures("Helsinki", time = QueryTime(time = LocalTime.of(17, 0))), parse("lähdöt Helsinki klo 17", "fi"))
        // the capital I of Turkish read as its dotless i
        assertEquals(journey("ANKARA" to "İstanbul", time = tomorrow8), parse("ANKARA.İstanbul YARIN 8:00", "tr"))
        assertEquals(BotQuery.Departures("Söğütlüçeşme", arrivals = true), parse("Söğütlüçeşme VARIŞLAR", "tr"))
        assertEquals(journey("Αθήνα" to "Θεσσαλονίκη", time = tomorrow8), parse("Αθήνα.Θεσσαλονίκη αύριο 8:00", "el"))
        assertEquals(BotQuery.Departures("Αθήνα Λαρίσης", arrivals = true), parse("Αθήνα Λαρίσης,Α", "el"))
        assertEquals(journey("الرباط" to "فاس", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("الرباط.فاس غدا ٨:٠٠", "ar"))
        assertEquals(journey("北京" to "上海", time = QueryTime(1, null, LocalTime.of(8, 30))), parse("从北京到上海明天8点30分", "zh"))
        assertEquals(journey("台北" to "高雄", time = tomorrow8), parse("台北。高雄 明天 8:00", "zh-TW"))
        assertEquals(BotQuery.Departures("北京南", arrivals = true), parse("北京南，A", "zh"))
        assertEquals(journey("東京" to "大阪", time = QueryTime(1, null, LocalTime.of(8, 30))), parse("東京から大阪まで明日8時30分", "ja"))
        assertEquals(BotQuery.Departures("京都"), parse("京都の発車", "ja"))
        assertEquals(journey("서울" to "부산", time = tomorrow8), parse("서울에서 부산까지 내일 8시", "ko"))
        assertEquals(BotQuery.Departures("서울역"), parse("서울역 출발", "ko"))
        assertEquals(journey("Lisboa" to "Porto", time = tomorrow8), parse("de Lisboa para Porto amanhã 8:00", "pt-BR"))
        assertEquals(journey("Oslo S" to "Bergen", time = tomorrow8), parse("Oslo S.Bergen i morgen kl 8", "no"))
    }

    @Test
    fun `the lexicons of every language, and the language of a post`() {
        assertEquals(Lexicon.LANGUAGES, Lexicon.ordered(null).map { it.language })
        assertEquals("zh-Hant", Lexicon.of("zh-TW")?.language)
        assertEquals("zh-Hans", Lexicon.of("zh")?.language)
        assertEquals("zh", Lexicon.of("zh-HK")?.postLanguage)
        assertEquals("nb", Lexicon.of("nn")?.language)
        assertEquals("pt", Lexicon.of("pt_PT")?.language)
        Lexicon.LANGUAGES.forEach { language ->
            val lexicon = Lexicon.of(language)!!
            assertTrue(lexicon.messages.help.contains(",A"), language)
            assertTrue("{stop}" in lexicon.messages.departures && "{stop}" in lexicon.messages.arrivals, language)
            assertTrue("{from}" in lexicon.messages.journey && "{to}" in lexicon.messages.journey, language)
            assertTrue("{place}" in lexicon.messages.notFound && "{place}" in lexicon.messages.ambiguous && "{candidates}" in lexicon.messages.ambiguous, language)
            assertTrue(lexicon.messages.failed.isNotBlank(), language)
        }
    }

    @Test
    fun `the points of abbreviations, and the commas of names, are not the short syntax`() {
        assertEquals(BotQuery.Departures("St. Gallen"), parse("St. Gallen", "de"))
        assertEquals(journey("St. Gallen" to "Zürich", "St" to "Gallen.Zürich"), parse("St. Gallen.Zürich", "de"))
        assertEquals(BotQuery.Departures("Avignon TGV"), parse("Avignon TGV."))
        assertEquals(BotQuery.Departures("Paris, Gare de Lyon"), parse("Paris, Gare de Lyon"))
    }

    @Test
    fun `an arrow is a journey in every language`() {
        assertEquals(journey("Lille" to "Paris"), parse("Lille → Paris"))
        assertEquals(journey("Köln Hbf" to "Bonn"), parse("Köln Hbf -> Bonn", "de"))
        assertEquals(journey("Lille" to "Paris"), parse("de Lille > Paris"))
    }

    @Test
    fun `the words of a journey, every cut tried, the first ones first`() {
        assertEquals(journey("Lille" to "Paris"), parse("de Lille à Paris"))
        assertEquals(journey("Gare de Lyon" to "Lille"), parse("Gare de Lyon à Lille"))
        assertEquals(journey("Aix" to "Port à Binson", "Aix à Port" to "Binson"), parse("Aix à Port à Binson"))
        assertEquals(journey("Amsterdam" to "Utrecht"), parse("van Amsterdam naar Utrecht", "nl"))
        assertEquals(journey("Milano" to "Torino"), parse("da Milano a Torino", "it"))
    }

    @Test
    fun `the hour and the day of a query, with the words before them`() {
        assertEquals(journey("Lille" to "Paris", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("Lille → Paris demain 8h"))
        assertEquals(journey("Lille" to "Paris", time = QueryTime(1, null, LocalTime.of(8, 15))), parse("de Lille à Paris demain à 8h15"))
        assertEquals(
            journey("Lille" to "Paris", time = QueryTime(time = LocalTime.of(9, 0)), arriveBy = true),
            parse("Lille à Paris arrivée avant 9h"),
        )
        assertEquals(journey("Lille" to "Paris", time = QueryTime(2, null, null)), parse("Lille → Paris après-demain"))
        assertEquals(journey("Köln" to "Bonn", time = QueryTime(1, null, LocalTime.of(8, 0))), parse("von Köln nach Bonn morgen um 8 Uhr", "de"))
        assertEquals(
            journey("London" to "Oxford", time = QueryTime(0, null, LocalTime.of(9, 0)), arriveBy = true),
            parse("London to Oxford today arrive by 9am", "en"),
        )
        // "esta mañana" (this morning) is today, not "mañana" (tomorrow)
        assertEquals(journey("Madrid" to "Toledo", time = QueryTime(0, null, LocalTime.of(10, 0))), parse("Madrid → Toledo esta mañana 10:00", "es"))
        assertEquals(
            BotQuery.Departures("Lyon Part-Dieu", time = QueryTime(0, LocalDate.of(2026, 12, 24), LocalTime.of(18, 0))),
            parse("départs Lyon Part-Dieu 2026-12-24 18:00"),
        )
    }

    @Test
    fun `numbers that are not hours stay in the names`() {
        assertEquals(BotQuery.Departures("Paris 13"), parse("Paris 13"))
        assertEquals(BotQuery.Departures("Lyon 25h"), parse("Lyon 25h"))
    }

    @Test
    fun `the words of another language than the one of the status are read`() {
        assertEquals(journey("Lille" to "Paris"), parse("de Lille à Paris", "en"))
        assertEquals(BotQuery.Departures("Gare du Nord"), parse("départs Gare du Nord", "de"))
    }

    @Test
    fun `nothing to read, or a word of help, asks the help`() {
        assertEquals(BotQuery.Help, parse(""))
        assertEquals(BotQuery.Help, parse(" ? "))
        assertEquals(BotQuery.Help, parse("aide"))
        assertEquals(BotQuery.Help, parse("départs"))
        assertEquals(BotQuery.Help, parse("demain 8h"))
    }

    @Test
    fun `the time asked, from the current local time`() {
        val now = LocalDateTime.of(2026, 12, 10, 22, 0)
        assertEquals(LocalDateTime.of(2026, 12, 11, 8, 0), QueryTime(time = LocalTime.of(8, 0)).resolve(now))
        assertEquals(LocalDateTime.of(2026, 12, 10, 21, 30), QueryTime(time = LocalTime.of(21, 30)).resolve(now))
        assertEquals(LocalDateTime.of(2026, 12, 10, 8, 0), QueryTime(0, LocalDate.of(2026, 12, 10), LocalTime.of(8, 0)).resolve(now))
        assertEquals(LocalDateTime.of(2026, 12, 11, 22, 0), QueryTime(dayOffset = 1).resolve(now))
    }

    @Test
    fun `a ,T asks the reply without image, a ,I with it, before or after the other flags, in every script`() {
        val parser = QueryParser()
        assertEquals("Châtelet" to false, parser.imageFlag("Châtelet,T"))
        assertEquals("Châtelet,D" to false, parser.imageFlag("Châtelet,D,T"))
        assertEquals("Châtelet,D" to false, parser.imageFlag("Châtelet ,t ,D"))
        // the final punctuation kept, trimmed by the parser
        assertEquals("Paris.Avignon demain 8h." to false, parser.imageFlag("Paris.Avignon demain 8h, T."))
        assertEquals("Montparnasse,D 4>Gare du Nord" to false, parser.imageFlag("Montparnasse,D 4>Gare du Nord ,T"))
        assertEquals("Москва,D" to false, parser.imageFlag("Москва,D,Т"))
        assertEquals("Paris\nAvignon" to false, parser.imageFlag("Paris\nAvignon,T"))
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse(parser.imageFlag("Montparnasse,D 4>Gare du Nord,T").first))
        assertEquals("Châtelet" to true, parser.imageFlag("Châtelet,I"))
        assertEquals("Châtelet,D" to true, parser.imageFlag("Châtelet,D,i"))
        assertEquals("Paris.Avignon 18h,A" to true, parser.imageFlag("Paris.Avignon 18h,I,A"))
        assertEquals("Київ,D" to true, parser.imageFlag("Київ,D,І"))
        // both: the text wins
        assertEquals("Châtelet" to false, parser.imageFlag("Châtelet,I,T"))
        // the flag of the kind and the one of the image after a single comma, in any order
        assertEquals("Montparnasse,D 4>Gare du Nord" to true, parser.imageFlag("Montparnasse,ID 4>Gare du Nord"))
        assertEquals("Montparnasse,D 4" to true, parser.imageFlag("Montparnasse,DI 4"))
        assertEquals("Montparnasse,d>Gare du Nord" to false, parser.imageFlag("Montparnasse,dt>Gare du Nord"))
        assertEquals("Avignon TGV,A" to false, parser.imageFlag("Avignon TGV,AT"))
        assertEquals("Paris.Avignon.18h,A." to true, parser.imageFlag("Paris.Avignon.18h,AI."))
        assertEquals("Москва,D" to false, parser.imageFlag("Москва,DТ"))
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse(parser.imageFlag("Montparnasse,ID 4>Gare du Nord").first))
        // a name after a comma
        listOf("Paris,Ida", "London, at 8am", "Lille,AD", "Lille,TI", "Lille, Tours", "Paris, T2", "Lille,TGV", "Lyon, Info", "Paris, I2").forEach { assertEquals(it to null, parser.imageFlag(it)) }
    }

    @Test
    fun `texte and image are the commands of the images of the account, in every language`() {
        listOf("/texte", "/text", "/Texte !").forEach { assertEquals(BotQuery.Images(on = false), parse(it, "ja"), it) }
        listOf("/image", "/images").forEach { assertEquals(BotQuery.Images(on = true), parse(it), it) }
    }

    @Test
    fun `the sentences of a line and a direction of the help are departures, in every language`() {
        val examples =
            listOf(
                Triple("ar", "الرباط المدينة خط 1 باتجاه فاس", BotQuery.Departures("الرباط المدينة", line = "1", via = "فاس")),
                Triple("cs", "Praha hlavní nádraží linka 1 směr Brno", BotQuery.Departures("Praha hlavní nádraží", line = "1", via = "Brno")),
                Triple("da", "København H linje 5 retning Odense", BotQuery.Departures("København H", line = "5", via = "Odense")),
                Triple("de", "Köln Hbf Linie 16 Richtung Bonn", BotQuery.Departures("Köln Hbf", line = "16", via = "Bonn")),
                Triple("el", "Αθήνα γραμμή 1 κατεύθυνση Θεσσαλονίκη", BotQuery.Departures("Αθήνα", line = "1", via = "Θεσσαλονίκη")),
                Triple("en", "Montparnasse line 4 direction Gare du Nord", BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord")),
                Triple("es", "Madrid Atocha línea C3 dirección Toledo", BotQuery.Departures("Madrid Atocha", line = "C3", via = "Toledo")),
                Triple("fi", "Helsinki linja 1 suunta Tampere", BotQuery.Departures("Helsinki", line = "1", via = "Tampere")),
                Triple("fr", "Montparnasse ligne 4 direction Gare du Nord", BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord")),
                Triple("hu", "Budapest-Nyugati vonal 1 irány Debrecen", BotQuery.Departures("Budapest-Nyugati", line = "1", via = "Debrecen")),
                Triple("it", "Milano Centrale linea 2 direzione Torino", BotQuery.Departures("Milano Centrale", line = "2", via = "Torino")),
                Triple("nb", "Oslo S linje 5 retning Bergen", BotQuery.Departures("Oslo S", line = "5", via = "Bergen")),
                Triple("nl", "Utrecht lijn 1 richting Amsterdam", BotQuery.Departures("Utrecht", line = "1", via = "Amsterdam")),
                Triple("pl", "Kraków Główny linia 1 kierunek Warszawa", BotQuery.Departures("Kraków Główny", line = "1", via = "Warszawa")),
                Triple("pt", "Lisboa Oriente linha 1 direção Porto", BotQuery.Departures("Lisboa Oriente", line = "1", via = "Porto")),
                Triple("ro", "București Nord linia 1 direcția Brașov", BotQuery.Departures("București Nord", line = "1", via = "Brașov")),
                Triple("ru", "Москва Курская линия 1 направление Тверь", BotQuery.Departures("Москва Курская", line = "1", via = "Тверь")),
                Triple("sv", "Stockholm C linje 1 riktning Uppsala", BotQuery.Departures("Stockholm C", line = "1", via = "Uppsala")),
                Triple("uk", "Київ-Пасажирський лінія 1 напрямок Львів", BotQuery.Departures("Київ-Пасажирський", line = "1", via = "Львів")),
                Triple("zh", "北京南 线路 1 开往 上海", BotQuery.Departures("北京南", line = "1", via = "上海")),
                Triple("zh-TW", "台北 線路 1 開往 高雄", BotQuery.Departures("台北", line = "1", via = "高雄")),
            )
        examples.forEach { [language, text, query] ->
            assertEquals(query, parse(text, language), language)
            val help = Lexicon.of(language)!!.messages.help
            assertTrue(text in help, "$language: $help")
            // with the link of the page telling all the requests, after it
            assertTrue(help.length + 1 + BotResponder.LINK_LENGTH <= BotResponder.MAX_TEXT, "$language: ${help.length}")
        }
    }

    @Test
    fun `a line and a place of destination after the flag of the short syntax, in every language`() {
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("Châtelet,D 14>Saint-Lazare"))
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("Châtelet,D 14 > Saint-Lazare", "ja"))
        assertEquals(BotQuery.Departures("Châtelet", line = "RER A"), parse("Châtelet,D RER A"))
        // the example of the help
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse("Montparnasse,D 4>Gare du Nord"))
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse("départs Montparnasse ligne 4 vers Gare du Nord"))
        // the words of the language after the flag
        assertEquals(BotQuery.Departures("Montparnasse", via = "Gare du Nord"), parse("Montparnasse,D vers Gare du Nord"))
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse("Montparnasse,D 4 vers Gare du Nord"))
        assertEquals(BotQuery.Departures("Montparnasse", line = "4", via = "Gare du Nord"), parse("Montparnasse,D ligne 4 direction Gare du Nord"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true, via = "Paris"), parse("Avignon TGV,A direction Paris"))
        // a word of a journey with ",D" at the end: departures; with ",A", a journey arriving by its time
        assertEquals(BotQuery.Departures("Montparnasse", via = "Gare du Nord"), parse("Montparnasse vers Gare du Nord,D"))
        assertEquals(journey("Montparnasse" to "Gare du Nord"), parse("Montparnasse vers Gare du Nord"))
        assertEquals(journey("Lille" to "Paris", time = QueryTime(time = LocalTime.of(18, 0)), arriveBy = true), parse("Lille vers Paris 18h,A"))
        assertEquals(BotQuery.Departures("Avignon TGV", via = "Lyon"), parse("Avignon TGV,D>Lyon", "en"))
        assertEquals(BotQuery.Departures("Avignon TGV", arrivals = true, via = "Paris"), parse("Avignon TGV,A→Paris"))
        // the time before the flag, or after the filters
        val tomorrow8 = QueryTime(1, null, LocalTime.of(8, 0))
        assertEquals(BotQuery.Departures("Châtelet", time = tomorrow8, line = "14"), parse("Châtelet demain 8h,D 14"))
        assertEquals(BotQuery.Departures("Châtelet", time = tomorrow8, line = "14", via = "Saint-Lazare"), parse("Châtelet,D 14>Saint-Lazare demain 8h"))
        // the comma of a sentence, not a flag
        assertEquals(journey("Lille" to "Paris"), parse("de Lille, à Paris"))
        // a journey with an arrow, without flag
        assertEquals(journey("Paris" to "Lyon"), parse("Paris>Lyon"))
        assertEquals(BotQuery.Departures("Paris, Gare de Lyon"), parse("Paris, Gare de Lyon"))
    }

    @Test
    fun `a line and a place of destination on their own lines`() {
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("Châtelet\nligne 14\nvers Saint-Lazare"))
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("ligne 14\nChâtelet\n> Saint-Lazare"))
        assertEquals(
            BotQuery.Departures("Châtelet", time = QueryTime(1, null, LocalTime.of(8, 0)), via = "Saint-Lazare"),
            parse("Châtelet\ndirection Saint-Lazare\ndemain 8h"),
        )
        assertEquals(BotQuery.Departures("Hauptbahnhof", line = "S5", via = "Spandau"), parse("Hauptbahnhof\nLinie S5\nRichtung Spandau", "de"))
        assertEquals(BotQuery.Departures("Lyon", arrivals = true, via = "Paris"), parse("Lyon\nA\nvers Paris"))
        // "vers" also gives a journey: one without a line, A or D
        assertEquals(journey("Lille" to "Paris"), parse("Lille\nvers Paris"))
        assertEquals(BotQuery.Departures("Lille", via = "Paris"), parse("Lille\nD\nvers Paris"))
        assertEquals(BotQuery.Departures("Châtelet", line = "14"), parse("Châtelet,D 14\nmaintenant"))
    }

    @Test
    fun `a line and a place of destination in a sentence`() {
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("départs Châtelet ligne 14 vers Saint-Lazare"))
        assertEquals(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), parse("Châtelet ligne 14 vers Saint-Lazare"))
        assertEquals(BotQuery.Departures("Châtelet", via = "Saint-Lazare"), parse("Châtelet direction Saint-Lazare"))
        assertEquals(BotQuery.Departures("King's Cross", line = "Northern", via = "Camden Town"), parse("departures King's Cross line Northern to Camden Town", "en"))
        assertEquals(
            BotQuery.Departures("Berlin Hbf", time = QueryTime(time = LocalTime.of(18, 0)), via = "Hamburg"),
            parse("Abfahrten Berlin Hbf nach Hamburg um 18 Uhr", "de"),
        )
        // "vers 8h": an hour, not a destination
        assertEquals(BotQuery.Departures("Châtelet", time = QueryTime(time = LocalTime.of(8, 0))), parse("départs Châtelet vers 8h"))
        // without a word of departures nor a line, "vers" gives a journey
        assertEquals(journey("Lille" to "Paris"), parse("Lille vers Paris"))
    }

    @Test
    fun `the command train asks the stops of a train by its number at a station, in any language`() {
        assertEquals(BotQuery.Train("8414", "Bordeaux"), parse("/train 8414 Bordeaux"))
        assertEquals(BotQuery.Train("8414", "Bordeaux Saint-Jean", QueryTime(1, null, LocalTime.of(17, 0))), parse("/train 8414 Bordeaux Saint-Jean demain 17h"))
        assertEquals(BotQuery.Train("ICE597", "Köln Hbf", QueryTime(1)), parse("/Train ICE597 Köln Hbf morgen", "de"))
        // on several lines, the time in another language than the one of the status
        assertEquals(BotQuery.Train("8414", "Bordeaux", QueryTime(1)), parse("/train 8414\nBordeaux\ndemain", "en"))
        // a RER by its mission code, in capitals: a word of the station otherwise
        assertEquals(BotQuery.Train("JILL", "Gare d'Austerlitz"), parse("/train JILL Gare d'Austerlitz"))
        assertEquals(BotQuery.Help, parse("/train jill Austerlitz"))
        // without station: the bot tells how to ask; without number: its help
        assertEquals(BotQuery.Train("8414", null), parse("/train 8414"))
        assertEquals(BotQuery.Help, parse("/train"))
        assertEquals(BotQuery.Help, parse("/train Bordeaux"))
        // not the command: a place
        assertEquals(BotQuery.Departures("trainville"), parse("trainville"))
    }

    @Test
    fun `the commands of the alerts, the same in every language`() {
        assertEquals(BotQuery.Follow("8414", null, "Bordeaux"), parse("/suivre 8414 Bordeaux"))
        assertEquals(BotQuery.Follow("8414", "Paris", "Bordeaux", QueryTime(1)), parse("/follow 8414 Paris.Bordeaux;demain", "en"))
        assertEquals(BotQuery.Follow("8414", "Paris", "Bordeaux Saint-Jean"), parse("/Suivre 8414 Paris → Bordeaux Saint-Jean"))
        // the point of an abbreviation: one station
        assertEquals(BotQuery.Follow("ICE597", null, "St. Gallen", QueryTime(1)), parse("/suivre ICE597 St. Gallen morgen", "de"))
        assertEquals(BotQuery.Follow("8414", null, null), parse("/suivre 8414"))
        assertEquals(BotQuery.Follow(null, null, null), parse("/suivre Bordeaux"))
        assertEquals(BotQuery.UnknownTime("lundi"), parse("/suivre 8414 Bordeaux;lundi"))
        assertEquals(BotQuery.Alerts, parse("/alertes"))
        assertEquals(BotQuery.Alerts, parse("/alerts", "de"))
        assertEquals(BotQuery.Stop(2), parse("/stop 2"))
        assertEquals(BotQuery.Stop(null), parse("/stop"))
        // not a number: not all the alerts stopped
        assertEquals(BotQuery.Stop(0), parse("/stop Bordeaux"))
    }

    @Test
    fun `a request answered each day, its hour first`() {
        val eight = LocalTime.of(8, 0)
        assertEquals(BotQuery.Recurring(eight, false, "Montparnasse,D 4"), parse("/alerte 8h Montparnasse,D 4"))
        assertEquals(BotQuery.Recurring(LocalTime.of(8, 30), true, "Paris.Avignon"), parse("/alerte 8h30 7/7 Paris.Avignon"))
        assertEquals(BotQuery.Recurring(eight, true, "Paris\nAvignon"), parse("/alerte 7/7 8h\nParis\nAvignon"))
        assertEquals(BotQuery.Recurring(LocalTime.of(20, 30), false, "London"), parse("/alert 8:30 pm London", "en"))
        assertEquals(BotQuery.Recurring(eight, false, "Berlin Hbf"), parse("/alert 8 Uhr Berlin Hbf", "de"))
        // the minutes written apart
        listOf("/alerte 8 h 30 Paris.Avignon", "/alerte 8h 30 Paris.Avignon", "/alerte 8 heures 30 Paris.Avignon").forEach {
            assertEquals(BotQuery.Recurring(LocalTime.of(8, 30), false, "Paris.Avignon"), parse(it), it)
        }
        assertEquals(BotQuery.Recurring(LocalTime.of(8, 30), false, "Berlin Hbf"), parse("/alert 8 Uhr 30 Berlin Hbf", "de"))
        assertEquals(BotQuery.Recurring(LocalTime.of(8, 30), false, "東京"), parse("/alert 8時 30分 東京", "ja"))
        assertEquals(LocalTime.of(18, 30), (parse("Paris.Avignon;18 heures 30") as BotQuery.Journey).time?.time)
        // a town whose name is "now", or "today", in another language
        assertEquals(BotQuery.Recurring(eight, false, "Most"), parse("/alert 8:00 Most", "en"))
        assertEquals(BotQuery.Recurring(eight, false, "Most hl.n."), parse("/alert 8:00 Most hl.n.", "cs"))
        assertEquals(BotQuery.Recurring(eight, false, "Nu 4"), parse("/alerte 8h Nu 4"))
        assertEquals(BotQuery.Recurring(eight, false, "Berlin Hbf"), parse("/alert 8:00 Uhr Berlin Hbf", "de"))
        // a station starting by a number
        assertEquals(BotQuery.Recurring(eight, false, "4 Septembre"), parse("/alerte 8h 4 Septembre"))
        assertEquals(BotQuery.Recurring(null, false, null), parse("/alerte Montparnasse"))
        assertEquals(BotQuery.Recurring(null, false, null), parse("/alerte demain 8h Montparnasse"))
        assertEquals(BotQuery.Recurring(eight, false, null), parse("/alerte 8h"))
        assertEquals(BotQuery.Alerts, parse("/alertes"))
    }

    @Test
    fun `the texts of the alerts are in every language, their examples read by the bot`() {
        Lexicon.LANGUAGES.forEach { language ->
            val alerts = assertNotNull(Lexicon.of(language)!!.messages.alerts, language)
            // each example ends its line
            fun examples(text: String) = text.lines().map { parse(it.substring(it.indexOf('/')), language) }
            assertEquals(
                listOf(BotQuery.Follow("8414", null, "Bordeaux"), BotQuery.Follow("8414", "Paris", "Bordeaux", QueryTime(1))),
                examples(alerts.followUsage),
                language,
            )
            val eight = LocalTime.of(8, 0)
            assertEquals(
                listOf(BotQuery.Recurring(eight, false, "Montparnasse,D 4"), BotQuery.Recurring(eight, true, "Paris.Avignon")),
                examples(alerts.recurringUsage),
                language,
            )
            assertEquals(listOf(BotQuery.Follow("8414", null, "Bordeaux")), examples(alerts.none), language)
            listOf(alerts.followed, alerts.late, alerts.lateDeparture, alerts.onTime, alerts.arriving, alerts.arrivingScheduled).forEach { text ->
                assertTrue("{train}" in text && "{stop}" in text && "{time}" in text, "$language: $text")
            }
            assertTrue("{stops}" in alerts.notServed && "{number}" in alerts.stopped && "{max}" in alerts.tooMany, language)
        }
    }
}
