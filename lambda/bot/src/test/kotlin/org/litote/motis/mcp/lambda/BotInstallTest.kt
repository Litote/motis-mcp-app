package org.litote.motis.mcp.lambda

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfigs
import org.litote.motis.mastodon.BotStore
import org.litote.motis.mastodon.InMemoryBotStore
import org.litote.motis.mastodon.InMemoryInstallStore
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.SelfService
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BotInstallTest {
    private val endpoints: MutableList<String> = mutableListOf()
    private val written: MutableList<BotConfig> = mutableListOf()

    // a Mastodon server piaille.fr, its account a bot
    private val http: HttpClient =
        HttpClient(
            MockEngine { request ->
                val body =
                    when (request.url.encodedPath) {
                        "/api/v2/instance" -> """{"version":"4.4.0"}"""
                        "/api/v1/apps" -> """{"client_id":"cid","client_secret":"csecret"}"""
                        "/oauth/token" -> """{"access_token":"token"}"""
                        "/api/v1/accounts/verify_credentials" -> """{"id":"42","username":"transports","bot":true}"""
                        else -> "{}"
                    }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            },
        )

    private val service: SelfService =
        SelfService(
            http,
            BotConfigs { written },
            { written += it },
            InMemoryInstallStore(),
            "https://errance.example.org",
            maxBots = 50,
            resolve = { listOf(InetAddress.getByName("203.0.113.7")) },
            enroll = { id, server, token, endpoint ->
                endpoints += endpoint
                BotConfig(id, server, token, "private", "p256dh", "auth", "serverKey", endpoint)
            },
        )

    private val install: BotInstall = BotInstall(service, "s3cret", InMemoryBotStore(), perHour = 2)

    private fun event(
        method: String,
        path: String,
        query: String = "",
        body: String? = null,
        secret: String? = "s3cret",
        base64: Boolean = false,
        viewer: String = "198.51.100.10:46532",
    ): FunctionUrlEvent =
        FunctionUrlEvent(
            FunctionUrlEvent.RequestContext(FunctionUrlEvent.Http(method, path, "203.0.113.1"), domainName = "abc.lambda-url.eu-west-3.on.aws"),
            rawQueryString = query,
            headers = listOfNotNull(secret?.let { BOT_ORIGIN_SECRET_HEADER to it }, BOT_VIEWER_ADDRESS_HEADER to viewer).toMap(),
            body = body?.let { if (base64) Base64.getEncoder().encodeToString(it.encodeToByteArray()) else it },
            base64Encoded = base64,
        )

    private fun FunctionUrlResponse.location(): Url = Url(headers.getValue("location"))

    @Test
    fun `the other requests are not steps of the installation`() =
        runBlocking {
            assertNull(install.handle(event("POST", "/bot/push/errance")))
            assertNull(install.handle(event("GET", "/bot/install")))
            assertNull(install.handle(event("POST", "/bot/install/callback")))
        }

    @Test
    fun `a step not coming through CloudFront is forbidden`() =
        runBlocking {
            assertEquals(403, install.handle(event("POST", "/bot/install", body = "server=piaille.fr", secret = null))?.statusCode)
            assertEquals(403, install.handle(event("GET", "/bot/install/callback", secret = "other"))?.statusCode)
        }

    @Test
    fun `the form sends to the authorisation page of the server, and its return installs the bot on the endpoint of the function`() =
        runBlocking {
            val start = install.handle(event("POST", "/bot/install", body = "server=piaille.fr", base64 = true))!!
            assertEquals(303, start.statusCode)
            assertEquals("no-store", start.headers["cache-control"])
            val authorize = start.location()
            assertEquals("piaille.fr", authorize.host)

            val finish = install.handle(event("GET", "/bot/install/callback", query = "code=c&state=${authorize.parameters["state"]}"))!!
            assertEquals(303, finish.statusCode)
            assertEquals("@transports@piaille.fr", finish.location().parameters["installed"])
            val id = written.single().id
            assertEquals(listOf("https://abc.lambda-url.eu-west-3.on.aws/bot/push/$id"), endpoints)
        }

    @Test
    fun `a client starts a few installations an hour at most`() =
        runBlocking {
            repeat(2) { assertEquals("piaille.fr", install.handle(event("POST", "/bot/install", body = "server=piaille.fr"))!!.location().host) }
            assertEquals("rate", install.handle(event("POST", "/bot/install", body = "server=piaille.fr"))!!.location().parameters["error"])
            // another client
            assertEquals("piaille.fr", install.handle(event("POST", "/bot/install", body = "server=piaille.fr", viewer = "[2001:db8::1]:443"))!!.location().host)
        }

    @Test
    fun `a return without its authorisation, or not through the function URL, is refused`() =
        runBlocking {
            assertEquals("expired", install.handle(event("GET", "/bot/install/callback", query = "code=c&state=x"))!!.location().parameters["error"])
            val noHost =
                event("GET", "/bot/install/callback", query = "code=c&state=x").let { it.copy(requestContext = it.requestContext.copy(domainName = null)) }
            assertEquals("failed", install.handle(noHost)!!.location().parameters["error"])
        }

    @Test
    fun `the Lambda answers the steps of the installation before the pushes`() {
        val lambda = BotLambda(MastodonBots(emptyMap()), install)
        val response = lambdaJson.decodeFromString<FunctionUrlResponse>(lambda.handle(lambdaJson.encodeToString(event("POST", "/bot/install", body = "server=localhost"))))
        assertEquals(303, response.statusCode)
        assertEquals("server", response.location().parameters["error"])
        assertTrue(lambda.handle(lambdaJson.encodeToString(event("POST", "/bot/push/A"))).contains("404"))
    }

    @Test
    fun `the installation in self-service is read from the environment, off by default`() {
        val base = mapOf("MOTIS_BOT_TABLE" to "bots")
        assertNull(BotSettings.of(base).selfService)
        assertNull(BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE" to "false")).selfService)
        assertEquals(BotSettings.SELF_SERVICE_MAX, BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE" to "true")).selfService?.maxBots)
        val settings = BotSettings.of(base + mapOf("MOTIS_BOT_SELF_SERVICE" to " true ", "MOTIS_BOT_SELF_SERVICE_MAX" to "3", "MOTIS_ORIGIN_SECRET" to "s"))
        assertEquals(3, settings.selfService?.maxBots)
        assertEquals("s", settings.originSecret)
        assertNull(BotSettings.of(base + ("MOTIS_ORIGIN_SECRET" to " ")).originSecret)
        assertEquals(BotSettings.SELF_SERVICE_REQUESTS_PER_HOUR, BotSettings.of(base).selfServiceRequestsPerHour)
        assertEquals(100, BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE_REQUESTS_PER_HOUR" to "100")).selfServiceRequestsPerHour)
        assertEquals(BotSettings.SELF_SERVICE_REQUESTS_PER_HOUR, BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE_REQUESTS_PER_HOUR" to "0")).selfServiceRequestsPerHour)
    }

    @Test
    fun `the client of the rate limit is the IPv4 address, or the IPv6 network`() {
        assertEquals("198.51.100.10", BotInstall.client("198.51.100.10"))
        assertEquals("20010db800000001/64", BotInstall.client("[2001:db8:0:1::5]"))
        assertEquals(BotInstall.client("2001:db8:0:1:ffff::9"), BotInstall.client("[2001:db8:0:1::5]"))
        assertEquals("unknown", BotInstall.client(null))
    }

    @Test
    fun `an installation is refused as failed when its rate limit cannot be counted`() =
        runBlocking {
            val down =
                object : BotStore by InMemoryBotStore() {
                    override suspend fun increment(key: String, ttl: Duration, delta: Long): Long = error("DynamoDB down")
                }
            val response = BotInstall(service, "s3cret", down).handle(event("POST", "/bot/install", body = "server=piaille.fr"))!!
            assertEquals("failed", response.location().parameters["error"])
        }

    @Test
    fun `the Mastodon servers are called on public addresses only, at each connection`() {
        assertEquals(listOf(InetAddress.getByName("203.0.113.7")), PublicDns.lookup("203.0.113.7"))
        assertFailsWith<UnknownHostException> { PublicDns.lookup("127.0.0.1") }
        assertFailsWith<UnknownHostException> { PublicDns.lookup("10.1.2.3") }
    }

    @Test
    fun `a most of bots that is not a whole number is the default`() {
        val base = mapOf("MOTIS_BOT_TABLE" to "bots", "MOTIS_BOT_SELF_SERVICE" to "true")
        assertEquals(BotSettings.SELF_SERVICE_MAX, BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE_MAX" to "2.5")).selfService?.maxBots)
        assertEquals(BotSettings.SELF_SERVICE_MAX, BotSettings.of(base + ("MOTIS_BOT_SELF_SERVICE_MAX" to "0")).selfService?.maxBots)
    }

    @Test
    fun `a request malformed is told as failed, not a failure of the function`() =
        runBlocking {
            val response = install.handle(event("POST", "/bot/install", body = "server=%zz"))!!
            assertEquals(303, response.statusCode)
            assertEquals("failed", response.location().parameters["error"])
        }

    @Test
    fun `the responses of the servers of the bots installed are cut beyond their largest size`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = (if (exchange.requestURI.path == "/large") "x".repeat(2048) else "small").encodeToByteArray()
            // chunked: no length told
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = okhttp3.OkHttpClient.Builder().addNetworkInterceptor(BoundedBodies(1024)).build()
            fun get(path: String): String =
                client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${server.address.port}$path").build()).execute().use { it.body.string() }
            assertFailsWith<java.io.IOException> { get("/large") }
            assertEquals("small", get("/small"))
        } finally {
            server.stop(0)
        }
    }
}
