package org.litote.motis.mcp.lambda.aws

import kotlinx.coroutines.runBlocking
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SsmBotConfigsTest {
    private fun config(id: String): BotConfig = BotConfig(id, "example.social", "token", "private", "p256dh", "auth", "server", "https://bot.example.org/bot/push/$id")

    private val parameters: Map<String, String> =
        mapOf(
            "/x/bot/a" to config("a").toJson(),
            "/x/bot/b" to "{not json",
            "/x/bot/c" to config("other").toJson(),
        )

    private val paths: MutableList<String> = mutableListOf()

    private val configs: SsmBotConfigs =
        SsmBotConfigs(
            prefix = "/x/bot/",
            expected = listOf("a", "missing"),
            parameter = parameters::get,
            parameters = { path ->
                paths += path
                parameters.toList()
            },
        )

    @Test
    fun `the configuration of a bot is its parameter, none without it`() =
        runBlocking {
            assertEquals(config("a"), configs.config("a"))
            assertNull(configs.config("missing"))
        }

    @Test
    fun `all the bots are the parameters of the path that are configurations of their id`() =
        runBlocking {
            assertEquals(listOf(config("a")), configs.all())
            assertEquals(listOf("/x/bot"), paths)
        }
}
