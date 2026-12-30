package org.litote.motis.mastodon

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mastodon.grammar.Route
import org.litote.motis.mcp.PlaceCandidate
import org.litote.motis.mcp.dto.OtherTrainDto
import org.litote.motis.mcp.dto.UnmatchedDto
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.render.SharedImages.Attachment
import org.litote.motis.mcp.tools.UnloggedArguments
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BotResponderTest {
    private val fr: Lexicon = Lexicon.of("fr")!!
    private val png: ByteArray = byteArrayOf(1, 2, 3)
    private val asked: MutableList<Pair<String, Parameters>> = mutableListOf()
    private val images: MutableList<Boolean> = mutableListOf()

    private fun responder(answer: (String, Parameters) -> Attachment) =
        BotResponder(
            { view, parameters, image -> asked += view to parameters; images += image; answer(view, parameters) },
            publicUrl = "https://errance.example.org/",
            zone = ZoneId.of("Europe/Paris"),
            // 21:00 in Paris
            clock = { Instant.parse("2026-12-10T20:00:00Z") },
        )

    @Test
    fun `departures are answered with their image, their next three departures and the link to their embedded page`() =
        runBlocking {
            val board = "Départs · Gare de Lyon\n08:00 TGV\n08:05 TER\n08:10 RER A\n08:15 RER D"
            val reply =
                responder { _, _ -> Attachment.Image(png, board) }
                    .reply(BotQuery.Departures("Gare de Lyon", time = QueryTime(1, null, LocalTime.of(8, 0))), fr)
            val link = "https://errance.example.org/v/departures?stop=Gare+de+Lyon&time=2026-12-11T08%3A00&lang=fr&embed=1"
            assertEquals(
                BotReply(
                    "Départs · Gare de Lyon\n08:00 TGV\n08:05 TER\n08:10 RER A\n$link",
                    png,
                    board,
                    // without the image: the result as text
                    "$board\n$link",
                ),
                reply,
            )
            val [view, parameters] = asked.single()
            assertEquals(listOf(true), images)
            assertEquals("departures", view)
            assertEquals("full", parameters["layout"])
            assertEquals("2026-12-11T08:00", parameters["time"])
        }

    @Test
    fun `without images, the result is asked without its image and replied as text`() =
        runBlocking {
            val board = "Départs · Gare de Lyon\n08:00 TGV\n08:05 TER\n08:10 RER A\n08:15 RER D"
            val reply = responder { _, _ -> Attachment.Text(board) }.reply(BotQuery.Departures("Gare de Lyon"), fr, images = false)
            assertEquals(BotReply("$board\nhttps://errance.example.org/v/departures?stop=Gare+de+Lyon&lang=fr&embed=1"), reply)
            assertEquals(listOf(false), images)
            assertEquals(BotReply(fr.messages.imagesOff), responder { _, _ -> error("not called") }.reply(BotQuery.Images(on = false), fr))
            assertEquals(BotReply(fr.messages.imagesOn), responder { _, _ -> error("not called") }.reply(BotQuery.Images(on = true), fr))
        }

    @Test
    fun `a time not understood after its semicolon is told, without asking the tools`() =
        runBlocking {
            val reply = responder { _, _ -> error("not called") }.reply(BotQuery.UnknownTime("lundi"), fr)
            assertEquals(BotReply(fr.messages.unknownTime.replace("{time}", "lundi")), reply)
            assertTrue("« lundi »" in reply.text, reply.text)
        }

    @Test
    fun `a time is asked again in the time zone of the place when it gives another date there`() =
        runBlocking {
            // 21:00 in Paris, 05:00 the next day in Tokyo: "20h" is the evening of the 10th in Paris, of the 11th in Tokyo
            val reply =
                responder { _, _ -> Attachment.Image(png, "Départs · 東京\n20:00", ZoneId.of("Asia/Tokyo")) }
                    .reply(BotQuery.Departures("東京", time = QueryTime(time = LocalTime.of(20, 0))), fr)
            assertEquals(listOf("2026-12-10T20:00", "2026-12-11T20:00"), asked.map { it.second["time"] })
            assertTrue("time=2026-12-11T20%3A00" in reply.text, reply.text)
        }

    @Test
    fun `a time giving the same date in the time zone of the place is asked once`() =
        runBlocking {
            responder { _, _ -> Attachment.Image(png, "Departures · London\n08:00", ZoneId.of("Europe/London")) }
                .reply(BotQuery.Departures("London", time = QueryTime(1, null, LocalTime.of(8, 0))), fr)
            assertEquals(listOf("2026-12-11T08:00"), asked.map { it.second["time"] })
        }

    @Test
    fun `arrivals, and the image in the language of the status`() =
        runBlocking {
            responder { _, _ -> Attachment.Image(png, "x") }.reply(BotQuery.Departures("Lyon", arrivals = true), fr, imageLanguage = "pl-PL")
            val parameters = asked.single().second
            assertEquals("true", parameters["arriveBy"])
            assertEquals("pl", parameters["lang"])
            assertEquals(null, parameters["time"])
        }

    @Test
    fun `a result that cannot be drawn is answered with its text, cut to fit in a post`() =
        runBlocking {
            val lines = (1..100).joinToString("\n") { "08:%02d Train $it" .format(it % 60) }
            val reply = responder { _, _ -> Attachment.Text("Départs · 東京\n$lines") }.reply(BotQuery.Departures("東京"), fr)
            assertEquals(null, reply.image)
            assertTrue(reply.text.startsWith("Départs · 東京\n08:01 Train 1\n"), reply.text)
            // the length counted by Mastodon: 23 characters for a link
            val counted = reply.text.replace(Regex("https://\\S+"), "x".repeat(23)).length
            assertTrue(counted <= BotResponder.MAX_TEXT, counted.toString())
            assertTrue("…\nhttps://errance.example.org/v/departures?" in reply.text, reply.text)
        }

    @Test
    fun `a journey whose places are not found tries the next cut of the text`() =
        runBlocking {
            val reply =
                responder { _, parameters ->
                    if (parameters["from"] == "Aix") Attachment.Failure(HttpStatusCode.NotFound, "No place found for 'Port à Binson'") else Attachment.Image(png, "alt")
                }.reply(BotQuery.Journey(listOf(Route("Aix", "Port à Binson"), Route("Aix à Port", "Binson")), arriveBy = true), fr)
            assertEquals(png, reply.image)
            assertTrue(reply.text.startsWith("Aix à Port → Binson\n"), reply.text)
            assertEquals(listOf("Aix", "Aix à Port"), asked.map { it.second["from"] })
            assertEquals("true", asked.last().second["arriveBy"])
        }

    @Test
    fun `a place alone that is not a stop, or an ambiguous one, is tried as a journey`() =
        runBlocking {
            val query = BotQuery.Departures("paris nantes", time = QueryTime(1), journeys = listOf(Route("paris", "nantes")))
            val reply =
                responder { view, _ ->
                    if (view == "departures") Attachment.Failure(HttpStatusCode.BadRequest, "\"paris nantes\" ('stop') is ambiguous") else Attachment.Image(png, "alt")
                }.reply(query, fr)
            assertEquals(png, reply.image)
            assertTrue(reply.text.startsWith("paris → nantes\n"), reply.text)
            assertEquals(listOf("departures", "journey"), asked.map { it.first })
            assertEquals("2026-12-11T21:00", asked.last().second["time"])
        }

    @Test
    fun `a place alone found neither as a stop nor as a journey is answered with the failure of the stop`() =
        runBlocking {
            val query = BotQuery.Departures("Gare Nulle", journeys = listOf(Route("Gare", "Nulle")))
            val reply =
                responder { view, parameters ->
                    Attachment.Failure(HttpStatusCode.NotFound, "No place found", notFound = if (view == "departures") parameters["stop"] else parameters["from"])
                }.reply(query, fr)
            assertEquals(BotReply("Je n'ai pas trouvé « Gare Nulle » : vérifiez son nom."), reply)
            // a failure of the server: no journey asked
            asked.clear()
            responder { _, _ -> Attachment.Failure(HttpStatusCode.BadGateway, "MOTIS") }.reply(query, fr)
            assertEquals(listOf("departures"), asked.map { it.first })
        }

    @Test
    fun `an ambiguous place is answered with its candidates by their name and area, in the language of the reader`() =
        runBlocking {
            val ambiguity =
                SharedImages.Ambiguity(
                    "Saint-Michel",
                    listOf(
                        PlaceCandidate("Saint Michel", "Bordeaux", "Saint Michel, Bordeaux", "Saint Michel@44.834,-0.563"),
                        PlaceCandidate("Saint Michel", "Bourges", "Saint Michel, Bourges", "Saint Michel@47.105,2.424"),
                    ),
                )
            val reply =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.BadRequest, "\"Saint-Michel\" ('stop') is ambiguous, candidates: stopId=...", ambiguity) }
                    .reply(BotQuery.Departures("Saint-Michel"), fr)
            assertEquals(BotReply("« Saint-Michel » désigne plusieurs lieux, précisez lequel :\n- Saint Michel, Bordeaux\n- Saint Michel, Bourges"), reply)
        }

    @Test
    fun `places never found, a failure of the server, and the help`() =
        runBlocking {
            val notFound =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.NotFound, "No place found for \"Nowhere\"", notFound = "Nowhere") }
                    .reply(BotQuery.Journey(listOf(Route("Lille", "Nowhere"))), fr)
            assertEquals(BotReply("Je n'ai pas trouvé « Nowhere » : vérifiez son nom."), notFound)
            val english = responder { _, _ -> Attachment.Failure(HttpStatusCode.NotFound, "No place found for \"Nowhere\"", notFound = "Nowhere") }
                .reply(BotQuery.Departures("Nowhere"), Lexicon.of("en")!!)
            assertEquals(BotReply("I could not find “Nowhere”: check its name."), english)
            // the server of the timetables not answering: try again later
            val unavailable = responder { _, _ -> Attachment.Failure(HttpStatusCode.ServiceUnavailable, "Transitous servers overloaded") }.reply(BotQuery.Departures("Lyon"), fr)
            assertEquals(BotReply("Le service des horaires ne répond pas pour l'instant : réessayez dans quelques minutes."), unavailable)
            // a failure of the server itself: the request as written, on one line
            val failure =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.InternalServerError, "boom") }
                    .reply(BotQuery.Departures("Lyon"), fr, request = "Lyon\ndemain")
            assertEquals(
                BotReply("Une erreur de mon côté m'a empêché de répondre à « Lyon demain ». Elle est enregistrée : réessayez plus tard ou reformulez la demande."),
                failure,
            )
            // the help, then the link of the page telling all the requests, in the language of the lexicon
            assertEquals(
                BotReply(fr.messages.help + "\nhttps://errance.example.org/v/bot?lang=fr"),
                responder { _, _ -> error("not called") }.reply(BotQuery.Help, fr),
            )
        }

    @Test
    fun `a journey is answered with its first itineraries, not the legs of the first one that follow them`() =
        runBlocking {
            val alt = "Lille → Paris · demain\n08:00 → 09:02 · TGV\n08:30 → 09:32 · TGV\n08:00 Lille Flandres · TGV · 09:02 Paris Nord"
            val reply =
                responder { _, _ -> Attachment.Image(png, alt, results = 2) }
                    .reply(BotQuery.Journey(listOf(Route("Lille", "Paris"))), fr)
            assertEquals(
                "Lille → Paris\n08:00 → 09:02 · TGV\n08:30 → 09:32 · TGV\nhttps://errance.example.org/v/journey?from=Lille&to=Paris&lang=fr&embed=1",
                reply.text,
            )
        }

    @Test
    fun `departures of a line through a place, with the lines of the whole station`() =
        runBlocking {
            val reply =
                responder { _, _ -> Attachment.Image(png, "Départs · Châtelet\n08:00 14") }
                    .reply(BotQuery.Departures("Châtelet", line = "14", via = "Saint-Lazare"), fr)
            val parameters = asked.single().second
            assertEquals("true", parameters["station"])
            assertEquals("14", parameters["lines"])
            assertEquals("Saint-Lazare", parameters["via"])
            assertEquals(
                "Départs · Châtelet · 14 → Saint-Lazare\n08:00 14\nhttps://errance.example.org/v/departures?stop=Ch%C3%A2telet&station=true&lines=14&via=Saint-Lazare&lang=fr&embed=1",
                reply.text,
            )
        }

    @Test
    fun `nothing of the line or through the place asked - what there is instead, and the link of the whole board`() =
        runBlocking {
            val reply =
                responder { _, _ -> Attachment.NoMatch(UnmatchedDto(listOf("Olympiades", "Saint-Lazare"), listOf("14", "RER A")), "Départs · Châtelet") }
                    .reply(BotQuery.Departures("Châtelet", line = "41", via = "St Lazar"), fr)
            assertEquals(
                BotReply(
                    "41 → St Lazar : aucun parmi les prochains passages à Châtelet.\nDirections : Olympiades, Saint-Lazare\nLignes : 14, RER A\n" +
                        "https://errance.example.org/v/departures?stop=Ch%C3%A2telet&lang=fr&embed=1",
                ),
                reply,
            )
            val arrivals =
                responder { _, _ -> Attachment.NoMatch(UnmatchedDto(listOf("Lyon"), emptyList()), "Arrivées · Avignon") }
                    .reply(BotQuery.Departures("Avignon", arrivals = true, via = "Pariss"), fr)
            assertEquals(
                "← Pariss : aucun parmi les prochains passages à Avignon.\nProvenances : Lyon\nhttps://errance.example.org/v/departures?stop=Avignon&arriveBy=true&lang=fr&embed=1",
                arrivals.text,
            )
        }

    @Test
    fun `a train by its number - its stops, the other trains of its number, and the link of its trip`() =
        runBlocking {
            val text = "8414 Paris Montparnasse Hall 1 - 2\n17:08 Bordeaux Saint-Jean voie 3\n19:11 Massy TGV\n19:21 Paris Montparnasse Hall 1 - 2"
            val other = OtherTrainDto("other", "2026-12-10T05:12:00Z", "IC 8414", "Lyon Part-Dieu", "SNCF")
            val reply =
                responder { _, _ -> Attachment.Text(text, ZoneId.of("Europe/Paris"), Parameters.build { append("tripId", "trip 1") }, listOf(other)) }
                    .reply(BotQuery.Train("8414", "Bordeaux"), fr)
            val link = "https://errance.example.org/v/trip?tripId=trip+1&lang=fr&embed=1"
            assertEquals(BotReply("$text\nAutres trains 8414 : 06:12 Lyon Part-Dieu\n$link"), reply)
            val [view, parameters] = asked.single()
            assertEquals("trip", view)
            assertEquals("8414", parameters["train"])
            assertEquals("Bordeaux", parameters["stop"])
        }

    @Test
    fun `a train of a day without hour is searched from the start of that day, a mission code around the hour of now`() =
        runBlocking {
            val responder = responder { _, _ -> Attachment.Failure(HttpStatusCode.NotFound, "No train") }
            suspend fun time(number: String, time: QueryTime?): String? {
                asked.clear()
                responder.reply(BotQuery.Train(number, "Bordeaux", time), fr)
                return asked.single().second["time"]
            }
            val today = checkNotNull(time("JILL", QueryTime())).substringBefore('T')
            val tomorrow = java.time.LocalDate.parse(today).plusDays(1)
            // the search reads from 2 hours before to 24 after
            assertEquals("${tomorrow}T02:00", time("8414", QueryTime(1)))
            assertEquals("${today}T02:00", time("8414", QueryTime()))
            assertEquals("${tomorrow}T18:30", time("8414", QueryTime(1, time = LocalTime.of(18, 30))))
            assertEquals("${tomorrow}T02:00", time("ICE597", QueryTime(1)))
            // a line, with many trains a day
            listOf("JILL", "RE1", "S11").forEach { assertTrue(time(it, QueryTime(1)) != "${tomorrow}T02:00", it) }
            assertEquals(null, time("8414", null))
        }

    @Test
    fun `a train without station, and a train not found at its station`() =
        runBlocking {
            val responder = responder { _, _ -> Attachment.Failure(HttpStatusCode.NotFound, "No train 8414 found") }
            assertEquals(BotReply("Ajoutez une gare où s'arrête le train, par exemple : /train 8414 Bordeaux"), responder.reply(BotQuery.Train("8414", null), fr))
            assertTrue(asked.isEmpty())
            assertEquals(BotReply("Je n'ai pas trouvé de train 8414 à Bordeaux."), responder.reply(BotQuery.Train("8414", "Bordeaux"), fr))
            // the station not found: as for the other requests
            val notFound = responder { _, _ -> Attachment.Failure(HttpStatusCode.NotFound, "No place", notFound = "Bordo") }
            assertEquals(BotReply("Je n'ai pas trouvé « Bordo » : vérifiez son nom."), notFound.reply(BotQuery.Train("8414", "Bordo"), fr))
        }

    @Test
    fun `a trip too long for a post starts at the station where it was asked, a trip that fits is whole`() =
        runBlocking {
            val stops = (0 until 30).map { "17:%02d Arrêt numéro $it voie 1".format(it) }
            val text = (listOf("JILL Juvisy") + stops).joinToString("\n")
            val short = (listOf("JILL Juvisy") + stops.drop(25)).joinToString("\n")
            val tripId = Parameters.build { append("tripId", "rer") }
            val link = "https://errance.example.org/v/trip?tripId=rer&lang=fr&embed=1"
            val long = responder { _, _ -> Attachment.Text(text, ZoneId.of("Europe/Paris"), tripId, short = short) }.reply(BotQuery.Train("JILL", "Austerlitz"), fr)
            assertEquals(BotReply("$short\n$link"), long)
            val whole = "JILL Juvisy\n17:00 Versailles\n17:30 Austerlitz voie E\n17:52 Juvisy"
            val fits = responder { _, _ -> Attachment.Text(whole, ZoneId.of("Europe/Paris"), tripId, short = "JILL Juvisy\n17:30 Austerlitz voie E\n17:52 Juvisy") }
            assertEquals(BotReply("$whole\n$link"), fits.reply(BotQuery.Train("JILL", "Austerlitz"), fr))
        }

    @Test
    fun `a request refused tells what the bot read - the places, the day and the hour - and how to write it otherwise`() =
        runBlocking {
            val help = "Si ce n'est pas ce que vous vouliez, écrivez un élément par ligne :\nParis\nNantes\ndemain 8h\nhttps://errance.example.org/v/bot?lang=fr"
            // an error of the request, written for a model in English: not shown
            val invalid = responder { _, _ -> Attachment.Failure(HttpStatusCode.BadRequest, "Invalid argument: 'time'") }.reply(BotQuery.Departures("Lyon"), fr)
            assertEquals(BotReply("Je n'ai pas trouvé de départs à « Lyon » à partir de maintenant.\n$help"), invalid)
            // refused by the server of the timetables (e.g. a day out of its timetables): tomorrow, its date
            val journey =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.BadGateway, "MOTIS error: invalid date") }
                    .reply(BotQuery.Journey(listOf(Route("Paris", "Nantes")), QueryTime(1, null, LocalTime.of(8, 0))), fr)
            assertEquals(BotReply("Je n'ai pas trouvé de trajet de « Paris » à « Nantes » demain (11/12) à partir de 8h00.\n$help"), journey)
            // arriving by an hour of today, arrivals on a date
            val arriveBy =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.BadRequest, "Invalid") }
                    .reply(BotQuery.Journey(listOf(Route("Paris", "Nantes")), QueryTime(time = LocalTime.of(21, 30)), arriveBy = true), fr)
            assertTrue(arriveBy.text.startsWith("Je n'ai pas trouvé de trajet de « Paris » à « Nantes » aujourd'hui pour arriver avant 21h30.\n"), arriveBy.text)
            val arrivals =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.BadRequest, "Invalid") }
                    .reply(BotQuery.Departures("Avignon", arrivals = true, time = QueryTime(date = java.time.LocalDate.of(2026, 12, 24), time = LocalTime.of(18, 5))), fr)
            assertTrue(arrivals.text.startsWith("Je n'ai pas trouvé d'arrivées à « Avignon » le 24/12 à partir de 18h05.\n"), arrivals.text)
            val english =
                responder { _, _ -> Attachment.Failure(HttpStatusCode.BadRequest, "Invalid") }
                    .reply(BotQuery.Journey(listOf(Route("London", "Bristol")), QueryTime(1, null, LocalTime.of(8, 0))), Lexicon.of("en")!!)
            assertEquals(
                "I could not find a journey from “London” to “Bristol” tomorrow (11/12) from 08:00.\nIf that is not what you meant, write one item per line:\n" +
                    "London\nBristol\ntomorrow 8am\nhttps://errance.example.org/v/bot?lang=en",
                english.text,
            )
        }

    @Test
    fun `a result holding nothing is told with the places and the time asked, and the link of its page`() =
        runBlocking {
            val journey =
                responder { _, _ -> Attachment.Empty("Paris → Nantes · demain\nAucun itinéraire trouvé.") }
                    .reply(BotQuery.Journey(listOf(Route("Paris", "Nantes")), QueryTime(1, null, LocalTime.of(8, 0))), fr)
            assertEquals(
                BotReply(
                    "Aucun trajet de Paris à Nantes demain (11/12) à partir de 8h00. Essayez une autre heure ou un autre jour.\n" +
                        "https://errance.example.org/v/journey?from=Paris&to=Nantes&time=2026-12-11T08%3A00&lang=fr&embed=1",
                ),
                journey,
            )
            val departures = responder { _, _ -> Attachment.Empty("Départs · Lyon\nAucun départ sur cette période.") }.reply(BotQuery.Departures("Lyon"), fr)
            assertEquals(
                "Aucun départ à Lyon à partir de maintenant. Essayez une autre heure ou un autre jour.\nhttps://errance.example.org/v/departures?stop=Lyon&lang=fr&embed=1",
                departures.text,
            )
        }

    @Test
    fun `the dates and hours of every language are valid patterns`() {
        Lexicon.LANGUAGES.forEach { language ->
            val messages = Lexicon.of(language)!!.messages
            java.time.format.DateTimeFormatter.ofPattern(messages.dateFormat).format(java.time.LocalDate.of(2026, 12, 24))
            java.time.format.DateTimeFormatter.ofPattern(messages.timeFormat).format(LocalTime.of(8, 0))
            listOf("{from}", "{to}", "{when}").forEach { assertTrue(it in messages.failedJourney && it in messages.noJourney, "$language: $it") }
            assertTrue("{request}" in messages.error, language)
            // the example of a request one item a line: a journey of tomorrow, as the bot reads it
            val example = org.litote.motis.mastodon.grammar.QueryParser().parse(messages.rephrase.lines().drop(1).joinToString("\n"), language)
            assertTrue(example is BotQuery.Journey && example.time?.dayOffset == 1 && example.time.time == LocalTime.of(8, 0), "$language: $example")
        }
    }

    @Test
    fun `the tools are called without logging what is asked`() =
        runBlocking {
            var unlogged = false
            val responder =
                BotResponder(
                    { _, _, _ ->
                        unlogged = currentCoroutineContext()[UnloggedArguments] != null
                        Attachment.Failure(HttpStatusCode.NotFound, "No train")
                    },
                    publicUrl = null,
                    zone = ZoneId.of("Europe/Paris"),
                )
            responder.reply(BotQuery.Train("8414", "Bordeaux"), fr)
            assertTrue(unlogged)
        }
}
