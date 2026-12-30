package org.litote.motis.mcp.lambda

import aws.sdk.kotlin.services.ssm.SsmClient
import aws.smithy.kotlin.runtime.net.url.Url
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.litote.motis.mastodon.BotOptions
import org.litote.motis.mastodon.BotResponder
import org.litote.motis.mastodon.EnrolledBot
import org.litote.motis.mastodon.MastodonBot
import org.litote.motis.mastodon.MastodonBots
import org.litote.motis.mastodon.alerts.AlertCommands
import org.litote.motis.mastodon.alerts.AlertRunner
import org.litote.motis.mastodon.enrolledBot
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.apps.loadAppView
import org.litote.motis.mcp.createMotisMcpServer
import org.litote.motis.mcp.lambda.aws.AwsConfig
import org.litote.motis.mcp.lambda.aws.DynamoDbAlertStore
import org.litote.motis.mcp.lambda.aws.DynamoDbBotStore
import org.litote.motis.mcp.lambda.aws.SsmBotConfigWriter
import org.litote.motis.mcp.lambda.aws.SsmBotConfigs
import org.litote.motis.mastodon.SelfService
import org.litote.motis.mastodon.SelfServiceLifecycle
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.net.UnknownHostException
import org.litote.motis.mcp.render.Resvg
import org.litote.motis.mcp.render.SharedImages
import org.litote.motis.mcp.tools.MotisTrainTracker
import java.time.ZoneId
import java.util.Base64

private val logger: KLogger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.BotLambda") }

/** Handler of the function of the Mastodon bots (the `handler` of the Lambda, given in `_HANDLER`). */
const val BOT_HANDLER: String = "bot"

/** Path of the pushes of a bot: `/bot/push/<id>`, its endpoint. */
internal const val BOT_PUSH_PATH: String = MastodonBots.PUSH_PATH

/**
 * Event of EventBridge Scheduler: the [sweep] of the mentions of every bot that no push brought, or the check of the
 * [alerts] due.
 */
@Serializable
internal class BotScheduledEvent(val sweep: Boolean = false, val alerts: Boolean = false)

/**
 * The Mastodon bots of the deployment (see docs/MASTODON-BOT.md), answering their mentions with the images of
 * [SharedImages]: the Web Push requests of their servers, through the function URL, and a sweep of their mentions run by
 * EventBridge Scheduler, for the pushes lost. With [install], their installation in self-service, through CloudFront;
 * with [alerts], the alerts their accounts asked, checked every minute.
 */
class BotLambda(private val bots: MastodonBots, private val install: BotInstall? = null, private val alerts: AlertRunner? = null) {
    /** The bots [bots], fixed. */
    constructor(bots: Map<String, EnrolledBot>) : this(MastodonBots(bots))

    fun handle(event: String): String =
        runBlocking {
            if (event.contains("\"requestContext\"")) {
                val request = lambdaJson.decodeFromString<FunctionUrlEvent>(event)
                lambdaJson.encodeToString(install?.handle(request) ?: push(request))
            } else {
                val scheduled = lambdaJson.decodeFromString<BotScheduledEvent>(event)
                require(scheduled.sweep || scheduled.alerts) { "Unknown event of the bot Lambda" }
                if (scheduled.sweep) sweep()
                if (scheduled.alerts) alerts?.tick(bots)
                "{}"
            }
        }

    internal suspend fun push(event: FunctionUrlEvent): FunctionUrlResponse {
        val id = event.rawPath.removePrefix(BOT_PUSH_PATH).takeIf { event.rawPath.startsWith(BOT_PUSH_PATH) }
        if (id == null || event.requestContext.http.method != "POST") return FunctionUrlResponse(HttpStatusCode.NotFound.value)
        val body = event.body?.let { if (event.base64Encoded) Base64.getDecoder().decode(it) else it.toByteArray() } ?: ByteArray(0)
        return FunctionUrlResponse(bots.push(id, event.header("Authorization"), event.header("Content-Encoding"), body).value)
    }

    internal suspend fun sweep() = bots.sweep()
}

