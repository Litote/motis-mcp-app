package org.litote.motis.mastodon

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class BotOptionsTest {
    @Test
    fun `the settings blank are the defaults`() {
        val options = BotOptions.of(mapOf("MOTIS_BOT_TIME_ZONE" to "", "MOTIS_BOT_REQUESTS_PER_HOUR" to " ", "MOTIS_BOT_IMAGES_PER_30_MINUTES" to "10"))
        assertEquals(ZoneId.of("Europe/Paris"), options.zone)
        assertEquals(MastodonBot.Limits(imagesPerWindow = 10), options.limits)
    }
}
