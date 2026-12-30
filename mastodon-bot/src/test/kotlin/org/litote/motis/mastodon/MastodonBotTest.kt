package org.litote.motis.mastodon

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.MastodonBot.Outcome
import org.litote.motis.mastodon.grammar.Lexicon
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MastodonBotTest {
    private val png: ByteArray = byteArrayOf(1, 2, 3)
    private val rendered: MutableList<String> = mutableListOf()
    private val fr: Lexicon = Lexicon.of("fr")!!

    private fun bot(
        mastodon: MockMastodon,
        store: BotStore = InMemoryBotStore(),
        attachment: Attachment = Attachment.Image(png, "Départs · Gare de Lyon\n08:00 TGV"),
        limits: MastodonBot.Limits = MastodonBot.Limits(requestsPerHour = 10),
        images: Boolean = true,
        replied: suspend () -> Unit = {},
    ): MastodonBot {
        val responder =
            BotResponder(
                { view, parameters, image -> rendered += "$view ${parameters["stop"] ?: "${parameters["from"]} → ${parameters["to"]}"}"; if (!image && attachment is Attachment.Image) Attachment.Text(attachment.text, attachment.zone) else attachment },
                publicUrl = "https://errance.example.org",
                zone = ZoneId.of("Europe/Paris"),
                clock = { Instant.parse("2026-12-10T10:00:00Z") },
            )
        return MastodonBot(
            "test",
            ReadSdk(mastodon.config),
            SendSdk(mastodon.config),
            responder,
            if (images) ImagesAsked(store) else store,
            limits = limits,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC),
            replied = replied,
        )
    }

    /** [store], where every account asked the images (`/image`): the replies are text by default. */
    private class ImagesAsked(private val store: BotStore) : BotStore by store {
        override suspend fun exists(key: String): Boolean = key.startsWith("pref#image#") || store.exists(key)
    }

    private fun posted(mastodon: MockMastodon, index: Int = 0): JsonObject = Json.parseToJsonElement(mastodon.posted[index]).jsonObject

    @Test
    fun `a mention is answered in reply, with the image of its result, then dismissed`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "départs Gare de Lyon")))
            val outcome = bot(mastodon).handleNotification("1")
            assertEquals(Outcome.Replied("reply1"), outcome)
            assertEquals(listOf("departures Gare de Lyon"), rendered)
            val status = posted(mastodon)
            assertEquals("s1", status.getValue("in_reply_to_id").jsonPrimitive.content)
            assertEquals("unlisted", status.getValue("visibility").jsonPrimitive.content)
            assertEquals("fr", status.getValue("language").jsonPrimitive.content)
            assertEquals(listOf("media1"), status.getValue("media_ids").let { Json.decodeFromJsonElement<List<String>>(kotlinx.serialization.serializer(), it) })
            val text = status.getValue("status").jsonPrimitive.content
            assertTrue(text.startsWith("@alice@other.social Départs · Gare de Lyon\n08:00 TGV\nhttps://errance.example.org/v/departures?stop=Gare+de+Lyon"), text)
            assertTrue(mastodon.requests.any { it.url.encodedPath == "/api/v1/notifications/1/dismiss" && it.method == HttpMethod.Post })
        }

    @Test
    fun `only the text after the mention of the bot is read`() =
        runBlocking {
            val mastodon =
                MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "prochains départs Gare de Lyon", before = "En train d'arriver à Austerlitz ")))
            assertEquals(Outcome.Replied("reply1"), bot(mastodon).handleNotification("1"))
            assertEquals(listOf("departures Gare de Lyon"), rendered)
        }

    @Test
    fun `a reply mentions its author only`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "@#bob@evil.social")))
            val names = Attachment.Failure(HttpStatusCode.NotFound, "not found", notFound = "@bob@evil.social")
            bot(mastodon, attachment = names).handleNotification("1")
            // the request, then the names given by the timetables
            mastodon.notifications["2"] = MockMastodon.mention("2", "Lyon")
            bot(mastodon, attachment = names).handleNotification("2")
            val texts = mastodon.posted.indices.map { posted(mastodon, it).getValue("status").jsonPrimitive.content }
            assertEquals(2, texts.size)
            texts.forEach {
                assertTrue(it.startsWith("@alice@other.social "), it)
                assertEquals(2, it.count { char -> char == '@' }, it)
            }
            assertTrue("\uFF20bob\uFF20evil.social" in texts[1], texts[1])
        }

    @Test
    fun `a direct message is answered directly, a result without image with its text`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("2" to MockMastodon.mention("2", "Lille → Paris", visibility = "direct")))
            bot(mastodon, attachment = Attachment.Text("Lille → Paris\n08:00 → 09:02 TGV")).handleNotification("2")
            assertEquals(listOf("journey Lille → Paris"), rendered)
            val status = posted(mastodon)
            assertEquals("direct", status.getValue("visibility").jsonPrimitive.content)
            assertEquals(null, status["media_ids"])
            assertTrue("08:00 → 09:02 TGV" in status.getValue("status").jsonPrimitive.content)
            assertTrue(mastodon.requests.none { it.url.encodedPath == "/api/v2/media" })
        }

    @Test
    fun `a mention is answered once, whether by a push or by the sweep`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            val store = InMemoryBotStore()
            val bot = bot(mastodon, store)
            assertEquals(Outcome.Replied("reply1"), bot.handleNotification("3"))
            assertEquals(Outcome.Ignored("already handled"), bot.handleNotification("3"))
            // answered: dismissed, the sweep no longer sees it
            assertEquals(emptyList(), bot.sweep())
            mastodon.notifications["4"] = MockMastodon.mention("4", "Lille")
            assertEquals(listOf<Outcome>(Outcome.Replied("reply2")), bot.sweep())
            assertEquals(2, mastodon.posted.size)
            assertEquals(emptyMap(), mastodon.notifications)
            val sweep = mastodon.requests.last { it.url.encodedPath == "/api/v1/notifications" }.url.parameters
            assertEquals("mention", sweep["types[]"] ?: sweep["types"])
        }

    @Test
    fun `the mentions of bots, of the bot itself and other notifications are ignored`() =
        runBlocking {
            val mastodon =
                MockMastodon(
                    mutableMapOf(
                        "5" to MockMastodon.mention("5", "Lyon", author = MockMastodon.account("other", "otherbot", bot = true)),
                        "6" to MockMastodon.mention("6", "Lyon", author = MockMastodon.account("bot", "errance")),
                        "7" to MockMastodon.mention("7", "Lyon").replace("\"type\": \"mention\"", "\"type\": \"favourite\""),
                    ),
                )
            val bot = bot(mastodon)
            assertEquals(Outcome.Ignored("a bot"), bot.handleNotification("5"))
            assertEquals(Outcome.Ignored("the bot itself"), bot.handleNotification("6"))
            assertEquals(Outcome.Ignored("not a mention"), bot.handleNotification("7"))
            assertEquals(emptyList(), mastodon.posted)
        }

    @Test
    fun `an account asking too much is told once, then ignored`() =
        runBlocking {
            val mastodon = MockMastodon((1..4).associate { "$it" to MockMastodon.mention("$it", "Lyon") }.toMutableMap())
            val bot = bot(mastodon, limits = MastodonBot.Limits(requestsPerHour = 2))
            val outcomes = (1..4).map { bot.handleNotification("$it") }
            assertEquals(listOf(Outcome.Replied("reply1"), Outcome.Replied("reply2"), Outcome.Replied("reply3"), Outcome.Ignored("too many requests")), outcomes)
            assertTrue(posted(mastodon, 2).getValue("status").jsonPrimitive.content.endsWith("Trop de demandes pour l'instant : réessayez dans une heure."))
        }

    @Test
    fun `a reply that cannot be posted is given back, to be tried again`() =
        runBlocking {
            val failing =
                MockMastodon(mutableMapOf("8" to MockMastodon.mention("8", "Lyon"))) { request ->
                    if (request.url.encodedPath == "/api/v2/media") {
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val store = InMemoryBotStore()
            val outcome = bot(failing, store).handleNotification("8")
            assertTrue(outcome is Outcome.Failed, outcome.toString())
            assertTrue("8" in failing.notifications, "not dismissed")
            assertTrue(store.claim("notif#test#8", Duration.ofDays(1)))
            assertEquals(Outcome.Failed("Failed to read notification 404: Record not found"), bot(failing).handleNotification("404"))
        }

    @Test
    fun `beyond the images of a window, the result is replied as text`() =
        runBlocking {
            val mastodon = MockMastodon((1..3).associate { "$it" to MockMastodon.mention("$it", "Lyon", author = MockMastodon.account("a$it", "user$it")) }.toMutableMap())
            val bot = bot(mastodon, limits = MastodonBot.Limits(imagesPerWindow = 2))
            (1..3).forEach { bot.handleNotification("$it") }
            assertEquals(listOf(true, true, false), (0..2).map { "media_ids" in posted(mastodon, it) })
            val text = posted(mastodon, 2).getValue("status").jsonPrimitive.content
            assertTrue(text.startsWith("@user3 Départs · Lyon\n08:00 TGV\nhttps://errance.example.org/v/departures"), text)
            assertEquals(2, mastodon.requests.count { it.url.encodedPath == "/api/v2/media" })
        }

    @Test
    fun `a mention ending with ,T is replied as text, its image neither drawn nor counted`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "Lyon,D,T"), "2" to MockMastodon.mention("2", "Lyon")))
            val bot = bot(mastodon, limits = MastodonBot.Limits(imagesPerWindow = 1))
            bot.handleNotification("1")
            bot.handleNotification("2")
            assertEquals(listOf(false, true), (0..1).map { "media_ids" in posted(mastodon, it) })
            val text = posted(mastodon, 0).getValue("status").jsonPrimitive.content
            assertTrue(text.startsWith("@alice@other.social Départs · Lyon\n08:00 TGV\nhttps://errance.example.org/v/departures"), text)
            assertEquals(listOf("departures Lyon", "departures Lyon"), rendered)
            assertEquals(1, mastodon.requests.count { it.url.encodedPath == "/api/v2/media" })
        }

    @Test
    fun `a mention ending with ,I is replied with its image, the others of the account as text`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "Lyon,D,I"), "2" to MockMastodon.mention("2", "Lyon")))
            val bot = bot(mastodon, images = false)
            bot.handleNotification("1")
            bot.handleNotification("2")
            assertEquals(listOf(true, false), (0..1).map { "media_ids" in posted(mastodon, it) })
            assertEquals(listOf("departures Lyon", "departures Lyon"), rendered)
        }

    @Test
    fun `an account replied as text by default, with images after its image, as text again after its texte`() =
        runBlocking {
            val bob = MockMastodon.account("b", "bob")
            val mentions = listOf("Lyon", "/image", "Lyon", "Lyon", "/texte", "Lyon")
            val mastodon =
                MockMastodon(
                    (mentions.mapIndexed { index, text -> "${index + 1}" to MockMastodon.mention("${index + 1}", text, author = bob) } +
                        ("9" to MockMastodon.mention("9", "Lyon", author = MockMastodon.account("e", "eve")))).toMap().toMutableMap(),
                )
            val bot = bot(mastodon, limits = MastodonBot.Limits(imagesPerWindow = 100), images = false)
            (1..mentions.size).forEach { bot.handleNotification("$it") }
            bot.handleNotification("9")
            val statuses = (0..6).map { posted(mastodon, it) }
            assertEquals("@bob ${fr.messages.imagesOn}", statuses[1].getValue("status").jsonPrimitive.content)
            assertEquals("@bob ${fr.messages.imagesOff}", statuses[4].getValue("status").jsonPrimitive.content)
            assertEquals(listOf(false, false, true, true, false, false, false), statuses.map { "media_ids" in it })
        }

    @Test
    fun `a mention whose reply failed is answered by the next sweep`() =
        runBlocking {
            var mediaDown = true
            val mastodon =
                MockMastodon(mutableMapOf("8" to MockMastodon.mention("8", "Lyon"))) { request ->
                    if (request.url.encodedPath == "/api/v2/media" && mediaDown) {
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val bot = bot(mastodon)
            assertTrue(bot.handleNotification("8") is Outcome.Failed)
            mediaDown = false
            assertEquals(listOf<Outcome>(Outcome.Replied("reply1")), bot.sweep())
            assertEquals(emptyMap(), mastodon.notifications)
        }

    @Test
    fun `a failure out of the reply gives the mention back`() =
        runBlocking {
            val mastodon = MockMastodon(mutableMapOf("9" to MockMastodon.mention("9", "Lyon")))
            val store =
                object : BotStore by InMemoryBotStore() {
                    override suspend fun increment(key: String, ttl: Duration, delta: Long): Long = error("store down")
                }
            assertEquals(Outcome.Failed("store down"), bot(mastodon, store).handleNotification("9"))
            assertTrue(store.claim("notif#test#9", Duration.ofDays(1)), "given back")
            assertTrue("9" in mastodon.notifications, "not dismissed")
        }

    @Test
    fun `the sweep dismisses without answer the mentions too old, and reads every page`() =
        runBlocking {
            val mastodon =
                MockMastodon(
                    (1..45).associate { id ->
                        val createdAt = if (id == 1) "2026-12-10T07:00:00Z" else "2026-12-10T09:30:00Z"
                        "$id" to MockMastodon.mention("$id", "Lyon", author = MockMastodon.account("a$id", "user$id"), createdAt = createdAt)
                    }.toMutableMap(),
                )
            val outcomes = bot(mastodon, limits = MastodonBot.Limits(imagesPerWindow = 100)).sweep()
            assertEquals(45, outcomes.size)
            assertEquals(Outcome.Ignored("too old"), outcomes.first())
            assertEquals(44, outcomes.count { it is Outcome.Replied })
            assertEquals(emptyMap(), mastodon.notifications)
            assertEquals(listOf(null, "6"), mastodon.requests.filter { it.url.encodedPath == "/api/v1/notifications" }.map { it.url.parameters["max_id"] })
        }

    @Test
    fun `an image that could not be posted is not counted in the window`() =
        runBlocking {
            var mediaDown = true
            val mastodon =
                MockMastodon((1..2).associate { "$it" to MockMastodon.mention("$it", "Lyon", author = MockMastodon.account("a$it", "user$it")) }.toMutableMap()) { request ->
                    if (request.url.encodedPath == "/api/v2/media" && mediaDown) {
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val bot = bot(mastodon, limits = MastodonBot.Limits(imagesPerWindow = 1))
            assertTrue(bot.handleNotification("1") is Outcome.Failed)
            mediaDown = false
            bot.handleNotification("2")
            assertTrue("media_ids" in posted(mastodon), "posted with its image")
        }

    @Test
    fun `the tries of a reply that failed count once for its author`() =
        runBlocking {
            var statusesDown = true
            val mastodon =
                MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "Lyon"))) { request ->
                    if (request.url.encodedPath == "/api/v2/media" && statusesDown) {
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val bot = bot(mastodon, limits = MastodonBot.Limits(requestsPerHour = 1))
            repeat(3) { assertTrue(bot.sweep().single() is Outcome.Failed) }
            statusesDown = false
            assertEquals(listOf<Outcome>(Outcome.Replied("reply1")), bot.sweep())
            assertTrue("media_ids" in posted(mastodon), "the reply, not the notice of too many requests")
        }

    @Test
    fun `the bots sharing a limit answer that many mentions an hour together, each answer told`() =
        runBlocking {
            val store = InMemoryBotStore()
            val shared = MastodonBot.Limits(requestsPerHour = 10, shared = MastodonBot.Shared("self-service", 2))
            val first = MockMastodon((1..2).associate { "$it" to MockMastodon.mention("$it", "Lyon") }.toMutableMap())
            val second = MockMastodon(mutableMapOf("3" to MockMastodon.mention("3", "Lyon")))
            var answers = 0
            val bot = bot(first, store, limits = shared, replied = { answers++ })
            assertEquals(listOf(Outcome.Replied("reply1"), Outcome.Replied("reply2")), (1..2).map { bot.handleNotification("$it") })
            assertEquals(Outcome.Ignored("shared limit"), bot(second, store, limits = shared).handleNotification("3"))
            assertEquals(2, answers)
            // the bots without the shared limit not counted
            assertEquals(Outcome.Replied("reply1"), bot(MockMastodon(mutableMapOf("4" to MockMastodon.mention("4", "Lyon"))), store).handleNotification("4"))
        }

    @Test
    fun `a reply not posted gives back its place in the shared limit`() =
        runBlocking<Unit> {
            val store = InMemoryBotStore()
            val shared = MastodonBot.Limits(requestsPerHour = 10, shared = MastodonBot.Shared("self-service", 1))
            var mediaDown = true
            val failing =
                MockMastodon(mutableMapOf("1" to MockMastodon.mention("1", "Lyon"))) { request ->
                    if (request.url.encodedPath == "/api/v2/media" && mediaDown) {
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val bot = bot(failing, store, limits = shared)
            assertTrue(bot.handleNotification("1") is Outcome.Failed)
            mediaDown = false
            assertEquals(Outcome.Replied("reply1"), bot.handleNotification("1"))
        }
}
