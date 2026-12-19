package org.litote.motis.mastodon

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.push.PushSdk
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EnrollTest {
    private val config: BotConfig = BotConfig("errance", "example.social", "token", "private", "p256dh", "auth", "server", "https://bot.example.org/bot/push/errance")

    @Test
    fun `the command writes the configuration of the bot enrolled, readable by its owner only`() =
        runBlocking {
            val dir = createTempDirectory("enroll")
            try {
                val output = dir.resolve("bot.json")
                val out = ByteArrayOutputStream()
                val asked = mutableListOf<String>()
                val args = listOf("--bot", "errance", "--server", "example.social", "--endpoint", config.endpoint, "--output", output.toString())

                val code =
                    enrollCommand(args, "token", PrintStream(out), PrintStream(ByteArrayOutputStream())) { id, server, token, endpoint ->
                        asked += listOf(id, server, token, endpoint)
                        config
                    }

                assertEquals(0, code)
                assertEquals(listOf("errance", "example.social", "token", config.endpoint), asked)
                assertEquals(config, BotConfig.parse(output.readText()))
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(output)))
                assertContains(out.toString(), "aws ssm put-parameter")
            } finally {
                @OptIn(kotlin.io.path.ExperimentalPathApi::class)
                dir.deleteRecursively()
            }
        }

    @Test
    fun `without output, the configuration is written in the directory given, followed by the next step given`() =
        runBlocking {
            val dir = createTempDirectory("enroll")
            try {
                val out = ByteArrayOutputStream()
                val args = listOf("--bot", "errance", "--server", "example.social", "--endpoint", config.endpoint)

                val code =
                    enrollCommand(args, "token", PrintStream(out), PrintStream(ByteArrayOutputStream()), dir.toFile(), { id, _ -> "restart $id" }) { _, _, _, _ ->
                        config
                    }

                assertEquals(0, code)
                assertEquals(config, BotConfig.parse(dir.resolve("bot-errance.json").readText()))
                assertContains(out.toString(), "restart errance")
            } finally {
                @OptIn(kotlin.io.path.ExperimentalPathApi::class)
                dir.deleteRecursively()
            }
        }

    @Test
    fun `the command without its options or its token tells how to use it`() =
        runBlocking {
            val args = listOf("--bot", "errance", "--server", "example.social", "--endpoint", config.endpoint)
            for ((arguments, token) in listOf(args to null, args to " ", args.dropLast(1) to "token", emptyList<String>() to "token")) {
                val err = ByteArrayOutputStream()
                val code = enrollCommand(arguments, token, PrintStream(ByteArrayOutputStream()), PrintStream(err)) { _, _, _, _ -> error("not enrolled") }
                assertEquals(2, code)
                assertContains(err.toString(), "Usage:")
            }
        }

    // the response of mastodon.social: the id of the subscription is a JSON number, unlike the other ids of Mastodon
    @Test
    fun `a bot is enrolled when its server sends the id of the subscription as a number`() =
        runBlocking {
            val subscription =
                """{"id":328183,"endpoint":"${config.endpoint}","standard":true,"policy":"all","server_key":"BCk-QqERU0q",
                "alerts":{"mention":true,"status":false,"reblog":false,"follow":false,"follow_request":false,"favourite":false,
                "poll":false,"update":false,"admin.sign_up":false,"admin.report":false}}"""
            val mastodon =
                MockMastodon(
                    override = { request ->
                        if (request.url.encodedPath == "/api/v1/push/subscription") respond(subscription, headers = headersOf(HttpHeaders.ContentType, "application/json")) else null
                    },
                    json = subscriptionJson,
                )
            val enrolled = enroll("errance", "example.social", "token", config.endpoint, PushSdk(mastodon.config))
            assertEquals("BCk-QqERU0q", enrolled.serverKey)
        }

    @Test
    fun `a bot is not enrolled with an invalid id, or when its server refuses the subscription`() =
        runBlocking<Unit> {
            val push = PushSdk(MockMastodon().config)
            assertFailsWith<IllegalArgumentException> { enroll("Errance!", "example.social", "token", config.endpoint, push) }
            // the mock server does not know the subscriptions
            assertFailsWith<IllegalStateException> { enroll("errance", "example.social", "token", config.endpoint, push) }
        }

    @Test
    fun `the ids of the bots installed in self-service are refused`() =
        runBlocking {
            val err = ByteArrayOutputStream()
            val args = listOf("--bot", "s-ncf", "--server", "example.social", "--endpoint", config.endpoint)
            assertEquals(2, enrollCommand(args, "token", PrintStream(ByteArrayOutputStream()), PrintStream(err)) { _, _, _, _ -> error("not enrolled") })
            assertContains(err.toString(), "self-service")
        }

    @Test
    fun `the calls of a bot in self-service are made by the client given, with its token`() =
        runBlocking {
            val seen = mutableListOf<HttpRequestData>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        seen += request
                        respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                )
            sdkClient("example.social", "token", sdkJson, http).client.get("api/v1/accounts/verify_credentials")
            assertEquals("https://example.social/api/v1/accounts/verify_credentials", seen.single().url.toString())
            assertEquals("Bearer token", seen.single().headers[HttpHeaders.Authorization])
        }
}
