package org.litote.motis.mastodon

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.MastodonBot.Outcome
import org.litote.motis.mcp.render.SharedImages.Attachment
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MastodonBotTest {
    private val png = byteArrayOf(1, 2, 3)
    private val rendered = mutableListOf<String>()

    private fun bot(
        mastodon: MockMastodon,
        store: BotStore = InMemoryBotStore(),
        attachment: Attachment = Attachment.Image(png, "Départs · Gare de Lyon\n08:00 TGV"),
        limits: MastodonBot.Limits = MastodonBot.Limits(requestsPerHour = 10),
    ): MastodonBot {
        val responder =
            BotResponder(
                { view, parameters -> rendered += "$view ${parameters["stop"] ?: "${parameters["from"]} → ${parameters["to"]}"}"; attachment },
                publicUrl = "https://errance.example.org",
                zone = ZoneId.of("Europe/Paris"),
                clock = { Instant.parse("2026-12-10T10:00:00Z") },
            )
        return MastodonBot(
            "test",
            ReadSdk(mastodon.config),
            SendSdk(mastodon.config),
            responder,
            store,
            limits = limits,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC),
        )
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
            assertTrue(text.startsWith("@alice@other.social Départs · Gare de Lyon\nhttps://errance.example.org/v/departures?stop=Gare+de+Lyon"), text)
            assertTrue(mastodon.requests.any { it.url.encodedPath == "/api/v1/notifications/1/dismiss" && it.method == HttpMethod.Post })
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
            // the first sweep notes the last mention, without answering the older ones
            assertEquals(emptyList(), bot.sweep())
            mastodon.notifications["4"] = MockMastodon.mention("4", "Lille")
            assertEquals(listOf<Outcome>(Outcome.Replied("reply2")), bot.sweep())
            assertEquals(2, mastodon.posted.size)
            val sweep = mastodon.requests.last { it.url.encodedPath == "/api/v1/notifications" }.url.parameters
            assertEquals("3", sweep["since_id"])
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
                        respond("""{"error":"Service unavailable"}""", HttpStatusCode.ServiceUnavailable, io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
                    } else {
                        null
                    }
                }
            val store = InMemoryBotStore()
            val outcome = bot(failing, store).handleNotification("8")
            assertTrue(outcome is Outcome.Failed, outcome.toString())
            assertTrue(store.claim("notif#test#8", java.time.Duration.ofDays(1)))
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
}
