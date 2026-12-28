package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals

class StationLinesTest {
    private fun at(hhmm: String) = "2026-10-16T$hhmm:00Z"

    private fun st(tripId: String, hhmm: String, mode: String, line: String, agency: String = "RER", number: String? = null) =
        StopTimeDto(at(hhmm), at(hhmm), false, false, mode, line, "Juvisy", agency = agency, tripId = tripId, trainNumber = number)

    private fun page(vararg stopTimes: StopTimeDto, previous: String = "EARLIER|1", next: String = "LATER|1") =
        DeparturesResult(
            stop = PlaceDto("Gare de Lyon", 48.8, 2.3, "IDFM:73626"),
            arriveBy = false,
            stopTimes = stopTimes.toList(),
            nextPageCursor = next,
            previousPageCursor = previous,
        )

    @Test
    fun `lists the lines of the station once, the trains by brand`() {
        val trains = page(st("tgv1", "17:30", "HIGHSPEED_RAIL", "TGV INOUI 6603", "SNCF"), st("tgv2", "17:35", "HIGHSPEED_RAIL", "TGV INOUI 6605", "SNCF"))
        val rer = page(st("a1", "17:31", "REGIONAL_RAIL", "A"), st("d1", "17:32", "REGIONAL_RAIL", "D"), st("a2", "17:33", "REGIONAL_RAIL", "A"))

        assertEquals(
            listOf(
                StationLineDto("HIGHSPEED_RAIL", "TGV INOUI", "SNCF"),
                StationLineDto("REGIONAL_RAIL", "A", "RER"),
                StationLineDto("REGIONAL_RAIL", "D", "RER"),
            ),
            stationLines(listOf(trains, page(), rer)),
        )
    }

    @Test
    fun `a train named by an internal id in the national feed of Japan is left out when the city has it`() {
        fun train(feed: String, line: String, vararg stops: Pair<String, String>) =
            st("20261228_10:00_$feed", "17:30", "REGIONAL_RAIL", line, "JR").copy(stops = stops.map { [name, hhmm] -> StopCallDto(name, at(hhmm), at(hhmm)) })
        val yamanote = train("jp-tokyo-rail_JR-East.Yamanote.901G", "JY", "Shinagawa" to "17:43", "Ōsaki" to "17:46", "Gotanda" to "17:48")
        // beside it until Shinagawa
        val keihinTohoku = train("jp-tokyo-rail_JR-East.KeihinTohokuNegishi.973C", "JK", "Shinagawa" to "17:43", "Ōimachi" to "17:46")
        val national = train("jp-japan-rail_727501", "727501", "Shinagawa" to "17:43", "Osaki" to "17:46")

        fun lines(vararg trains: StopTimeDto) = page(*trains).distinctTrains().stopTimes.map { it.line }
        assertEquals(listOf("JY", "JK"), lines(national, yamanote, keihinTohoku))
        // another train at the same minute is not it, nor the same stops at other minutes
        assertEquals(listOf("727501", "JK"), lines(national, keihinTohoku))
        val nextOne = train("jp-tokyo-rail_JR-East.Yamanote.903G", "JY", "Shinagawa" to "17:47", "Ōsaki" to "17:50")
        assertEquals(listOf("727501", "JY"), lines(national, nextOne))
        // stops not known
        assertEquals(listOf("727501", "JY"), lines(national.copy(stops = null), yamanote))
        // in Japanese, with the prefecture in one of the feeds
        assertEquals(
            listOf("JY"),
            lines(
                train("jp-japan-rail_735741", "735741", "神田(東京都)" to "17:32", "大崎" to "17:46"),
                train("jp-tokyo-rail_JR-East.Yamanote.916G", "JY", "神田" to "17:32", "大崎" to "17:46"),
            ),
        )
        // a TER named by its number
        assertEquals(listOf("JY", "847459"), lines(yamanote, st("20261228_10:00_fr-sncf_1", "17:30", "REGIONAL_RAIL", "847459", "SNCF")))
    }

