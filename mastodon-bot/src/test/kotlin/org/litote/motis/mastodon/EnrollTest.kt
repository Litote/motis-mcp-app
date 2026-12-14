package org.litote.motis.mastodon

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
    private val config = BotConfig("errance", "example.social", "token", "private", "p256dh", "auth", "server", "https://bot.example.org/bot/push/errance")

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

    @Test
    fun `a bot is not enrolled with an invalid id, or when its server refuses the subscription`() =
        runBlocking {
            val push = PushSdk(MockMastodon().config)
            assertFailsWith<IllegalArgumentException> { enroll("Errance!", "example.social", "token", config.endpoint, push) }
            // the mock server does not know the subscriptions
            assertFailsWith<IllegalStateException> { enroll("errance", "example.social", "token", config.endpoint, push) }
        }
}
