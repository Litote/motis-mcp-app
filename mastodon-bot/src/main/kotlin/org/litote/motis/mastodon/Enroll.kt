package org.litote.motis.mastodon

import kotlinx.coroutines.runBlocking
import org.litote.mastodon.ktor.sdk.api.model.NotificationTypeEnum
import org.litote.mastodon.ktor.sdk.configuration.SdkConfiguration
import org.litote.mastodon.ktor.sdk.push.PushSdk
import org.litote.mastodon.ktor.sdk.read.ReadResult
import org.litote.mastodon.ktor.sdk.push.WebPushKeys
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.system.exitProcess

/**
 * Enrols a bot account: generates the keys of its Web Push subscription, subscribes its token to its mentions on
 * [endpoint], and writes its [BotConfig] in [output] (readable by its owner only), to store as a secret.
 *
 * `./gradlew :mastodon-bot:run --args="--bot <id> --server <host> --endpoint <url>"`, with the token of the account in
 * `MASTODON_TOKEN` (scopes `read:notifications write:statuses write:media write:notifications read:accounts push`).
 */
fun main(args: Array<String>) {
    val options = args.toList().chunked(2).associate { (name, value) -> name.removePrefix("--") to value }
    val id = options["bot"]
    val server = options["server"]
    val endpoint = options["endpoint"]
    val token = System.getenv("MASTODON_TOKEN")
    if (id == null || server == null || endpoint == null || token.isNullOrBlank()) {
        System.err.println("Usage: MASTODON_TOKEN=<token> enroll --bot <id> --server <host> --endpoint <https url> [--output <file>]")
        exitProcess(2)
    }
    val output = File(options["output"] ?: "bot-$id.json")
    val config = runBlocking { enroll(id, server, token, endpoint) }
    Files.createFile(output.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    output.writeText(config.toJson())
    println("Bot $id subscribed to its mentions on $endpoint. Its configuration (secret) is in $output: store it, e.g.")
    println("  aws ssm put-parameter --type SecureString --name /<name>/bot/$id --value file://$output --overwrite")
    println("then delete $output.")
}

/** Generates the keys of [id] and subscribes its [token] to the pushes of its mentions on [endpoint]. */
suspend fun enroll(id: String, server: String, token: String, endpoint: String, push: PushSdk = PushSdk(SdkConfiguration(server, token))): BotConfig {
    require(Regex("[a-z0-9-]{1,32}").matches(id)) { "The id of a bot is made of lowercase letters, digits and -" }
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