    @Test
    fun `filters the lines and keeps a train of two feeds once`() {
        val result =
            page(
                st("d1", "17:32", "REGIONAL_RAIL", "D", number = "ZUMO83"),
                st("sncf-d1", "17:32", "REGIONAL_RAIL", "D", "SNCF", number = "ZUMO83"),
                st("a1", "17:31", "REGIONAL_RAIL", "A"),
                st("ter", "17:40", "REGIONAL_RAIL", "TER 891001", "SNCF"),
            )

        assertEquals(listOf("d1", "sncf-d1"), result.onLines(setOf("D")).stopTimes.map { it.tripId })
        assertEquals(listOf("a1", "d1", "ter"), result.distinctTrains().stopTimes.map { it.tripId })
        assertEquals(listOf("ter"), result.onLines(setOf("TER")).stopTimes.map { it.tripId })
    }

    @Test
    fun `a train of two feeds kept once has the alerts of both`() {
        val strike = AlertDto(header = "Mouvement social")
        val works = AlertDto(header = "Travaux")
        val result =
            page(
                st("d1", "17:32", "REGIONAL_RAIL", "D", number = "ZUMO83").copy(pendingAlerts = listOf(works)),
                st("de", "17:40", "REGIONAL_RAIL", "RS4 (87406)", "SWEG", number = "87406"),
                st("sncf-d1", "17:32", "REGIONAL_RAIL", "D", "SNCF", number = "ZUMO83").copy(pendingAlerts = listOf(works, strike)),
                st("sncf-de", "17:40", "REGIONAL_RAIL", "TER 87406", "SNCF", number = "87406").copy(pendingAlerts = listOf(strike)),
            )

        assertEquals(listOf(listOf(works, strike), listOf(strike)), result.distinctTrains().stopTimes.map { it.pendingAlerts })
    }

    @Test
    fun `keeps a train without number once when another feed numbers it`() {
        val result =
            page(
                st("fr", "06:12", "LONG_DISTANCE", "FR", "Trenitalia"),
                st("it", "06:12", "HIGHSPEED_RAIL", "FR 6147", "TRENITALIA", number = "6147"),
                st("bus", "06:12", "BUS", "24", "TRENITALIA"),
                st("other", "06:13", "LONG_DISTANCE", "FR", "Trenitalia"),
            )

        assertEquals(listOf("it", "bus", "other"), result.distinctTrains().stopTimes.map { it.tripId })
    }

    @Test
    fun `keeps the numbered train with the real time of its twin without number`() {
        val result =
            page(
                st("it", "07:32", "HIGHSPEED_RAIL", "FR 9241", "TRENITALIA", number = "9241"),
                st("fr", "07:32", "LONG_DISTANCE", "FR", "Trenitalia").copy(time = at("07:37"), realTime = true, track = "K"),
                st("ter", "07:35", "REGIONAL_RAIL", "TER 891001", "SNCF"),
            )

        val kept = result.distinctTrains().stopTimes
        assertEquals(listOf("ter", "it"), kept.map { it.tripId })
        assertEquals(
            StopTimeDto(
                at("07:37"), at("07:32"), true, false, "HIGHSPEED_RAIL", "FR 9241", "Juvisy", track = "K", agency = "TRENITALIA",
                tripId = "it", trainNumber = "9241", realTimeTripId = "fr",
            ),
            kept[1],
        )
    }

    @Test
    fun `gives the next stops the real time of the twin, matched by scheduled time, the delay kept where it lacks one`() {
        fun stop(name: String, scheduled: String, time: String = scheduled) = StopCallDto(name, at(time), at(scheduled))
        val italian =
            st("it", "16:23", "HIGHSPEED_RAIL", "FR 9249", "TRENITALIA", number = "9249")
                .copy(stops = listOf(stop("Chambery", "17:42"), stop("Modane", "19:00"), stop("Milano Centrale", "21:07")))
        val french =
            st("fr", "16:23", "LONG_DISTANCE", "FR", "Trenitalia").copy(
                time = at("16:30"),
                realTime = true,
                stops = listOf(stop("St-Cassin", "17:28", "17:35"), stop("Chambéry", "17:42", "17:50"), stop("Milano", "21:07", "21:20")),
            )

        val kept = page(italian, french).distinctTrains().stopTimes.single()

        assertEquals(listOf(at("17:50"), at("19:08"), at("21:20")), kept.stops?.map { it.time })
        assertEquals(listOf("Chambery", "Modane", "Milano Centrale"), kept.stops?.map { it.name })
    }