/**
 * The settings of the bots in the environment: the SSM SecureString parameters `MOTIS_BOT_PARAMETER_PREFIX<id>` (the
 * JSON written by the enrolment), one a bot, read while the bots run ([SsmBotConfigs]); `MOTIS_BOTS`, the ids of the
 * bots expected among them (separated by commas), one without parameter reported; their state in `MOTIS_BOT_TABLE`;
 * the alerts in `MOTIS_BOT_ALERTS_TABLE`, offered by the bots of the operator when it is set; and the settings of every
 * deployment ([BotOptions]).
 */
internal class BotSettings(
    val ids: List<String>,
    val parameterPrefix: String,
    val table: String,
    options: BotOptions,
    val selfService: SelfServiceSettings? = null,
    val originSecret: String? = null,
    /** Answers an hour of all the bots installed in self-service together (`MOTIS_BOT_SELF_SERVICE_REQUESTS_PER_HOUR`). */
    val selfServiceRequestsPerHour: Int = SELF_SERVICE_REQUESTS_PER_HOUR,
    val alertsTable: String? = null,
) {
    val zone: ZoneId = options.zone
    val limits: MastodonBot.Limits = options.limits

    /** The installation in self-service, enabled by `MOTIS_BOT_SELF_SERVICE=true`: [maxBots] in `MOTIS_BOT_SELF_SERVICE_MAX`. */
    class SelfServiceSettings(val maxBots: Int)

    companion object {
        /** Bots installed in self-service at most, by default. */
        const val SELF_SERVICE_MAX: Int = 50

        /** Answers an hour of all the bots installed in self-service together, by default. */
        const val SELF_SERVICE_REQUESTS_PER_HOUR: Int = 600

        fun of(env: Map<String, String>): BotSettings =
            BotSettings(
                ids = env["MOTIS_BOTS"].orEmpty().split(',').map(String::trim).filter(String::isNotEmpty),
                parameterPrefix = env["MOTIS_BOT_PARAMETER_PREFIX"] ?: "/motis/bot/",
                table = checkNotNull(env["MOTIS_BOT_TABLE"]) { "MOTIS_BOT_TABLE is required by the bots" },
                options = BotOptions.of(env),
                selfService =
                    if (env["MOTIS_BOT_SELF_SERVICE"]?.trim() == "true") {
                        SelfServiceSettings(env["MOTIS_BOT_SELF_SERVICE_MAX"]?.trim()?.toIntOrNull()?.takeIf { it >= 1 } ?: SELF_SERVICE_MAX)
                    } else {
                        null
                    },
                originSecret = env["MOTIS_ORIGIN_SECRET"]?.takeIf { it.isNotBlank() },
                selfServiceRequestsPerHour =
                    env["MOTIS_BOT_SELF_SERVICE_REQUESTS_PER_HOUR"]?.trim()?.toIntOrNull()?.takeIf { it >= 1 } ?: SELF_SERVICE_REQUESTS_PER_HOUR,
                alertsTable = env["MOTIS_BOT_ALERTS_TABLE"]?.takeIf { it.isNotBlank() },
            )
    }
}

