package org.litote.motis.mastodon.alerts

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfigs
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.EnrolledBot
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.MockMastodon
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mastodon.PushSender
import org.litote.motis.mastodon.grammar.BotQuery
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mastodon.grammar.QueryTime
import org.litote.motis.mcp.MotisToolException
import org.litote.motis.mcp.ToolErrorKind
import org.litote.motis.mcp.dto.ItineraryDto
import org.litote.motis.mcp.dto.LegDto
import org.litote.motis.mcp.dto.PlaceDto
import org.litote.motis.mcp.dto.TripResult
import org.litote.motis.mcp.render.SharedImages.Attachment
import org.litote.motis.mcp.tools.TrackedRun
import org.litote.motis.mcp.tools.TrackedTrain
import org.litote.motis.mcp.tools.TrainTracker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val PARIS: ZoneId = ZoneId.of("Europe/Paris")

/** The alerts from the mentions asking them to the messages sent, the train followed being [itinerary]. */
class AlertsTest {
    private var now: Instant = Instant.parse("2026-12-10T09:30:00Z")

    private val clock: Clock =
        object : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?) = this

            override fun instant(): Instant = now
        }

    private var delay: Long = 0
    private var failure: ToolErrorKind? = null
    private val tracked: MutableList<TrackedTrain> = mutableListOf()
    private val store: InMemoryAlertStore = InMemoryAlertStore()
    private val claims: InMemoryBotStore = InMemoryBotStore(clock)

    /** Refuses the statuses in reply to another one, or all of them. */
    private var refused: (String) -> Boolean = { false }

    private val mastodon: MockMastodon =
        MockMastodon { request ->
            if (request.url.encodedPath != "/api/v1/statuses") return@MockMastodon null
            val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            if (!refused(body)) return@MockMastodon null
            respond("""{"error":"Record not found"}""", HttpStatusCode.NotFound, io.ktor.http.headersOf("Content-Type", "application/json"))
        }

    private fun place(name: String, scheduled: String, delay: Long = 0): PlaceDto {
        val time = Instant.parse("2026-12-10T$scheduled:00Z")
        val expected = time.plus(Duration.ofMinutes(delay)).toString()
        return PlaceDto(
            name = name,
            lat = 0.0,
            lon = 0.0,
            stopId = name,
            arrival = expected,
            departure = expected,
            scheduledArrival = time.toString(),
            scheduledDeparture = time.toString(),
            tz = "Europe/Paris",
        )
    }

    private fun itinerary(): ItineraryDto {
        val from = place("Paris Montparnasse", "10:00")
        val to = place("Bordeaux Saint-Jean", "12:00", delay)
        val leg =
            LegDto(
                mode = "HIGHSPEED_RAIL", from = from, to = to, startTime = "", endTime = "", scheduledStartTime = "", scheduledEndTime = "",
                durationSeconds = 0, realTime = true, tripId = "trip", intermediateStops = listOf(place("Poitiers", "11:00")),
            )
        return ItineraryDto(startTime = "", endTime = "", durationSeconds = 0, transfers = 0, legs = listOf(leg))
    }

    /** The status of the failure of the departures, null when they are answered, in the time zone [boardZone]. */
    private var boardFailure: HttpStatusCode? = null
    private var boardZone: ZoneId = PARIS
    private var boards: Int = 0

    private fun board(parameters: Parameters): Attachment {
        boards++
        boardFailure?.let { return Attachment.Failure(it, "failed") }
        return Attachment.Text("Départs\n08:05 ${parameters["lines"]}", boardZone)
    }

    private val responder: BotResponder =
        BotResponder(
            { view, parameters, _ ->
                if (view != "trip") return@BotResponder board(parameters)
                val names = itinerary().legs.single().let { listOf(it.from) + it.intermediateStops.orEmpty() + it.to }.map { it.name }
                val index = names.indexOfFirst { it.startsWith(parameters["stop"].orEmpty()) }
                if (index < 0 || parameters["train"] != "8414") {
                    Attachment.Failure(HttpStatusCode.NotFound, "No train")
                } else {
                    Attachment.Text("8414", PARIS, trip = TripResult(tripId = "trip", itinerary = itinerary(), atStop = index))
                }
            },
            publicUrl = "https://errance.example.org",
            zone = PARIS,
            clock = { now },
        )

    private val tracker: TrainTracker =
        TrainTracker { train ->
            tracked += train
            failure?.let { throw MotisToolException("no", it) }
            TrackedRun(train, itinerary())
        }

    private val commands: AlertCommands = AlertCommands(store, responder, PARIS, AlertLimits(perAccount = 2, total = 3), clock = clock)
    private val bot: MastodonBot =
        MastodonBot("test", ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, claims, clock = clock, alerts = commands)
    private val runner: AlertRunner = AlertRunner(store, claims, responder, tracker, PARIS, clock = clock)
    private val bots: MastodonBots = bots()

    private fun bots(): MastodonBots {
        val server = PushSender()
        val keys = runBlocking { WebPushKeys.generate() }
        val config =
            BotConfig("test", "example.social", "token", keys.privateKey, keys.publicKeys.p256dh, keys.publicKeys.auth, server.serverKey, "https://bot.example.org/bot/push/test")
        return MastodonBots(BotConfigs.of(listOf(config)), clock) { EnrolledBot(it, bot, PushReceiver(it, bot)) }
    }

    private var mentions: Int = 0

    /** The reply to [text], asked in a message of this [visibility] by [account]. */
    private suspend fun ask(text: String, visibility: String = "direct", account: String = "alice"): String {
        val id = "${++mentions}"
        val author = MockMastodon.account(account, "$account@other.social")
        mastodon.notifications[id] = MockMastodon.mention(id, text, visibility, author, createdAt = now.toString())
        val outcome = bot.handleNotification(id)
        assertTrue(outcome is MastodonBot.Outcome.Replied, "$outcome")
        return last("status").removePrefix("@$account@other.social ")
    }

    private fun last(field: String): String = Json.parseToJsonElement(mastodon.posted.last()).jsonObject[field]?.jsonPrimitive?.content.orEmpty()

    private suspend fun tickAt(time: String) {
        now = Instant.parse("2026-12-10T$time:00Z")
        runner.tick(bots)
    }

    @Test
    fun `a train is followed until its arrival, its messages private and in reply to the request`() =
        runBlocking {
            val reply = ask("/suivre 8414 Bordeaux", visibility = "public")
            assertTrue(reply.startsWith("Je suis le train 8414 jusqu'à Bordeaux Saint-Jean (arrivée prévue aujourd'hui à 13h00)."), reply)
            assertTrue("suivez ce compte" in reply, reply)

            tickAt("09:31")
            assertEquals(1, mastodon.posted.size)
            delay = 12
            tickAt("10:20")
            assertEquals(
                "@alice@other.social Train 8414 : 12 min de retard. Arrivée à Bordeaux Saint-Jean vers 13h12 au lieu de 13h00.\n" +
                    "https://errance.example.org/v/trip?tripId=trip&lang=fr&embed=1",
                last("status"),
            )
            assertEquals("direct", last("visibility"))
            assertEquals("s1", last("in_reply_to_id"))
            tickAt("12:02")
            assertTrue("dans 10 min environ, vers 13h12" in last("status"), last("status"))
            assertEquals(3, mastodon.posted.size)
            tickAt("12:12")
            assertEquals(0, store.count())
            assertEquals(3, mastodon.posted.size)
        }

    @Test
    fun `with the station where the train is taken, that of another train not found`() =
        runBlocking {
            assertFalse("suivez ce compte" in ask("/suivre 8414 Paris.Bordeaux"))
            assertEquals("Paris Montparnasse", (store.of("test#alice@other.social").single().content as FollowedTrain).boarding?.name)
            assertEquals("Le train 8414 ne dessert pas « Lyon » sur ce parcours. Ses arrêts : Poitiers, Bordeaux Saint-Jean", ask("/suivre 8414 Paris.Lyon"))
            assertEquals("Je n'ai pas trouvé de train 1 à Bordeaux.", ask("/suivre 1 Bordeaux"))
            // where it starts: not a destination
            assertTrue(ask("/suivre 8414 Paris").startsWith("Donnez le numéro du train"))
            now = Instant.parse("2026-12-10T13:00:00Z")
            assertTrue(ask("/suivre 8414 Bordeaux").startsWith("Le train 8414 est déjà arrivé"))
            assertEquals(1, store.count())
        }

    @Test
    fun `the alerts are listed in private, and stopped`() =
        runBlocking {
            assertTrue(ask("/alertes").startsWith("Vous n'avez aucune alerte"))
            ask("/suivre 8414 Bordeaux")
            ask("/suivre 8414 Poitiers")
            assertEquals(
                "Vos alertes :\n1. train 8414 jusqu'à Bordeaux Saint-Jean, aujourd'hui à 13h00\n2. train 8414 jusqu'à Poitiers, aujourd'hui à 12h00\n" +
                    "/stop 1 pour arrêter la première, /stop pour toutes les arrêter.",
                ask("/alertes"),
            )
            assertFalse("Bordeaux" in ask("/alertes", visibility = "public"))
            assertEquals("Vous avez déjà 2 alertes, le maximum. /alertes pour voir la liste, /stop 1 pour arrêter la première.", ask("/suivre 8414 Bordeaux"))
            // the alerts of another account are not those
            assertEquals("Vous n'avez pas d'alerte 1. /alertes pour voir la liste.", ask("/stop 1", account = "bob"))
            ask("/suivre 8414 Bordeaux", account = "bob")
            assertEquals("Trop d'alertes sont en cours pour l'instant : réessayez plus tard.", ask("/suivre 8414 Bordeaux", account = "carol"))
            assertEquals("Alerte 1 arrêtée.", ask("/stop 1"))
            // the number free is given again
            ask("/suivre 8414 Bordeaux")
            assertEquals(listOf(1, 2), store.of("test#alice@other.social").map { it.number })
            assertEquals("Toutes vos alertes sont arrêtées.", ask("/stop"))
            assertEquals(1, store.count())
        }

    @Test
    fun `the accounts following a train read it once, each told`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            ask("/suivre 8414 Bordeaux", account = "bob")
            delay = 7
            tickAt("10:20")
            assertEquals(1, tracked.size)
            assertEquals(4, mastodon.posted.size)
        }

    @Test
    fun `a message refused is sent some minutes later, once`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            delay = 7
            refused = { true }
            tickAt("10:20")
            assertEquals(1, mastodon.posted.size)
            refused = { false }
            tickAt("10:21")
            assertEquals(1, mastodon.posted.size)
            tickAt("10:25")
            assertEquals(2, mastodon.posted.size)
            tickAt("10:30")
            assertEquals(2, mastodon.posted.size)
        }

    @Test
    fun `the request deleted, the message is sent alone`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            delay = 7
            refused = { "in_reply_to_id" in it }
            tickAt("10:20")
            assertEquals("", last("in_reply_to_id"))
            assertEquals("direct", last("visibility"))
            assertTrue("7 min de retard" in last("status"))
        }

    @Test
    fun `a message sent by a tick cut before keeping its alert is not sent again`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            val before = store.of("test#alice@other.social").single()
            delay = 7
            tickAt("10:20")
            store.update(before)
            tickAt("10:21")
            assertEquals(2, mastodon.posted.size)
            assertEquals(7, (store.of(before.owner).single().content as FollowedTrain).announced)
        }

    @Test
    fun `a delay grown after a message sent by a tick cut before keeping its alert is told`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            val before = store.of("test#alice@other.social").single()
            delay = 7
            tickAt("10:20")
            store.update(before)
            delay = 40
            tickAt("10:21")
            assertTrue("40 min de retard" in last("status"), last("status"))
        }

    @Test
    fun `a train by night whose destination is written in another language is searched there from its departure`() =
        runBlocking {
            val asked = mutableListOf<String?>()
            val night =
                BotResponder(
                    { _, parameters, _ ->
                        val there = parameters["stop"] == "Burdigala"
                        if (there) asked += parameters["time"]
                        // searched from the start of the day: the train of the day before
                        val trip = if (there && parameters["time"] != "2026-12-10T11:00") "previous" else "trip"
                        Attachment.Text("8414", PARIS, trip = TripResult(tripId = trip, itinerary = itinerary(), atStop = if (there) 2 else 0))
                    },
                    publicUrl = null,
                    zone = PARIS,
                    clock = { now },
                )
            val request = AlertRequest("test", "alice", "s1", direct = true, language = "fr", lexicon = Lexicon.of("fr")!!, text = "")
            val reply = AlertCommands(store, night, PARIS, clock = clock).reply(BotQuery.Follow("8414", "Paris", "Burdigala", QueryTime()), request)
            assertTrue(reply!!.text.startsWith("Je suis le train 8414 jusqu'à Bordeaux Saint-Jean"), reply.text)
            // 10:00 UTC
            assertEquals(listOf<String?>("2026-12-10T11:00"), asked)
        }

    @Test
    fun `a message whose tick was cut before sending it is sent by a next one`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            val alert = store.of("test#alice@other.social").single()
            now = Instant.parse("2026-12-10T10:20:00Z")
            claims.claim("alert#${alert.id}#0#Late#7#sending", Duration.ofMinutes(2))
            delay = 7
            tickAt("10:20")
            tickAt("10:21")
            assertEquals(1, mastodon.posted.size)
            tickAt("10:23")
            assertEquals(2, mastodon.posted.size)
            assertTrue("7 min de retard" in last("status"))
        }

    @Test
    fun `the last message always refused is given up when the alert expires`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            failure = ToolErrorKind.NOT_FOUND
            refused = { true }
            listOf("10:20", "10:25", "10:30").forEach { tickAt(it) }
            val reads = tracked.size
            tickAt("10:31")
            assertEquals(reads, tracked.size)
            assertEquals(1, store.count())
            tickOn("2026-12-11T12:01:00Z")
            assertEquals(0, store.count())
            assertEquals(1, mastodon.posted.size)
        }

    @Test
    fun `the alerts wait for the next tick when the bots cannot be read, an hour when theirs is gone`() =
        runBlocking {
            ask("/alerte 8h Montparnasse,D 4")
            var read: () -> List<BotConfig> = { error("throttled") }
            val unread = MastodonBots({ read() }, clock) { error("no bot") }
            now = Instant.parse("2026-12-11T07:00:00Z")
            runner.tick(unread)
            assertEquals(now, store.of("test#alice@other.social").single().nextAt)
            tickOn("2026-12-11T07:01:00Z")
            assertEquals(2, mastodon.posted.size)
            read = { emptyList() }
            now = Instant.parse("2026-12-14T07:00:00Z")
            runner.tick(unread)
            assertEquals(Instant.parse("2026-12-14T08:00:00Z"), store.of("test#alice@other.social").single().nextAt)
        }

    @Test
    fun `the server not answering is told once, a train gone too`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            failure = ToolErrorKind.UNAVAILABLE
            listOf("10:20", "10:25").forEach { tickAt(it) }
            assertEquals(1, mastodon.posted.size)
            tickAt("10:30")
            assertTrue("Je n'ai pas de temps réel pour le train 8414" in last("status"), last("status"))
            failure = ToolErrorKind.NOT_FOUND
            listOf("10:35", "10:40", "10:45").forEach { tickAt(it) }
            assertTrue("Je ne trouve plus le train 8414" in last("status"), last("status"))
            assertEquals(0, store.count())
        }

    @Test
    fun `an alert stopped while it is checked stays stopped`() =
        runBlocking {
            ask("/suivre 8414 Bordeaux")
            val alert = store.of("test#alice@other.social").single()
            ask("/stop 1")
            store.update(alert)
            assertEquals(0, store.count())
        }

    @Test
    fun `without alerts, the bot says so`() =
        runBlocking {
            val plain = MastodonBot("test", ReadSdk(mastodon.config), SendSdk(mastodon.config), responder, claims, clock = clock)
            mastodon.notifications["90"] = MockMastodon.mention("90", "/suivre 8414 Bordeaux", createdAt = now.toString())
            plain.handleNotification("90")
            assertTrue("Je ne propose pas les alertes sur ce compte." in last("status"))
        }

    private suspend fun tickOn(instant: String) {
        now = Instant.parse(instant)
        runner.tick(bots)
    }

    @Test
    fun `departures are sent each working day at an hour, at the same local time after the clock change`() =
        runBlocking {
            // a Thursday, 10:30 in Paris
            val reply = ask("/alerte 8h Montparnasse,D 4", visibility = "public")
            assertTrue(reply.startsWith("Je vous enverrai « Montparnasse,D 4 » en privé du lundi au vendredi à 8h00, jusqu'au 10/06. Premier envoi : demain (11/12)."), reply)
            assertTrue("suivez ce compte" in reply)
            tickOn("2026-12-11T06:59:00Z")
            assertEquals(1, mastodon.posted.size)
            tickOn("2026-12-11T07:00:00Z")
            assertEquals(2, mastodon.posted.size)
            assertTrue("08:05 4" in last("status"), last("status"))
            assertEquals("direct", last("visibility"))
            // neither twice, nor the week-end
            tickOn("2026-12-11T07:01:00Z")
            tickOn("2026-12-13T07:00:00Z")
            assertEquals(2, mastodon.posted.size)
            assertEquals("Vos alertes :\n1. « Montparnasse,D 4 », du lundi au vendredi à 8h00\n/stop 1 pour arrêter la première, /stop pour toutes les arrêter.", ask("/alertes"))
            // after the 28th of March: 06:00 UTC
            val recurring = store.of("test#alice@other.social").single().content as RecurringRequest
            assertEquals(Instant.parse("2027-03-26T07:00:00Z"), recurring.next(Instant.parse("2027-03-25T12:00:00Z")))
            assertEquals(Instant.parse("2027-03-29T06:00:00Z"), recurring.next(Instant.parse("2027-03-26T07:00:00Z")))
        }

    @Test
    fun `every day, in the time zone of the place`() =
        runBlocking {
            boardZone = ZoneId.of("Asia/Tokyo")
            ask("/alerte 8h 7/7 東京,D")
            // 18:30 in Tokyo: the next morning
            assertEquals(Instant.parse("2026-12-10T23:00:00Z"), store.of("test#alice@other.social").single().nextAt)
            tickOn("2026-12-11T23:00:00Z")
            // a day late: not sent, the next one kept
            assertEquals(1, mastodon.posted.size)
            assertEquals(Instant.parse("2026-12-12T23:00:00Z"), store.of("test#alice@other.social").single().nextAt)
        }

    @Test
    fun `a request not answered is tried again, then told`() =
        runBlocking {
            ask("/alerte 8h Montparnasse,D 4")
            boardFailure = HttpStatusCode.ServiceUnavailable
            boards = 0
            (0..30).forEach { tickOn("2026-12-11T07:${"%02d".format(it)}:00Z") }
            assertEquals(7, boards)
            assertEquals(2, mastodon.posted.size)
            assertTrue("Le service des horaires ne répond pas" in last("status"), last("status"))
            assertEquals(Instant.parse("2026-12-14T07:00:00Z"), store.of("test#alice@other.social").single().nextAt)
        }

    @Test
    fun `the last try planned before the limit and run after it tells the failure`() =
        runBlocking {
            ask("/alerte 8h Montparnasse,D 4")
            boardFailure = HttpStatusCode.ServiceUnavailable
            // ticks at 20 seconds, each try planned 5 minutes after a clock some seconds later
            tickOn("2026-12-11T07:00:20Z")
            val alert = store.of("test#alice@other.social").single()
            store.update(alert.copy(nextAt = Instant.parse("2026-12-11T07:29:30Z")))
            tickOn("2026-12-11T07:30:20Z")
            assertEquals(2, mastodon.posted.size)
            assertTrue("Le service des horaires ne répond pas" in last("status"), last("status"))
        }

    @Test
    fun `the longest list of alerts fits in a post, in every language`() {
        val end = Instant.parse("2027-06-10T06:00:00Z").epochSecond
        val recurring = RecurringRequest("Paris Gare de Lyon.Aix-en-Provence TGV;demain 18h ".repeat(2), 8, 0, "Europe/Paris", false, false, end, now.epochSecond)
        val stop = FollowedStop("Saint-Germain-en-Laye - Bel-Air - Fourqueux", "id", now.epochSecond, "Europe/Paris")
        val train = FollowedTrain(train = "888888", tripId = "trip", realTimeTripId = null, origin = stop, boarding = null, destination = stop)
        Lexicon.LANGUAGES.forEach { language ->
            listOf(recurring, train).forEach { content ->
                val all = (1..5).map { Alert("test", "alice", it, "s", language, now, now, now, content) }
                val list = AlertTexts(Lexicon.of(language)!!, PARIS).list(all, now)
                assertTrue(list.length <= BotResponder.MAX_TEXT, "$language: ${list.length} $list")
                assertTrue("/stop 1" in list && "5. " in list, list)
            }
        }
    }

    @Test
    fun `a request that cannot be answered each day is not kept`() =
        runBlocking {
            assertTrue(ask("/alerte Montparnasse").startsWith("Donnez l'heure, puis votre demande"))
            assertTrue(ask("/alerte 8h").startsWith("Donnez l'heure, puis votre demande"))
            assertTrue(ask("/alerte 8h /stop").startsWith("Donnez l'heure, puis votre demande"))
            assertTrue(ask("/alerte 8h Paris.Avignon;24/12").startsWith("Donnez l'heure, puis votre demande"))
            assertTrue("« lundi »" in ask("/alerte 8h Montparnasse;lundi"))
            boardFailure = HttpStatusCode.NotFound
            assertTrue("Je n'ai pas trouvé" in ask("/alerte 8h Montparnasse,D"))
            assertEquals(0, store.count())
        }

    @Test
    fun `after six months, the last answer says so`() =
        runBlocking {
            ask("/alerte 8h Montparnasse,D 4")
            val alert = store.of("test#alice@other.social").single()
            val last = Instant.parse("2027-06-10T06:00:00Z")
            store.update(alert.copy(nextAt = last, content = (alert.content as RecurringRequest).copy(dueAt = last.epochSecond)))
            tickOn("2027-06-10T06:00:00Z")
            assertEquals(3, mastodon.posted.size)
            assertTrue("C'était le dernier envoi de « Montparnasse,D 4 »" in last("status"), last("status"))
            assertEquals(0, store.count())
        }
}