    @Test
    fun `keeps once a train numbered with its category in one feed, the twin with the most stops and its track`() {
        // the ICE 225 of Amsterdam Centraal: to Arnhem without track in the German feed, to Munich in the Dutch one
        fun stops(vararg names: String) = names.map { StopCallDto(it, at("08:00")) }
        val result =
            page(
                st("delfi", "07:31", "HIGHSPEED_RAIL", "ICE 225", "Nederlandse Spoorwegen", number = "ICE 225")
                    .copy(stops = stops("Utrecht Centraal", "Arnhem Centraal")),
                st("openov", "07:31", "HIGHSPEED_RAIL", "ICE 225", "NS International", number = "225")
                    .copy(track = "5", stops = stops("Utrecht Centraal", "Arnhem Centraal", "Duisburg Hbf", "Munich Hbf")),
                st("ic", "07:31", "REGIONAL_RAIL", "IC19", "NS", number = "1927"),
            )

        assertEquals(listOf("openov", "ic"), result.distinctTrains().stopTimes.map { it.tripId })
    }

    @Test
    fun `keeps the metros of the same minute whose number is the name of their operator`() {
        // the feed of Île-de-France has "RATP" as the number of all the metros and trams of the RATP
        val result =
            page(
                st("m1-west", "17:00", "SUBWAY", "1", "RATP", number = "RATP"),
                st("m1-east", "17:00", "SUBWAY", "1", "RATP", number = "RATP"),
                st("m14", "17:00", "SUBWAY", "14", "RATP", number = "RATP"),
                st("t3a", "17:00", "TRAM", "T3a", "RATP", number = "RATP"),
                // still one train in two feeds
                st("d1", "17:00", "REGIONAL_RAIL", "D", number = "ZUMO83"),
                st("sncf-d1", "17:00", "REGIONAL_RAIL", "D", "SNCF", number = "ZUMO83"),
            )

        assertEquals(listOf("m1-west", "m1-east", "m14", "t3a", "d1"), result.distinctTrains().stopTimes.map { it.tripId })
    }

    @Test
    fun `compares the train numbers without their category`() {
        assertEquals("225", bareTrainNumber("ICE 225"))
        assertEquals("15540", bareTrainNumber("RB51 (15540)"))
        assertEquals("ZUMO83", bareTrainNumber("ZUMO83"))
        assertEquals("6607", bareTrainNumber("6607"))
        assertEquals("147238-147239", bareTrainNumber("147238-147239"))
    }

    @Test
    fun `compares the train numbers as every feed writes them`() {
        assertEquals("87410", plainTrainNumber("087410"))
        assertEquals("3710", plainTrainNumber("RE7 (03710)"))
        assertEquals("407", plainTrainNumber("407 Chopin"))
        assertEquals("59", plainTrainNumber("59 Galicja (Px51)"))
        assertEquals("ZUMO83", plainTrainNumber("ZUMO83"))
        assertEquals("0", plainTrainNumber("0"))
    }

    /** The train of [feed], with one next stop. */
    private fun fed(feed: String, hhmm: String, line: String, number: String?, stop: String, stopAt: String) =
        st("20261016_${hhmm}_${feed}_1", hhmm, "HIGHSPEED_RAIL", line, feed, number).copy(stops = listOf(StopCallDto(stop, at(stopAt), at(stopAt))))

    private fun feedsOf(vararg trains: StopTimeDto) = page(*trains).distinctTrains().stopTimes.map { it.agency }

