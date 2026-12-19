package org.litote.motis.mastodon

/**
 * Where the configurations of the bots are stored (SSM parameters for the Lambda, files for the server in Docker), read
 * while the bots run: a bot stored there answers without a restart nor a deploy ([MastodonBots]).
 */
fun interface BotConfigs {
    /**
     * The configuration of every bot; fails when the store cannot be read. A configuration that cannot be read is left
     * out, reported without the text of the error: it may quote the configuration, its secrets ([BotConfig.parseOrNull]).
     */
    suspend fun all(): List<BotConfig>

    companion object {
        /** The ids of the bots: lowercase letters, digits and `-`, the last part of their endpoint and of their parameter. */
        val ID: Regex = Regex("[a-z0-9-]{1,32}")

        /** The configurations [configs], fixed. */
        fun of(configs: List<BotConfig>): BotConfigs = BotConfigs { configs }
    }
}