/** The bots of the environment (see [BotSettings]), read from their parameters while they run. */
fun createBotLambda(): BotLambda {
    val settings = BotSettings.of(System.getenv())
    val config = MotisMcpConfig.fromEnv()
    val aws = AwsConfig.fromEnv()
    aws.installErrorReports("bot", config.baseUrl)
    val region = checkNotNull(aws.region) { "AWS_REGION is required by the bots" }
    val store = DynamoDbBotStore.create(settings.table, region, aws.dynamoDbEndpoint)
    // open for the life of the instance: the bots are read from their parameters while they run (SsmBotConfigs)
    val ssm =
        SsmClient {
            this.region = region
            endpointUrl = aws.ssmEndpoint?.let(Url::parse)
        }
    val stores = aws.stores(config.baseUrl)
    val view = loadAppView(config.tiles, config.publicUrl)
    val gateway = motisGateway(config, stores)
    val images = SharedImages.of(createMotisMcpServer(gateway, config, view, stores), Resvg.load(), config)
    val responder = BotResponder(images::attachment, config.publicUrl, settings.zone)
    val alertStore = settings.alertsTable?.let { DynamoDbAlertStore.create(it, region, aws.dynamoDbEndpoint) }
    val alerts = alertStore?.let { AlertCommands(it, responder, settings.zone) }
    val configs = SsmBotConfigs.of(ssm, settings.parameterPrefix, settings.ids)
    // the calls to the servers of the bots installed in self-service, chosen by whoever installs them: public addresses
    // only, at each connection, bounded in time and size, the function shared by every bot
    val public by lazy {
        HttpClient(OkHttp) {
            followRedirects = false
            engine {
                config {
                    dns(PublicDns)
                    addNetworkInterceptor(BoundedBodies(PUBLIC_MAX_BODY))
                }
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 20_000
                connectTimeoutMillis = 3_000
                socketTimeoutMillis = 5_000
            }
        }
    }
    val writer = SsmBotConfigWriter(ssm, settings.parameterPrefix)
    // the bots installed in self-service: uninstalled by their token revoked, purged when idle, paused when no longer
    // bots, their answers counted together (the MOTIS server a shared service); the bots of the operator unchanged
    val lifecycle = SelfServiceLifecycle(public, store, writer)
    val shared = settings.limits.copy(shared = MastodonBot.Shared("self-service", settings.selfServiceRequestsPerHour))
    val bots =
        MastodonBots(configs, lifecycle = lifecycle) { bot ->
            if (bot.id.startsWith(SelfService.PREFIX)) {
                enrolledBot(bot, responder, store, shared, public, lifecycle)
            } else {
                enrolledBot(bot, responder, store, settings.limits, alerts = alerts)
            }
        }
    logger.info { "Bots read from the parameters ${settings.parameterPrefix}<id>, expected: ${settings.ids.joinToString()}" }
    val install =
        settings.selfService?.let { selfService ->
            val publicUrl = config.publicUrl
            val secret = settings.originSecret
            if (publicUrl == null || secret == null) {
                logger.warn { "Bot installation in self-service disabled: MOTIS_PUBLIC_URL and MOTIS_ORIGIN_SECRET are required" }
                return@let null
            }
            // a Mastodon server cannot send the function elsewhere, nor its name resolve to a private address at any
            // connection (SelfService.publicHost), nor hold it long (SelfService.STEP_TIMEOUT)
            val http =
                public.config {
                    install(HttpTimeout) {
                        requestTimeoutMillis = 5_000
                        connectTimeoutMillis = 3_000
                        socketTimeoutMillis = 5_000
                    }
                }
            logger.info { "Bot installation in self-service enabled, ${selfService.maxBots} bots at most" }
            BotInstall(
                SelfService(
                    http,
                    configs,
                    writer,
                    store,
                    publicUrl,
                    selfService.maxBots,
                    config.identity.title,
                    installed = {
                        lifecycle.active(it.id)
                        bots.reload()
                    },
                ),
                secret,
                store,
            )
        }
    val runner = alertStore?.let { AlertRunner(it, store, responder, MotisTrainTracker(gateway), settings.zone) }
    return BotLambda(bots, install, runner)
}

/**
 * The resolver of the calls to the Mastodon servers of the installation in self-service: the addresses of a host, all
 * public ([SelfService.public]), checked at each connection, otherwise none.
 */
internal val PublicDns: Dns =
    Dns { hostname ->
        val addresses = Dns.SYSTEM.lookup(hostname)
        if (!addresses.all(SelfService::public)) throw UnknownHostException("$hostname: not a public address")
        addresses
    }

/** The largest response read from the server of a bot installed in self-service. */
internal const val PUBLIC_MAX_BODY: Long = 1024 * 1024

/** The bodies of the responses cut beyond [max] bytes: a server cannot fill the memory of the function. */
internal class BoundedBodies(private val max: Long) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body
        if (body.contentLength() > max) {
            response.close()
            throw IOException("Response of ${chain.request().url.host} too large")
        }
        val source =
            object : ForwardingSource(body.source()) {
                private var read: Long = 0

                override fun read(sink: Buffer, byteCount: Long): Long {
                    val count = super.read(sink, byteCount)
                    if (count > 0) read += count
                    if (read > max) throw IOException("Response too large")
                    return count
                }
            }
        return response.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
    }
}