    @Test
    fun `keeps once a train whose number has zeros before it or a name after it`() {
        val sncf = fed("fr-sncf", "08:04", "TER 87410", "87410", "Offenburg", "08:30")
        assertEquals(listOf("fr-sncf"), feedsOf(sncf, fed("de-DELFI", "08:04", "RS4", "087410", "Offenburg", "08:30")))
        val obb = fed("at-OBB", "08:33", "IC 407", "IC 407", "München Hauptbahnhof", "10:20")
        assertEquals(listOf("at-OBB"), feedsOf(obb, fed("pl-PKP", "08:33", "IC 407 Chopin", "407 Chopin", "München Hbf", "10:20")))
        // the two parts of a train have their own numbers
        assertEquals(2, feedsOf(obb, fed("pl-PKP", "08:33", "IC 417 Carpatia", "417 Carpatia", "München Hbf", "10:20")).size)
    }

    @Test
    fun `keeps the best named one of two twins, with the real time of the other`() {
        val german = fed("de-DELFI", "02:55", "62N", "000236", "Stuttgart Hbf", "08:00").copy(time = at("03:05"), realTime = true)
        val austrian = fed("at-OBB", "02:55", "NJ 236", "NJ 236", "Stuttgart Hauptbahnhof", "08:00")

        val kept = page(german, austrian).distinctTrains().stopTimes.single()

        assertEquals(listOf("NJ 236", at("03:05")), listOf(kept.line, kept.time))
    }

    @Test
    fun `keeps two trains of one number`() {
        // the RE4 and the S3 of Berlin Hbf, in two feeds
        val regional = fed("de-DELFI", "23:06", "RE4 (3165)", "003165", "S Südkreuz Bhf (Berlin)", "23:15")
        val urban = fed("de-VBB", "23:06", "S3", "3165", "S Ostkreuz Bhf (Berlin)", "23:18")

        assertEquals(2, feedsOf(regional, urban).size, "other stops")
        assertEquals(2, feedsOf(regional, urban.copy(mode = "SUBURBAN", stops = regional.stops)).size, "a S-Bahn")
    }

    @Test
    fun `keeps once a train the feeds do not give at the same minute`() {
        // the Ouigo 65 of Paris Gare du Nord
        val sncb = fed("be-sncb", "12:06", "OTC", "65", "Bruxelles-Midi", "15:40")
        val sncf = fed("fr-sncf", "12:15", "OUIGO", "65", "Bruxelles Midi", "15:44")

        assertEquals(listOf("be-sncb"), feedsOf(sncb, sncf), "the first to leave")
        assertEquals(listOf("fr-sncf"), feedsOf(sncb, sncf.copy(time = at("12:31"), realTime = true)), "the one with real time")
        assertEquals(listOf("be-sncb", "fr-sncf"), feedsOf(sncb, fed("fr-sncf", "12:17", "OUIGO", "65", "Bruxelles Midi", "15:44")), "too late")
        assertEquals(listOf("be-sncb", "fr-sncf"), feedsOf(sncb, fed("fr-sncf", "12:15", "OUIGO", "65", "Amiens", "13:20")), "elsewhere")
        assertEquals(listOf("be-sncb", "be-sncb"), feedsOf(sncb, fed("be-sncb", "12:15", "OTC", "65", "Bruxelles-Midi", "15:44")), "one feed")
        assertEquals(listOf("be-sncb", "fr-sncf"), feedsOf(sncb, fed("fr-sncf", "12:15", "OUIGO", "67", "Bruxelles Midi", "15:44")), "another number")
    }

    @Test
    fun `keeps once a train whose number is the line of a feed`() {
        val danish = fed("dk-rejseplanen", "09:57", "1040", "1040", "Kalmar C", "13:20")
        val swedish = fed("se-Trafiklab", "09:57", "1040", null, "Kalmar Centralstation", "13:20")

        assertEquals(1, feedsOf(danish, swedish).size)
        // a line of two digits is not the number of a train, a minute apart
        assertEquals(2, feedsOf(danish.copy(trainNumber = "40"), swedish.copy(line = "40", scheduledTime = at("09:59"))).size)
    }

    /** The Öresundståg of Malmö in [feed], with its next [stops] every ten minutes. */
    private fun oresund(feed: String, line: String, number: String?, vararg stops: String) =
        fed(feed, "08:12", line, number, "", "08:12").copy(stops = stops.mapIndexed { i, name -> StopCallDto(name, at("08:${20 + 10 * i}"), at("08:${20 + 10 * i}")) })

