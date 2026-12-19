package org.litote.motis.mastodon

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.litote.mastodon.ktor.sdk.api.client.ClientConfiguration

/**
 * A Mastodon server answering the requests of the SDK: the bot account `errance` (id `bot`), and mentions of `alice`.
 * Records the requests, and the statuses posted; a notification dismissed is removed.
 */
class MockMastodon(
    /** The notifications not dismissed, by id. */
    val notifications: MutableMap<String, String> = mutableMapOf(),
    /** The JSON of the client. */
    private val json: Json = Json { ignoreUnknownKeys = true; coerceInputValues = true },
    private val override: (suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData?)? = null,
) {
    val requests: MutableList<HttpRequestData> = mutableListOf()

    /** The JSON bodies of the statuses posted. */
    val posted: MutableList<String> = mutableListOf()

    val config: ClientConfiguration by lazy {
        val client =
            HttpClient(
                MockEngine { request ->
                    requests += request
                    override?.invoke(this, request) ?: route(request)
                },
            ) {
                install(ContentNegotiation) { json(json) }
                defaultRequest { url("https://example.social/") }
            }
        ClientConfiguration(baseUrl = "https://example.social/", client = client, json = json)
    }

    private fun MockRequestHandleScope.json(content: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(content, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.route(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath
        return when {
            path == "/api/v1/accounts/verify_credentials" -> json(BOT_CREDENTIALS)
            path == "/api/v1/notifications" -> {
                // the newest first, after since_id and before max_id (numeric ids)
                val since = request.url.parameters["since_id"]?.toLong() ?: Long.MIN_VALUE
                val max = request.url.parameters["max_id"]?.toLong() ?: Long.MAX_VALUE
                val limit = request.url.parameters["limit"]?.toInt() ?: 40
                val page = notifications.entries.filter { it.key.toLong() in (since + 1) until max }.sortedByDescending { it.key.toLong() }.take(limit)
                json("[" + page.joinToString(",") { it.value } + "]")
            }
            path.endsWith("/dismiss") -> {
                notifications.remove(path.removeSuffix("/dismiss").substringAfterLast('/'))
                json("{}")
            }
            path.startsWith("/api/v1/notifications/") ->
                notifications[path.substringAfterLast('/')]?.let { json(it) } ?: json("""{"error":"Record not found"}""", HttpStatusCode.NotFound)
            path == "/api/v2/media" -> json("""{"id": "media1", "type": "image", "url": "https://files.example.social/media1.png"}""")
            path == "/api/v1/statuses" && request.method == HttpMethod.Post -> {
                posted += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                json(status("reply${posted.size}", "", "public", account("bot", "errance", bot = true)))
            }
            else -> json("""{"error":"unexpected $path"}""", HttpStatusCode.NotFound)
        }
    }

    companion object {
        fun account(id: String, acct: String, bot: Boolean = false) =
            """
            {"id": "$id", "acct": "$acct", "username": "${acct.substringBefore('@')}", "avatar": "", "avatar_static": "",
             "bot": $bot, "created_at": "2024-01-01T00:00:00Z", "display_name": "", "emojis": [], "fields": [],
             "followers_count": 0, "following_count": 0, "group": false, "header": "", "header_static": "",
             "locked": false, "note": "", "statuses_count": 0, "uri": "https://example.social/users/$acct"}
            """.trimIndent()

        val BOT_CREDENTIALS: String =
            account("bot", "errance", bot = true).trimEnd().removeSuffix("}") +
                """, "role": {"id": "-99", "name": "", "color": "", "permissions": "0", "highlighted": false},
                "source": {"fields": [], "follow_requests_count": 0, "note": "", "privacy": "public", "sensitive": false}}"""

        fun status(id: String, content: String, visibility: String, account: String, language: String? = "fr", mentions: String = "[]") =
            """
            {"id": "$id", "content": ${JsonPrimitive(content)}, "created_at": "2026-12-10T10:00:00Z",
             "emojis": [], "favourites_count": 0, "media_attachments": [], "mentions": $mentions, "reblogs_count": 0,
             "replies_count": 0, "sensitive": false, "spoiler_text": "", "tags": [], "uri": "https://example.social/s/$id",
             "visibility": "$visibility", "language": ${language?.let { "\"$it\"" } ?: "null"}, "account": $account}
            """.trimIndent()

        fun mention(
            id: String,
            text: String,
            visibility: String = "public",
            author: String = account("alice", "alice@other.social"),
            language: String? = "fr",
            createdAt: String = "2026-12-10T10:00:00Z",
            before: String = "",
        ) =
            """{"id": "$id", "type": "mention", "created_at": "$createdAt", "account": $author,
               "status": ${status("s$id", "<p>$before<span class=\"h-card\"><a href=\"https://example.social/@errance\" class=\"u-url mention\">@<span>errance</span></a></span> $text</p>", visibility, author, language, BOT_MENTION)}}"""

        /** The mention of the bot in the `mentions` of a status. */
        const val BOT_MENTION: String = """[{"id": "bot", "username": "errance", "url": "https://example.social/@errance", "acct": "errance"}]"""
    }
}
