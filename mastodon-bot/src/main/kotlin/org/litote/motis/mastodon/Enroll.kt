package org.litote.motis.mastodon

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.litote.mastodon.ktor.sdk.api.client.ClientConfiguration
import org.litote.mastodon.ktor.sdk.api.model.NotificationTypeEnum
import org.litote.mastodon.ktor.sdk.configuration.SdkConfiguration
import org.litote.mastodon.ktor.sdk.configuration.toClientConfiguration
import org.litote.mastodon.ktor.sdk.push.PushSdk
import org.litote.mastodon.ktor.sdk.read.ReadResult
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.system.exitProcess

/**
 * Enrols a bot account: generates the keys of its Web Push subscription, subscribes its token to its mentions on
 * `--endpoint`, and writes its [BotConfig] in `--output` (readable by its owner only), to store as a secret.
 *
 * `./gradlew :mastodon-bot:run --args="--bot <id> --server <host> --endpoint <url>"`, with the token of the account in
 * `MASTODON_TOKEN` (scopes `read:notifications write:statuses write:media write:notifications profile push`).
 */
fun main(args: Array<String>) {
    val code = runBlocking { enrollCommand(args.toList(), System.getenv("MASTODON_TOKEN")) }
    if (code != 0) exitProcess(code)
}

/** What to do with the configuration [output] of the bot [id] (secret) once enrolled: store it in SSM, by default. */
fun storeInSsm(id: String, output: File): String =
    """
    |Store it, e.g.
    |  aws ssm put-parameter --type SecureString --name /<name>/bot/$id --value file://$output --overwrite
    |then delete $output.
    """.trimMargin()

/**
 * The enrolment of the command line [args], with the [token] of the account: the exit code of the command. The
 * configuration is written in `--output`, by default `bot-<id>.json` in [directory]; [next] tells what to do with it.
 */
suspend fun enrollCommand(
    args: List<String>,
    token: String?,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
    directory: File? = null,
    next: (id: String, output: File) -> String = ::storeInSsm,
    enroll: suspend (id: String, server: String, token: String, endpoint: String) -> BotConfig = { i, s, t, e -> org.litote.motis.mastodon.enroll(i, s, t, e) },
): Int {
    val options = args.chunked(2).filter { it.size == 2 }.associate { (name, value) -> name.removePrefix("--") to value }
    val id = options["bot"]
    val server = options["server"]
    val endpoint = options["endpoint"]
    if (id == null || server == null || endpoint == null || token.isNullOrBlank()) {
        err.println("Usage: MASTODON_TOKEN=<token> enroll --bot <id> --server <host> --endpoint <https url> [--output <file>]")
        return 2
    }
    if (id.startsWith(SelfService.PREFIX)) {
        err.println("The ids starting with ${SelfService.PREFIX} are those of the bots installed in self-service.")
        return 2
    }
    val output = options["output"]?.let(::File) ?: File(directory, "bot-$id.json")
    val config = enroll(id, server, token, endpoint)
    Files.createFile(output.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    output.writeText(config.toJson())
    out.println("Bot $id subscribed to its mentions on $endpoint. Its configuration (secret) is in $output.")
    out.println(next(id, output))
    return 0
}

/**
 * The JSON of the subscription: lenient, Mastodon sending the id of a Web Push subscription as a JSON number, which
 * mastodon-ktor-sdk 0.4.0 reads as a string (the subscription created, then "HTTP 500"). Until its fix is released
 * (Litote/mastodon-ktor-sdk#133).
 */
internal val subscriptionJson: Json =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

/** The client of the subscription of [token] on [server], with [subscriptionJson], its requests made by [http] if given. */
internal fun pushSdk(server: String, token: String, http: HttpClient? = null): PushSdk = PushSdk(sdkClient(server, token, subscriptionJson, http))

/** The JSON of the calls of the bots, as that of the SDK. */
internal val sdkJson: Json =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

/**
 * The configuration of the SDK calling [server] with [token] and [json]: its requests made by [http] when given (its
 * engine shared, a bot in self-service calling only public addresses), otherwise by a client of its own.
 */
internal fun sdkClient(server: String, token: String, json: Json, http: HttpClient?): ClientConfiguration {
    val baseUrl = SdkConfiguration(server, token).toClientConfiguration().baseUrl
    if (http == null) return ClientConfiguration(baseUrl = baseUrl, accessToken = token, json = json)
    val authorization: HttpClientConfig<*>.() -> Unit = { defaultRequest { header(HttpHeaders.Authorization, "Bearer $token") } }
    val configure = ClientConfiguration.defaultHttpClientConfig(baseUrl, json, LogLevel.HEADERS, httpClientAuthorization = authorization)
    return ClientConfiguration(
        baseUrl = baseUrl,
        accessToken = token,
        json = json,
        httpClientAuthorization = authorization,
        httpClientConfig = configure,
        client = http.config(configure),
    )
}

/** Generates the keys of [id] and subscribes its [token] to the pushes of its mentions on [endpoint]. */
suspend fun enroll(id: String, server: String, token: String, endpoint: String, push: PushSdk = pushSdk(server, token)): BotConfig {
    require(BotConfigs.ID.matches(id)) { "The id of a bot is made of lowercase letters, digits and -" }
    val keys = WebPushKeys.generate()
    val subscription =
        when (val result = push.subscribe(endpoint, keys.publicKeys, setOf(NotificationTypeEnum.MENTION))) {
            is ReadResult.Success -> result.value
            is ReadResult.Failure -> error(result.errorMessage)
        }
    return BotConfig(
        id = id,
        server = server,
        token = token,
        privateKey = keys.privateKey,
        p256dh = keys.publicKeys.p256dh,
        auth = keys.publicKeys.auth,
        serverKey = subscription.serverKey,
        endpoint = endpoint,
    )
}