    @Test
    fun `keeps once a train without number in a feed, by its stops`() {
        val danish = oresund("dk-rejseplanen", "1026", "1026", "Lund C", "Helsingborg C", "Göteborg C")
        val norwegian = oresund("no-Entur", "Göteborg-Malmö-Købe", null, "Lund Centralstation", "Helsingborg Centralstation", "Göteborg Centralstation")

        assertEquals(listOf("dk-rejseplanen"), feedsOf(norwegian, danish))
        val late = page(norwegian.copy(time = at("08:15"), realTime = true), danish).distinctTrains().stopTimes.single()
        assertEquals("1026" to at("08:15"), late.trainNumber to late.time)
        assertEquals(2, feedsOf(norwegian, danish.copy(scheduledTime = at("08:13"))).size, "another minute")
        assertEquals(2, feedsOf(norwegian, danish.copy(tripId = "20261016_08:12_no-Entur_2")).size, "one feed")
        assertEquals(2, feedsOf(norwegian, oresund("dk-rejseplanen", "1040", "1040", "Hyllie", "Triangeln", "Kastrup")).size, "other stops")
        assertEquals(3, feedsOf(norwegian, danish, danish.copy(tripId = "20261016_08:12_dk-rejseplanen_2", trainNumber = "1126", line = "1126")).size, "two parts")
    }

    @Test
    fun `compares the number written in the line of a train without number`() {
        val austrian = oresund("at-OBB", "EC 206", "EC 206", "Břeclav", "Ostrava")

        assertEquals(1, feedsOf(austrian, oresund("pl-PKP", "IC 206 Porta Moravica (P56)", null, "Břeclav", "Ostrava")).size)
        assertEquals(2, feedsOf(austrian, oresund("pl-PKP", "IC 306 Porta Moravica (P56)", null, "Břeclav", "Ostrava")).size)
    }

    @Test
    fun `keeps the train that goes further than the border, with its number`() {
        val german = oresund("de-DELFI", "IC 45", "IC 45", "Frankfurt (Oder)", "Rzepin")
        val polish = oresund("pl-PKP", "EIC 45 Berlin-Warszawa-Express", null, "Frankfurt (Oder)", "Rzepin", "Poznań Główny", "Warszawa Centralna")

        val kept = page(german, polish).distinctTrains().stopTimes.single()

        assertEquals(listOf("pl-PKP", "IC 45"), listOf(kept.agency, kept.trainNumber))
    }

    @Test
    fun `knows by its code a station named otherwise by another feed`() {
        val danish = oresund("dk-rejseplanen", "1031", "1031", "København H")
        assertEquals(1, feedsOf(danish, oresund("se-Trafiklab", "Öresundståg", null, "Köpenhamn H")).size)
        assertEquals(2, feedsOf(danish, oresund("se-Trafiklab", "Öresundståg", null, "Lund Centralstation")).size)
    }

    private fun cityBus(feed: String, line: String, id: Int = 1, headsign: String = "Gouesnou", stop: String = "Liberté") =
        fed(feed, "08:03", line, null, stop, "08:06").copy(mode = "TRAM", headsign = headsign, tripId = "20261016_08:03_${feed}_$id")

    @Test
    fun `keeps once a tram or a bus of two feeds, the one with real time`() {
        val region = cityBus("fr-korrigo", "B")
        val city = cityBus("fr-brest", "B")

        assertEquals(listOf("fr-brest"), feedsOf(region, city.copy(realTime = true, time = at("08:05"))))
        assertEquals(listOf("fr-crtm"), feedsOf(cityBus("es-ALSA", "ALSA - N303"), cityBus("fr-crtm", "N303")), "the operator is not in the line")
        assertEquals(2, feedsOf(region, city.copy(scheduledTime = at("08:04"))).size, "maybe the next one")
        assertEquals(2, feedsOf(region, cityBus("fr-brest", "A")).size, "another line")
        assertEquals(2, feedsOf(region, cityBus("fr-brest", "B", headsign = "Plouzané")).size, "another destination")
        assertEquals(2, feedsOf(region, cityBus("fr-brest", "B", stop = "Recouvrance")).size, "other stops")
        assertEquals(2, feedsOf(region.copy(realTime = true), city.copy(realTime = true, cancelled = true)).size, "cancelled by a feed")
    }

