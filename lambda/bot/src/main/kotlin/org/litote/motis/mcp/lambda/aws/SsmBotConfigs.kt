package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.ssm.SsmClient
import aws.sdk.kotlin.services.ssm.deleteParameter
import aws.sdk.kotlin.services.ssm.model.ParameterNotFound
import aws.sdk.kotlin.services.ssm.model.ParameterTier
import aws.sdk.kotlin.services.ssm.model.ParameterType
import aws.sdk.kotlin.services.ssm.paginators.getParametersByPathPaginated
import aws.sdk.kotlin.services.ssm.putParameter
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.toList
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import org.litote.motis.mastodon.BotConfigRemover
import org.litote.motis.mastodon.BotConfigWriter
import org.litote.motis.mastodon.SelfService
import org.litote.motis.mastodon.BotConfigs

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/**
 * The configurations of the bots in the SSM SecureString parameters `<prefix><id>` (the JSON written by the enrolment):
 * one parameter stored there makes a bot, without a deploy. [expected] are the ids of `MOTIS_BOTS`: one without
 * parameter is reported at each read, but stops only itself.
 *
 * [parameters] reads all the parameters of a path (their names and values): [SsmClient] in [of].
 */
class SsmBotConfigs(
    private val prefix: String,
    private val expected: List<String>,
    private val parameters: suspend (path: String) -> List<Pair<String, String>>,
) : BotConfigs {
    override suspend fun all(): List<BotConfig> {
        val configs =
            parameters(prefix.trimEnd('/')).mapNotNull { (name, value) ->
                BotConfig.parseOrNull(value, name, name.removePrefix(prefix))
            }
        val ids = configs.map { it.id }.toSet()
        expected.filterNot(ids::contains).forEach { id -> logger.warn { "Bot failure: no configuration $prefix$id for bot $id" } }
        return configs
    }

    companion object {
        /** Through [ssm]: the SecureString parameters decrypted (AWS managed key aws/ssm, decrypted through SSM). */
        fun of(ssm: SsmClient, prefix: String, expected: List<String>): SsmBotConfigs =
            SsmBotConfigs(prefix, expected) { path ->
                ssm.getParametersByPathPaginated {
                    this.path = path
                    recursive = false
                    withDecryption = true
                }.toList().flatMap { page ->
                    page.parameters.orEmpty().mapNotNull { p -> p.name?.let { name -> p.value?.let { name to it } } }
                }
            }
    }
}

/**
 * Writes the configuration of a bot installed in self-service in the SSM SecureString parameter `<prefix><id>` (AWS
 * managed key aws/ssm), replacing that of an account installed again: read by [SsmBotConfigs].
 */
class SsmBotConfigWriter(private val ssm: SsmClient, private val prefix: String) : BotConfigWriter, BotConfigRemover {
    /** Removes the parameter of the bot [id], installed in self-service: the role may remove none other. */
    override suspend fun remove(id: String) {
        require(id.startsWith(SelfService.PREFIX)) { "Only the bots installed in self-service are removed" }
        try {
            ssm.deleteParameter { name = "$prefix$id" }
        } catch (_: ParameterNotFound) {
            // removed already, by another instance
        }
    }

    override suspend fun write(config: BotConfig) {
        ssm.putParameter {
            name = "$prefix${config.id}"
            value = config.toJson()
            type = ParameterType.SecureString
            tier = ParameterTier.Standard
            overwrite = true
        }
    }
}
