package org.litote.motis.mastodon.grammar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals

class QueryParserTest {
    private val parser = QueryParser()

    private fun parse(text: String, language: String? = "fr") = parser.parse(text, language)

    private fun journey(vararg routes: Pair<String, String>, time: QueryTime? = null, arriveBy: Boolean = false) =
        BotQuery.Journey(routes.map { (from, to) -> Route(from, to) }, time, arriveBy)

    @Test
    fun `a place alone asks its departures, in any language`() {
        assertEquals(BotQuery.Departures("Gare de Lyon"), parse("Gare de Lyon"))
        assertEquals(BotQuery.Departures("Utrecht Centraal"), parse("Utrecht Centraal", null))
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
        assertEquals(journey("Paris" to "Avignon", time = QueryTime(time = LocalTime.of(8, 30))), parse("Paris.Avignon 8.30", "nl"))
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
}