    @Test
    fun `keeps two buses of a feed at the same minute`() {
        assertEquals(2, feedsOf(cityBus("fr-brest", "B"), cityBus("fr-brest", "B", id = 2)).size)
        assertEquals(listOf("fr-brest", "fr-brest"), feedsOf(cityBus("fr-brest", "B"), cityBus("fr-brest", "B", id = 2), cityBus("fr-korrigo", "B"), cityBus("fr-korrigo", "B", id = 2)))
        assertEquals(2, feedsOf(cityBus("fr-brest", "B"), cityBus("fr-korrigo", "B"), cityBus("fr-korrigo", "B", id = 2)).size)
    }

    @Test
    fun `hides neither a train run by a feed nor its cancellation by another one`() {
        val cancelled = fed("de-DELFI", "17:45", "RE7", "003728", "Senftenberg", "19:20").copy(realTime = true, cancelled = true)
        val running = fed("de-VBB", "17:48", "RE7", "03728", "Senftenberg", "19:23").copy(realTime = true)

        assertEquals(listOf("de-DELFI", "de-VBB"), feedsOf(cancelled, running))
        assertEquals(listOf("de-DELFI", "de-VBB"), feedsOf(cancelled, running.copy(time = at("17:46"), scheduledTime = at("17:45"))))
        assertEquals(listOf("de-DELFI"), feedsOf(cancelled, running.copy(realTime = false)), "without real time, the cancellation")
        assertEquals(2, feedsOf(cancelled.copy(realTime = false), running.copy(realTime = false)).size, "both without real time")
    }

    @Test
    fun `keeps a train of two numbered feeds with the real time of either`() {
        val result =
            page(
                st("d1", "17:32", "REGIONAL_RAIL", "D", number = "ZUMO83"),
                st("sncf-d1", "17:32", "REGIONAL_RAIL", "D", "SNCF", number = "ZUMO83").copy(time = at("17:34"), realTime = true),
            )

        val kept = result.distinctTrains().stopTimes.single()
        assertEquals("d1" to at("17:34"), kept.tripId to kept.time)
    }

    @Test
    fun `keeps a train of two feeds once when its twins are on two pages`() {
        // the Frecciarossa 6105 of Paris Gare de Lyon: in the French feed with real time, numbered in the Italian one
        val first =
            page(
                st("ter", "10:05", "REGIONAL_RAIL", "TER 891001", "SNCF"),
                st("fr", "10:11", "LONG_DISTANCE", "FR", "Trenitalia").copy(time = at("10:14"), realTime = true),
            )
        val next =
            page(
                st("it", "10:11", "HIGHSPEED_RAIL", "FR 6105", "TRENITALIA", number = "6105"),
                st("tgv", "10:18", "HIGHSPEED_RAIL", "TGV INOUI 6705", "SNCF VOYAGEURS", number = "6705"),
            )

        val kept = first.followedBy(next, earlier = false).stopTimes
        assertEquals(listOf("ter", "it", "tgv"), kept.map { it.tripId })
        // the numbered train, with the real time of its twin
        assertEquals(at("10:14"), kept[1].time)
    }

    private fun bus(tripId: String, hhmm: String, vararg stops: String) = st(tripId, hhmm, "BUS", "91", "Seine Orly", number = tripId).copy(stops = stops.map { StopCallDto(it) })

    @Test
    fun `keeps a trip through several stops of the station in a row at the first one, again after a loop`() {
        val result =
            page(
                bus("91", "08:43", "Gare Montparnasse", "Gare Montparnasse", "Place de Catalogne", "Gare Montparnasse"),
                bus("58", "08:44", "Gaîté"),
                bus("91", "08:45", "Gare Montparnasse", "Place de Catalogne", "Gare Montparnasse"),
                bus("91", "08:46", "Place de Catalogne", "Gare Montparnasse"),
                // back at the station after Place de Catalogne, out of it
                bus("91", "08:54"),
            )

        assertEquals(listOf("08:43", "08:44", "08:54"), result.distinctTrains().stopTimes.map { it.time!!.substring(11, 16) })
    }

