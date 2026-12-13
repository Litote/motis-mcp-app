package org.litote.motis.mcp.lambda

import aws.sdk.kotlin.services.ssm.SsmClient
import aws.sdk.kotlin.services.ssm.getParameter
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.litote.mastodon.ktor.sdk.read.ReadSdk
import org.litote.mastodon.ktor.sdk.send.SendSdk
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.BotStore
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.PushReceiver
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.apps.loadViews
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.lambda.aws.AwsConfig
import org.litote.motis.mcp.lambda.aws.DynamoDbBotStore
import org.litote.motis.mcp.render.Resvg
import org.litote.motis.mcp.render.SharedImages
import java.time.ZoneId
import java.util.Base64

private val logger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.BotLambda") }

/** Handler of the function of the Mastodon bots (the `handler` of the Lambda, given in `_HANDLER`). */
const val BOT_HANDLER = "bot"

/** Path of the pushes of a bot: `/bot/push/<id>`, its endpoint. */
internal const val BOT_PUSH_PATH = "/bot/push/"

/** Event of EventBridge Scheduler: the sweep of the mentions of every bot that no push brought. */
@Serializable
internal class BotSweepEvent(val sweep: Boolean = false)

/** A bot: its configuration, its pushes, its mentions. */
class EnrolledBot(val config: BotConfig, val bot: MastodonBot, val receiver: PushReceiver)

/**
 * The Mastodon bots of the deployment (see docs/MASTODON-BOT.md), answering their mentions with the images of
 * [SharedImages]: the Web Push requests of their servers, through the function URL, and a sweep of their mentions run by
 * EventBridge Scheduler, for the pushes lost.
 */
class BotLambda(private val bots: Map<String, EnrolledBot>) {
    fun handle(event: String): String =
        runBlocking {
            if (event.contains("\"requestContext\"")) {
                lambdaJson.encodeToString(push(lambdaJson.decodeFromString<FunctionUrlEvent>(event)))
            } else {
                require(lambdaJson.decodeFromString<BotSweepEvent>(event).sweep) { "Unknown event of the bot Lambda" }
                sweep()
                "{}"
            }
        }

    internal suspend fun push(event: FunctionUrlEvent): FunctionUrlResponse {
        val bot = event.rawPath.removePrefix(BOT_PUSH_PATH).takeIf { event.rawPath.startsWith(BOT_PUSH_PATH) }?.let(bots::get)
        if (bot == null || event.requestContext.http.method != "POST") return FunctionUrlResponse(HttpStatusCode.NotFound.value)
        val body = event.body?.let { if (event.base64Encoded) Base64.getDecoder().decode(it) else it.toByteArray() } ?: ByteArray(0)
        val status =
            try {
                bot.receiver.receive(event.header("Authorization"), event.header("Content-Encoding"), body)
            } catch (e: Exception) {
                // answered as handled: the sweep answers the mention, the server would only send it again
                logger.error(e) { "Bot failure: push of bot ${bot.config.id}: $e" }
                HttpStatusCode.Created
            }
        return FunctionUrlResponse(status.value)
    }

    internal suspend fun sweep() {
        for ((id, bot) in bots) {
            try {
                bot.bot.sweep().forEach { outcome ->
                    if (outcome is MastodonBot.Outcome.Failed) {
                        logger.warn { "Bot failure: sweep of bot $id: ${outcome.message}" }
                    } else {
                        logger.info { "Sweep of bot $id: $outcome" }
                    }
                }
            } catch (e: Exception) {
                logger.error(e) { "Bot failure: sweep of bot $id: $e" }
            }
        }
    }
}

/**
 * The bots of the environment: `MOTIS_BOTS` (their ids, separated by commas), each configured by the SSM SecureString
 * parameter `MOTIS_BOT_PARAMETER_PREFIX<id>` (the JSON written by the enrolment), their state in `MOTIS_BOT_TABLE`, their
 * limits in `MOTIS_BOT_REQUESTS_PER_HOUR` (by account) and `MOTIS_BOT_IMAGES_PER_30_MINUTES` (by bot).
 */
fun createBotLambda(): BotLambda {
    val env = System.getenv()
    val config = MotisMcpConfig.fromEnv()
    val aws = AwsConfig.fromEnv()
    val region = checkNotNull(aws.region) { "AWS_REGION is required by the bots" }
    val ids = env["MOTIS_BOTS"].orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
    val prefix = env["MOTIS_BOT_PARAMETER_PREFIX"] ?: "/motis/bot/"
    val store: BotStore = DynamoDbBotStore.create(checkNotNull(env["MOTIS_BOT_TABLE"]) { "MOTIS_BOT_TABLE is required by the bots" }, region, aws.dynamoDbEndpoint)
    val configs =
        runBlocking {
            SsmClient { this.region = region }.use { ssm ->
                ids.map { id ->
                    val parameter =
                        ssm.getParameter {
                            name = "$prefix$id"
                            withDecryption = true
                        }
                    BotConfig.parse(checkNotNull(parameter.parameter?.value) { "No configuration for bot $id" })
                }
            }
        }
    val stores = aws.stores(config.baseUrl)
    val gateway = motisGateway(config, stores)
    val views = loadViews(config.tiles, config.publicUrl)
    val images = SharedImages.of(createMotisMcpServer(gateway, config, views, stores), Resvg.load(), config)
    val zone = ZoneId.of(env["MOTIS_BOT_TIME_ZONE"] ?: "Europe/Paris")
    val limits =
        MastodonBot.Limits(
            requestsPerHour = env["MOTIS_BOT_REQUESTS_PER_HOUR"]?.toInt() ?: MastodonBot.REQUESTS_PER_HOUR,
            imagesPerWindow = env["MOTIS_BOT_IMAGES_PER_30_MINUTES"]?.toInt() ?: MastodonBot.IMAGES_PER_WINDOW,
        )
    val responder = BotResponder(images::attachment, config.publicUrl, zone)
    val bots =
        configs.associate { bot ->
            val mastodon = MastodonBot(bot.id, ReadSdk(bot.sdk), SendSdk(bot.sdk), responder, store, limits = limits)
            bot.id to EnrolledBot(bot, mastodon, PushReceiver(bot, mastodon))
        }
    logger.info { "Bots ${bots.keys.joinToString()} started" }
    return BotLambda(bots)
}
