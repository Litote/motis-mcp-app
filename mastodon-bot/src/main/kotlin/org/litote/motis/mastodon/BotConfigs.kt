package org.litote.motis.mastodon

/**
 * Where the configurations of the bots are stored (SSM parameters for the Lambda, files for the server in Docker), read
 * while the bots run: a bot stored there answers without a restart nor a deploy ([MastodonBots]).
 */
interface BotConfigs {
    /** The configuration of the bot [id], null when there is none; fails when the store cannot be read. */
    suspend fun config(id: String): BotConfig?

    /** The configuration of every bot; fails when the store cannot be read. A configuration that cannot be read is left out. */
    suspend fun all(): List<BotConfig>

    companion object {
        /** The ids of the bots: lowercase letters, digits and `-`, the last part of their endpoint and of their parameter. */
        val ID: Regex = Regex("[a-z0-9-]{1,32}")

        /** The configurations [configs], fixed. */
        fun of(configs: List<BotConfig>): BotConfigs =
            object : BotConfigs {
                private val byId: Map<String, BotConfig> = configs.associateBy { it.id }

                override suspend fun config(id: String): BotConfig? = byId[id]

                override suspend fun all(): List<BotConfig> = configs
            }
    }
}