    @Test
    fun `keeps a trip without number back at the station after a loop`() {
        val result =
            page(
                st("96", "08:43", "BUS", "96").copy(stops = listOf(StopCallDto("Rennes"), StopCallDto("Gare Montparnasse"))),
                st("96", "08:43", "BUS", "96").copy(stops = listOf(StopCallDto("Rennes"), StopCallDto("Gare Montparnasse"))),
                st("96", "08:50", "BUS", "96").copy(stops = emptyList()),
            )

        assertEquals(listOf("08:43", "08:50"), result.distinctTrains().stopTimes.map { it.time!!.substring(11, 16) })
    }

    @Test
    fun `keeps an arrival through several stops of the station in a row at the first one`() {
        val result = page(bus("58", "08:45", "Châtelet", "Vavin"), bus("58", "08:47", "Châtelet", "Vavin", "Gare Montparnasse"))

        assertEquals(listOf("08:45"), result.distinctTrains().stopTimes.map { it.time!!.substring(11, 16) })
    }

    @Test
    fun `keeps the stop times of a trip without its stops`() {
        val result = page(st("91", "08:45", "BUS", "91", number = "91"), st("91", "08:46", "BUS", "91", number = "91"))

        assertEquals(2, result.distinctTrains().stopTimes.size)
    }

    @Test
    fun `follows a page by the next or the previous one`() {
        val first = page(st("a1", "17:31", "REGIONAL_RAIL", "A"), previous = "EARLIER|1", next = "LATER|1")
        val next = page(st("a2", "17:50", "REGIONAL_RAIL", "A"), st("a1", "17:31", "REGIONAL_RAIL", "A"), previous = "EARLIER|2", next = "LATER|2")

        val later = first.followedBy(next, earlier = false)
        assertEquals(listOf("a1", "a2"), later.stopTimes.map { it.tripId })
        assertEquals("EARLIER|1", later.previousPageCursor)
        assertEquals("LATER|2", later.nextPageCursor)

        val earlier = first.followedBy(next, earlier = true)
        assertEquals("EARLIER|2", earlier.previousPageCursor)
        assertEquals("LATER|1", earlier.nextPageCursor)
    }

    private fun through(vararg stops: String) = st("t", "17:30", "HIGHSPEED_RAIL", "TGV INOUI").copy(headsign = stops.last(), stops = stops.map { StopCallDto(it) })

    @Test
    fun `keeps the trips through a station, on the way or at their end`() {
        val board =
            page(
                through("Dijon Ville", "Lyon Part-Dieu", "Marseille Saint-Charles").copy(tripId = "marseille"),
                through("Dijon Ville").copy(tripId = "dijon"),
                through("Lyon Perrache").copy(tripId = "lyon"),
                through("Dijonville").copy(tripId = "other"),
            )

        assertEquals(listOf("marseille", "dijon"), board.via("Dijon Ville").stopTimes.map { it.tripId })
        // without accent nor punctuation, the first words of the name
        assertEquals(listOf("marseille", "dijon"), board.via("dijon").stopTimes.map { it.tripId })
        assertEquals(listOf("marseille", "lyon"), board.via("Lyon").stopTimes.map { it.tripId })
        assertEquals(listOf("marseille"), board.via("Lyon Part Dieu").stopTimes.map { it.tripId })
        assertEquals(board, board.via(" "))
    }

    @Test
    fun `a bus goes through a station of the same name only, its stops are named after streets`() {
        val bus = through("Bercy", "Dijon - Lachambeaudie", "Maisons-Alfort").copy(mode = "BUS", line = "24")

        assertEquals(0, page(bus).via("Dijon").stopTimes.size)
        assertEquals(1, page(bus).via("Dijon - Lachambeaudie").stopTimes.size)
    }

