package org.litote.motis.mastodon

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import java.net.InetAddress
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelfServiceTest {
    /** A Mastodon server `piaille.fr`, its account `transports` (id `42`) a bot unless [bot] is false. */
    private inner class Server {
        var version: String = "4.4.2"
        var bot: Boolean = true
        var accountId: String = "42"
        var tokenStatus: HttpStatusCode = HttpStatusCode.OK
        var credentialsStatus: HttpStatusCode = HttpStatusCode.OK
        var operatorStatus: HttpStatusCode = HttpStatusCode.OK
        var instance: String? = null
        var slow: String? = null
        var domain: String = "piaille.fr"
        val apps: MutableList<Parameters> = mutableListOf()
        val tokens: MutableList<Parameters> = mutableListOf()
        val revoked: MutableList<String> = mutableListOf()
        val revokedBy: MutableList<String> = mutableListOf()
        val unsubscribed: MutableList<String> = mutableListOf()
        val requests: MutableList<HttpRequestData> = mutableListOf()
        private var issued: Int = 0

        private fun MockRequestHandleScope.json(content: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData =
            respond(content, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

        private fun form(request: HttpRequestData): Parameters =
            parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())

        val http: HttpClient =
            HttpClient(
                MockEngine { request ->
                    requests += request
                    if (request.url.encodedPath == slow) delay(5_000)
                    if (request.url.host == "redirected.example" && request.url.encodedPath == "/.well-known/webfinger") {
                        return@MockEngine respond(
                            "",
                            HttpStatusCode.MovedPermanently,
                            headersOf(HttpHeaders.Location, "https://example.com/.well-known/webfinger?resource=acct:transports@example.com"),
                        )
                    }
                    if (request.url.host == "example.com" && request.url.encodedPath == "/.well-known/webfinger") {
                        return@MockEngine if (request.url.parameters["resource"] in setOf("acct:transports@example.com", "acct:transports@redirected.example")) {
                            json("""{"subject":"acct:transports@example.com","links":[{"rel":"self","type":"application/activity+json","href":"https://piaille.fr/users/transports"}]}""")
                        } else {
                            json("{}", HttpStatusCode.NotFound)
                        }
                    }
                    if (request.url.host != "piaille.fr") return@MockEngine json("{}", HttpStatusCode.NotFound)
                    when (request.url.encodedPath) {
                        "/api/v2/instance" -> json(instance ?: """{"domain":"$domain","version":"$version"}""")
                        "/api/v1/apps" -> {
                            apps += form(request)
                            json("""{"id":"1","name":"Errance","client_id":"cid${apps.size}","client_secret":"csecret${apps.size}"}""")
                        }
                        "/api/v1/push/subscription" -> {
                            unsubscribed += request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ").orEmpty()
                            json("{}")
                        }
                        "/oauth/token" -> {
                            tokens += form(request)
                            json("""{"access_token":"token${++issued}","token_type":"Bearer","scope":"x"}""", tokenStatus)
                        }
                        "/oauth/revoke" -> {
                            revoked += form(request)["token"].orEmpty()
                            revokedBy += form(request)["client_id"].orEmpty()
                            json("{}")
                        }
                        "/api/v1/accounts/verify_credentials" -> {
                            val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
                            // the token of the bot of the operator
                            if (token == "operator") {
                                json("""{"id":"7","username":"errance","bot":true}""", operatorStatus)
                            } else {
                                json("""{"id":"$accountId","username":"transports","bot":$bot}""", credentialsStatus)
                            }
                        }
                        else -> json("{}", HttpStatusCode.NotFound)
                    }
                },
            ) { followRedirects = false }
    }

    private val server: Server = Server()
    private val written: MutableMap<String, BotConfig> = mutableMapOf()
    private val manual: MutableList<BotConfig> = mutableListOf()
    private val enrolled: MutableList<String> = mutableListOf()
    private val reloaded: MutableList<String> = mutableListOf()
    private var writeFails: Boolean = false
    private val store: InMemoryInstallStore = InMemoryInstallStore()

    private fun config(id: String, server: String, token: String, endpoint: String, account: String? = null): BotConfig =
        BotConfig(id, server, token, "private", "p256dh", "auth", "serverKey", endpoint, account)

    private fun selfService(max: Int = 50, addresses: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("203.0.113.7")) }): SelfService =
        SelfService(
            http = server.http,
            configs = BotConfigs { manual + written.values },
            writer = {
                check(!writeFails) { "SSM down" }
                written[it.id] = it
            },
            store = store,
            publicUrl = "https://errance.example.org",
            maxBots = max,
            resolve = addresses,
            enroll = { id, host, token, endpoint ->
                enrolled += endpoint
                config(id, host, token, endpoint)
            },
            installed = { reloaded += it.id },
            stepTimeout = java.time.Duration.ofMillis(500),
        )

    private fun query(location: String): Parameters = Url(location).parameters

    /** The two steps, the authorisation given: the outcome of the return. */
    private suspend fun SelfService.install(input: String = "piaille.fr"): SelfService.Outcome {
        val authorize = assertIs<SelfService.Outcome.Authorize>(start(input))
        return finish("code", query(authorize.location)["state"], null, "https://bot.example.org/bot/push/")
    }

    @Test
    fun `the first step sends to the authorisation page of the server, the login asked again, with PKCE`() =
        runBlocking {
            val service = selfService()
            val authorize = assertIs<SelfService.Outcome.Authorize>(service.start(" https://Piaille.fr/@me "))
            val url = Url(authorize.location)
            assertEquals("piaille.fr", url.host)
            assertEquals("/oauth/authorize", url.encodedPath)
            val query = url.parameters
            assertEquals("cid1", query["client_id"])
            assertEquals("code", query["response_type"])
            assertEquals("https://errance.example.org/bot/install/callback", query["redirect_uri"])
            assertEquals(SelfService.SCOPES, query["scope"])
            assertEquals("S256", query["code_challenge_method"])
            assertEquals("true", query["force_login"])
            assertEquals(1, server.apps.size)
            assertEquals("https://errance.example.org/bot/install/callback", server.apps.single()["redirect_uris"])

            // its application registered once
            service.start("piaille.fr")
            assertEquals(1, server.apps.size)

            // the verifier sent with the code is the one of the challenge
            service.finish("code", query["state"], null, "https://bot.example.org/bot/push/")
            val verifier = server.tokens.single()["code_verifier"].orEmpty()
            val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
            assertEquals(query["code_challenge"], challenge)
        }

    @Test
    fun `an account marked as a bot is enrolled under a random id, its configuration written`() =
        runBlocking {
            val installed = assertIs<SelfService.Outcome.Installed>(selfService().install())
            assertEquals("@transports@piaille.fr", installed.account)
            assertEquals("https://errance.example.org/v/bot-install", installed.location.substringBefore('?'))
            assertEquals("@transports@piaille.fr", query(installed.location)["installed"])

            val config = written.values.single()
            assertTrue(Regex("s-[a-z2-7]{20}").matches(config.id))
            assertEquals("piaille.fr", config.server)
            assertEquals("token1", config.token)
            assertEquals("42", config.account)
            assertEquals("cid1", config.clientId)
            assertEquals("csecret1", config.clientSecret)
            assertEquals(listOf("https://bot.example.org/bot/push/${config.id}"), enrolled)
            assertEquals(listOf(config.id), reloaded)
            assertEquals(emptyList(), server.revoked)
        }

    @Test
    fun `an account installed again keeps its id, its previous token revoked`() =
        runBlocking {
            val service = selfService()
            service.install()
            val id = written.keys.single()
            assertIs<SelfService.Outcome.Installed>(service.install())

            assertEquals(setOf(id), written.keys)
            assertEquals("token2", written.getValue(id).token)
            assertEquals(listOf("token1"), server.revoked)
        }

    @Test
    fun `an account not marked as a bot is refused, its token revoked`() =
        runBlocking {
            server.bot = false
            val refused = assertIs<SelfService.Outcome.Refused>(selfService().install())
            assertEquals(SelfService.Refusal.NOT_BOT, refused.refusal)
            assertEquals("not-bot", query(refused.location)["error"])
            assertEquals(emptyMap(), written)
            assertEquals(listOf("token1"), server.revoked)
        }

    @Test
    fun `an account answered by a bot of the operator is refused, its token revoked`() =
        runBlocking {
            manual += config("errance", "piaille.fr", "operator", "https://bot.example.org/bot/push/errance")
            server.accountId = "7"
            val refused = assertIs<SelfService.Outcome.Refused>(selfService().install())
            assertEquals(SelfService.Refusal.OPERATOR, refused.refusal)
            assertEquals(listOf("token1"), server.revoked)
        }

    @Test
    fun `beyond the most bots, the installation is refused, before or after the authorisation`() =
        runBlocking {
            val service = selfService(max = 1)
            service.install()
            // installed again: no bot more
            assertIs<SelfService.Outcome.Installed>(service.install())
            server.accountId = "43"
            assertEquals(SelfService.Refusal.FULL, assertIs<SelfService.Outcome.Refused>(service.install()).refusal)
            assertEquals(listOf("token1", "token3"), server.revoked)
            server.revoked.clear()

            // a bot of the operator does not count
            manual += config("errance", "other.social", "operator", "https://bot.example.org/bot/push/errance")
            written.clear()
            val authorize = assertIs<SelfService.Outcome.Authorize>(service.start("piaille.fr"))
            written["s-other"] = config("s-other", "other.social", "t", "e", "1")
            val refused = service.finish("code", query(authorize.location)["state"], null, "https://bot.example.org/bot/push/")
            assertEquals(SelfService.Refusal.FULL, assertIs<SelfService.Outcome.Refused>(refused).refusal)
            assertEquals(listOf("token4"), server.revoked)
        }

    @Test
    fun `an authorisation is used once, refused or expired otherwise`() =
        runBlocking {
            val service = selfService()
            val state = query(assertIs<SelfService.Outcome.Authorize>(service.start("piaille.fr")).location)["state"]
            assertIs<SelfService.Outcome.Installed>(service.finish("code", state, null, "https://b/bot/push/"))
            assertEquals(SelfService.Refusal.EXPIRED, assertIs<SelfService.Outcome.Refused>(service.finish("code", state, null, "https://b/bot/push/")).refusal)
            assertEquals(SelfService.Refusal.EXPIRED, assertIs<SelfService.Outcome.Refused>(service.finish("code", "made-up", null, "https://b/bot/push/")).refusal)
            assertEquals(SelfService.Refusal.EXPIRED, assertIs<SelfService.Outcome.Refused>(service.finish("code", null, null, "https://b/bot/push/")).refusal)

            val denied = query(assertIs<SelfService.Outcome.Authorize>(service.start("piaille.fr")).location)["state"]
            assertEquals(SelfService.Refusal.DENIED, assertIs<SelfService.Outcome.Refused>(service.finish(null, denied, "access_denied", "https://b/bot/push/")).refusal)
        }

    @Test
    fun `a server that is not a public Mastodon 4_4 or later is refused, without calling a private address`() =
        runBlocking {
            val service = selfService()
            listOf("", "localhost", "127.0.0.1", "10.0.0.1:443", "[::1]", "piaille", "piaille.fr:8080", "a_b.fr").forEach {
                assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(service.start(it)).refusal, it)
            }
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(service.start("unknown.example")).refusal)

            val private = selfService(addresses = { listOf(InetAddress.getByName("203.0.113.7"), InetAddress.getByName("192.168.1.2")) })
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(private.start("piaille.fr")).refusal)
            val unresolved = selfService(addresses = { throw java.net.UnknownHostException(it) })
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(unresolved.start("piaille.fr")).refusal)
            assertFalse(server.requests.any { it.url.host != "piaille.fr" && it.url.host != "unknown.example" })

            server.version = "4.3.1"
            assertEquals(SelfService.Refusal.VERSION, assertIs<SelfService.Outcome.Refused>(service.start("piaille.fr")).refusal)
        }

    @Test
    fun `a failure of the server is refused as failed`() =
        runBlocking {
            server.tokenStatus = HttpStatusCode.InternalServerError
            val refused = assertIs<SelfService.Outcome.Refused>(selfService().install())
            assertEquals(SelfService.Refusal.FAILED, refused.refusal)
            assertEquals(emptyMap(), written)
        }

    @Test
    fun `the hosts, versions and addresses accepted`() =
        runBlocking {
            val service = selfService()
            assertEquals("piaille.fr", service.publicHost("@me@Piaille.fr"))
            assertEquals("piaille.fr", service.publicHost("me@piaille.fr"))
            assertEquals("xn--bcher-kva.example", service.publicHost("https://xn--bcher-kva.example/"))
            assertNull(service.publicHost("1.2.3.4"))

            assertTrue(SelfService.supported("4.4.0"))
            assertTrue(SelfService.supported("4.5.0-beta.1"))
            assertTrue(SelfService.supported("4.4.3+glitch"))
            assertTrue(SelfService.supported("5.0.0"))
            assertFalse(SelfService.supported("4.3.9"))
            assertFalse(SelfService.supported("3.5.0"))
            assertFalse(SelfService.supported(""))

            listOf("203.0.113.7", "2001:db8::1", "8.8.8.8").forEach { assertTrue(SelfService.public(InetAddress.getByName(it)), it) }
            listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1", "224.0.0.1", "255.255.255.255")
                .forEach { assertFalse(SelfService.public(InetAddress.getByName(it)), it) }
        }

    @Test
    fun `the values of the installation in memory expire and are taken once`() =
        runBlocking {
            val store = InMemoryInstallStore()
            store.put("a", "1", java.time.Duration.ofMinutes(1))
            assertEquals("1", store.get("a"))
            assertEquals("1", store.take("a"))
            assertNull(store.take("a"))
            store.put("b", "2", java.time.Duration.ZERO)
            assertNull(store.get("b"))
        }

    @Test
    fun `a token is revoked when the installation fails after it, its subscription removed once made`() =
        runBlocking {
            writeFails = true
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().install()).refusal)
            assertEquals(listOf("token1"), server.revoked)
            assertEquals(listOf("token1"), server.unsubscribed)

            writeFails = false
            server.credentialsStatus = HttpStatusCode.InternalServerError
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().install()).refusal)
            assertEquals(listOf("token1", "token2"), server.revoked)
            assertEquals(listOf("token1"), server.unsubscribed)
            assertEquals(emptyMap(), written)
        }

    @Test
    fun `a token is revoked by the application that issued it, and exchanged with the one it was asked for`() =
        runBlocking {
            val service = selfService()
            service.install()
            // the application of the server registered again (lost), between the two steps of the next installation
            val state = query(assertIs<SelfService.Outcome.Authorize>(service.start("piaille.fr")).location)["state"]
            store.take("install#app#piaille.fr#https://errance.example.org/bot/install/callback")
            service.start("piaille.fr")
            assertEquals(2, server.apps.size)

            assertIs<SelfService.Outcome.Installed>(service.finish("code", state, null, "https://bot.example.org/bot/push/"))
            assertEquals("cid1", server.tokens.last()["client_id"])
            assertEquals(listOf("token1"), server.revoked)
            assertEquals(listOf("cid1"), server.revokedBy)

            // installed again with the new application: the previous token revoked by the one that issued it
            assertIs<SelfService.Outcome.Installed>(service.install())
            assertEquals("cid2", server.tokens.last()["client_id"])
            assertEquals("cid2", written.values.single().clientId)
            assertEquals(listOf("token1", "token2"), server.revoked)
            assertEquals(listOf("cid1", "cid1"), server.revokedBy)
        }

    @Test
    fun `an account already being installed is not installed twice at once`() =
        runBlocking {
            store.claim("install#account#piaille.fr#42", java.time.Duration.ofMinutes(1))
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().install()).refusal)
            assertEquals(listOf("token1"), server.revoked)
            assertEquals(emptyMap(), written)

            store.release("install#account#piaille.fr#42")
            store.claim("install#new", java.time.Duration.ofMinutes(1))
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().install()).refusal)
            store.release("install#new")
            assertIs<SelfService.Outcome.Installed>(selfService().install())
            // the locks given back
            assertTrue(store.claim("install#account#piaille.fr#42", java.time.Duration.ofMinutes(1)))
            assertTrue(store.claim("install#new", java.time.Duration.ofMinutes(1)))
        }

    @Test
    fun `an account is refused when a bot of the operator on its server cannot tell its own`() =
        runBlocking {
            manual += config("errance", "piaille.fr", "operator", "https://bot.example.org/bot/push/errance")
            server.operatorStatus = HttpStatusCode.ServiceUnavailable
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().install()).refusal)
            assertEquals(listOf("token1"), server.revoked)
        }

    @Test
    fun `a response of a server beyond its largest size is not read`() =
        runBlocking {
            server.instance = """{"version":"4.4.0","padding":"${"x".repeat(SelfService.MAX_BODY)}"}"""
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(selfService().start("piaille.fr")).refusal)
        }

    @Test
    fun `an account typed on a domain whose Mastodon runs on another is installed there, found by WebFinger`() =
        runBlocking {
            server.domain = "example.com"
            val authorize = assertIs<SelfService.Outcome.Authorize>(selfService().start("@transports@example.com"))
            assertEquals("piaille.fr", Url(authorize.location).host)
            // the account told by the domain of its accounts
            val installed = assertIs<SelfService.Outcome.Installed>(selfService().install("@transports@example.com"))
            assertEquals("@transports@example.com", installed.account)
            // WebFinger redirected (the setup Mastodon documents), the host of the redirect checked, not followed
            assertEquals("piaille.fr", Url(assertIs<SelfService.Outcome.Authorize>(selfService().start("@transports@redirected.example")).location).host)
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(selfService().start("@other@example.com")).refusal)
            assertEquals(SelfService.Refusal.SERVER, assertIs<SelfService.Outcome.Refused>(selfService().start("example.com")).refusal)
        }

    @Test
    fun `a server too slow fails the step, the token given revoked`() =
        runBlocking {
            server.slow = "/api/v2/instance"
            assertEquals(SelfService.Refusal.FAILED, assertIs<SelfService.Outcome.Refused>(selfService().start("piaille.fr")).refusal)

            server.slow = null
            val service = selfService()
            val state = query(assertIs<SelfService.Outcome.Authorize>(service.start("piaille.fr")).location)["state"]
            server.slow = "/api/v1/accounts/verify_credentials"
            assertEquals(
                SelfService.Refusal.FAILED,
                assertIs<SelfService.Outcome.Refused>(service.finish("code", state, null, "https://bot.example.org/bot/push/")).refusal,
            )
            assertEquals(listOf("token1"), server.revoked)
            assertEquals(emptyMap(), written)
            // the locks given back
            assertTrue(store.claim("install#new", java.time.Duration.ofMinutes(1)))
        }

    @Test
    fun `the addresses that are not public, IPv6 ones carrying them included, are refused`() {
        fun public(address: String): Boolean = SelfService.public(InetAddress.getByName(address))
        listOf("203.0.113.7", "2a01:4f8::1", "64:ff9b::cb00:7107", "2002:cb00:7107::1").forEach { assertTrue(public(it), it) }
        listOf(
            "10.0.0.1", "127.0.0.1", "169.254.169.254", "100.64.0.1", "192.0.0.8", "198.18.0.1", "0.1.2.3", "240.0.0.1",
            "::1", "fd00::1", "fe80::1", "64:ff9b::a00:1", "64:ff9b:1::1", "2002:a00:1::1", "::a00:1", "2001:0:4136:e378::1",
        ).forEach { assertFalse(public(it), it) }
    }

    @Test
    fun `beyond the most bots of a server, a new bot of that server is refused`() =
        runBlocking<Unit> {
            (1..SelfService.MAX_PER_SERVER).forEach { written["s-$it"] = config("s-$it", "piaille.fr", "t", "e", "other$it") }
            written["s-x"] = config("s-x", "other.social", "t", "e", "1")
            val refused = assertIs<SelfService.Outcome.Refused>(selfService().install())
            assertEquals(SelfService.Refusal.SERVER_FULL, refused.refusal)
            assertEquals(listOf("token1"), server.revoked)
            // one of them installed again: no bot more
            server.accountId = "other1"
            assertIs<SelfService.Outcome.Installed>(selfService().install())
        }
}
