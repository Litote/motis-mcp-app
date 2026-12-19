package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.ssm.SsmClient
import aws.sdk.kotlin.services.ssm.getParameter
import aws.sdk.kotlin.services.ssm.model.ParameterNotFound
import aws.sdk.kotlin.services.ssm.paginators.getParametersByPathPaginated
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.toList
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfigs

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/**
 * The configurations of the bots in the SSM SecureString parameters `<prefix><id>` (the JSON written by the enrolment):
 * one parameter stored there makes a bot, without a deploy. [expected] are the ids of `MOTIS_BOTS`: one without
 * parameter is reported at each sweep, but stops only itself.
 *
 * [parameter] reads one parameter (null when it does not exist), [parameters] all those of a path (their names and
 * values): [SsmClient] in [of].
 */
class SsmBotConfigs(
    private val prefix: String,
    private val expected: List<String>,
    private val parameter: suspend (name: String) -> String?,
    private val parameters: suspend (path: String) -> List<Pair<String, String>>,
) : BotConfigs {
    override suspend fun config(id: String): BotConfig? = parameter("$prefix$id")?.let(BotConfig::parse)

    override suspend fun all(): List<BotConfig> {
        val configs =
            parameters(prefix.trimEnd('/')).mapNotNull { (name, value) ->
                val id = name.removePrefix(prefix)
                val config =
                    runCatching { BotConfig.parse(value) }
                        .onFailure { logger.warn { "Bot failure: configuration $name not read, bot left out: $it" } }
                        .getOrNull()
                when {
                    config == null -> null
                    config.id != id -> {
                        logger.warn { "Bot failure: the configuration $name is the one of bot ${config.id}, bot left out" }
                        null
                    }
                    else -> config
                }
            }
        val ids = configs.map { it.id }.toSet()
        expected.filterNot(ids::contains).forEach { id -> logger.warn { "Bot failure: no configuration $prefix$id for bot $id" } }
        return configs
    }

    companion object {
        /** Through [ssm]: the SecureString parameters decrypted (AWS managed key aws/ssm, decrypted through SSM). */
        fun of(ssm: SsmClient, prefix: String, expected: List<String>): SsmBotConfigs =
            SsmBotConfigs(
                prefix,
                expected,
                parameter = { name ->
                    try {
                        ssm.getParameter {
                            this.name = name
                            withDecryption = true
                        }.parameter?.value
                    } catch (_: ParameterNotFound) {
                        null
                    }
                },
                parameters = { path ->
                    ssm.getParametersByPathPaginated {
                        this.path = path
                        recursive = false
                        withDecryption = true
                    }.toList().flatMap { page ->
                        page.parameters.orEmpty().mapNotNull { p -> p.name?.let { name -> p.value?.let { name to it } } }
                    }
                },
            )
    }
}