    @Test
    fun `an arrival comes from the station, a departure without its stops goes to its headsign`() {
        val unknownStops = st("t", "17:30", "HIGHSPEED_RAIL", "TGV INOUI").copy(headsign = "Dijon Ville")
        assertEquals(1, page(unknownStops).via("Dijon").stopTimes.size)
        assertEquals(0, page(unknownStops).copy(arriveBy = true).via("Dijon").stopTimes.size)
        val arrival = through("Dijon Ville", "Paris Gare de Lyon").copy(headsign = "Paris Gare de Lyon")
        assertEquals(1, page(arrival).copy(arriveBy = true).via("Dijon").stopTimes.size)
    }

    @Test
    fun `a station matches by its name in the language of the view`() {
        val names = LocalizedNames("fr", StationNames("7179300\t41.97952\t2.81648\t0\tGirona\tGirona\tGérone\tGerona\t\t\t\tGerona"))
        val board = page(through("Girona"))

        assertEquals(1, board.via("Gérone", names).stopTimes.size)
        assertEquals(1, board.via("Girona", names).stopTimes.size)
        assertEquals(0, board.via("Gérone").stopTimes.size)
    }

    @Test
    fun `a train goes through a station named otherwise by its feed`() {
        val codes =
            StationCodes(
                "8814001\tfr-eurostar\tBruxelles-Midi\t50.83537\t4.33570\t\n" +
                    "8814001\tnl-OpenOV\tBrussel-Zuid\t50.83522\t4.33548\t\n" +
                    "8812005\tnl-OpenOV\tBrussel-Noord\t50.86043\t4.36172\t",
            )
        val dutch = through("Brussel-Zuid", "Amsterdam Centraal").copy(tripId = "20261226_07:23_nl-OpenOV_399211393")
        // the same name in a feed without this station
        val other = through("Brussel-Zuid").copy(tripId = "20261226_07:30_xx-other_1")
        val north = through("Brussel-Noord").copy(tripId = "20261226_07:40_nl-OpenOV_2")
        val bus = dutch.copy(mode = "BUS", tripId = "20261226_07:50_nl-OpenOV_3")
        val board = page(dutch, other, north, bus)

        assertEquals(listOf(dutch.tripId), board.via("Bruxelles-Midi", codes = codes).stopTimes.map { it.tripId })
        assertEquals(emptyList(), board.via("Bruxelles-Midi", codes = StationCodes("")).stopTimes)
    }

    @Test
    fun `loosely, a place matches as words of a name, for every mode`() {
        val bus = through("Bercy", "Gare Saint-Lazare", "Maisons-Alfort").copy(mode = "BUS", line = "24")

        assertEquals(0, page(bus).via("Saint-Lazare").stopTimes.size)
        assertEquals(1, page(bus).via("Saint-Lazare", loose = true).stopTimes.size)
        assertEquals(0, page(bus).via("Lazar", loose = true).stopTimes.size)
    }

    @Test
    fun `the lines of a station as a person writes them`() {
        val known = listOf("M14", "RER A", "T3a", "TGV INOUI", "1", "S1")

        assertEquals(setOf("RER A"), matchingLines(known, setOf("RER A")))
        assertEquals(setOf("RER A"), matchingLines(known, setOf("rer a")))
        assertEquals(setOf("RER A"), matchingLines(known, setOf("RERA")))
        assertEquals(setOf("M14"), matchingLines(known, setOf("14")))
        assertEquals(setOf("M14"), matchingLines(known, setOf("ligne 14")))
        assertEquals(setOf("M14"), matchingLines(known, setOf("Métro 14")))
        assertEquals(setOf("T3a"), matchingLines(known, setOf("t3A")))
        // a line named exactly so first
        assertEquals(setOf("1"), matchingLines(known, setOf("1")))
        assertEquals(emptySet(), matchingLines(known, setOf("42")))
    }

    @Test
    fun `loosely, a stop time of a line written without its mode`() {
        val board = page(st("m", "17:30", "SUBWAY", "M14"), st("a", "17:31", "REGIONAL_RAIL", "A"))

        assertEquals(emptyList(), board.onLines(setOf("14")).stopTimes.map { it.tripId })
        assertEquals(listOf("m"), board.onLines(setOf("14"), loose = true).stopTimes.map { it.tripId })
        assertEquals(listOf("a"), board.onLines(setOf("RER A"), loose = true).stopTimes.map { it.tripId })
    }
}
