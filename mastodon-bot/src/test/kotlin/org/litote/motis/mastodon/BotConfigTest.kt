package org.litote.motis.mastodon

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class BotConfigTest {
    private fun config(id: String): BotConfig = BotConfig(id, "example.social", "secret-token", "secret-key", "p256dh", "auth", "server", "https://bot.example.org/bot/push/$id")

    /** The messages logged by [block]. */
    private fun logged(block: () -> Unit): List<String> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
        }
        return appender.list.map { it.formattedMessage + (it.throwableProxy?.message ?: "") }
    }

    @Test
    fun `a configuration is read when it is the one of its id`() {
        assertEquals(config("a"), BotConfig.parseOrNull(config("a").toJson(), "/x/bot/a", "a"))
    }

    @Test
    fun `a configuration that cannot be read, or of another bot, is left out without logging its secrets`() {
        // malformed after the secrets: the error of the JSON parser quotes them
        val broken = config("a").toJson().replace("\"endpoint\"", "endpoint")
        val messages =
            logged {
                assertNull(BotConfig.parseOrNull(broken, "/x/bot/a", "a"))
                assertNull(BotConfig.parseOrNull(config("b").toJson(), "/x/bot/a", "a"))
            }

        assertEquals(2, messages.size)
        assertEquals(true, messages.all { "/x/bot/a" in it })
        assertFalse(messages.any { "secret" in it })
        assertFalse(runCatching { BotConfig.parse(broken) }.exceptionOrNull()?.message.orEmpty().let { "secret" !in it }, "the parser quotes the input")
    }
}
