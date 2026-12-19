package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64

private val logger: KLogger by lazy { KotlinLogging.logger {} }

/**
 * Values kept by the installation of bots in self-service ([SelfService]), each with an expiry: the OAuth applications
 * of the servers, the authorisations under way.
 */
interface InstallStore {
    suspend fun get(key: String): String?

    suspend fun put(key: String, value: String, ttl: Duration)

    /** Removes the value of [key] and returns it, at most once: null when there is none (or no longer). */
    suspend fun take(key: String): String?
}

/** Where the installation in self-service writes the configuration of a bot (an SSM parameter, a file). */
fun interface BotConfigWriter {
    suspend fun write(config: BotConfig)
}

/**
 * The installation of the Errance bot on a Mastodon account by anyone, without the operator (see
 * docs/MASTODON-BOT.md, *Installing on one's own account*):
 * 1. [start]: the server of the account (public, Mastodon 4.4 or later), its OAuth application (registered the first
 *    time), and the URL of its authorisation page, the login asked again (`force_login`), with PKCE;
 * 2. [finish], on the return of the server: the token of the account, which must be marked as a bot (no loop between
 *    bots) and not be a bot of the operator; the account enrolled ([enroll]), its configuration written by [writer]
 *    under an id `s-<random>` (not derived from the account: the endpoint of another bot cannot be guessed).
 *
 * At most [maxBots] bots in self-service ([configs] whose id starts with [PREFIX]); an account installed again keeps its
 * id, its previous token revoked.
 *
 * [http] calls the Mastodon servers (without redirects: a server cannot send it elsewhere); [resolve] gives the
 * addresses of a host, which must all be public: the function does not call a private network for whoever gives its
 * name.
 */
class SelfService(
    private val http: HttpClient,
    private val configs: BotConfigs,
    private val writer: BotConfigWriter,
    private val store: InstallStore,
    private val publicUrl: String,
    private val maxBots: Int,
    private val appName: String = "Errance",
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val random: SecureRandom = SecureRandom(),
    private val enroll: suspend (id: String, server: String, token: String, endpoint: String) -> BotConfig = { i, s, t, e -> org.litote.motis.mastodon.enroll(i, s, t, e) },
) {
    /** Why an installation does not go on: its [code] is given to the page of the installation (`/v/bot-install`). */
    enum class Refusal(val code: String) {
        /** Not the name of a public Mastodon server, or one that cannot be reached. */
        SERVER("server"),

        /** A server older than 4.4 (the Web Push encryption of the bots). */
        VERSION("version"),

        /** [maxBots] bots installed already. */
        FULL("full"),

        /** An account not marked as automated. */
        NOT_BOT("not-bot"),

        /** An account answered by a bot of the operator. */
        OPERATOR("operator"),

        /** The authorisation refused on the server. */
        DENIED("denied"),

        /** An authorisation unknown, or older than [STATE_TTL]. */
        EXPIRED("expired"),

        /** Too many installations from the same client. */
        RATE("rate"),

        /** A failure of the server or of the installation. */
        FAILED("failed"),
    }

    /** The outcome of a step: the URL to redirect to. */
    sealed interface Outcome {
        val location: String

        /** To the authorisation page of the server. */
        data class Authorize(override val location: String) : Outcome

        /** The bot installed on [account] (`@name@server`), to the page of the installation. */
        data class Installed(val account: String, override val location: String) : Outcome

        /** Refused for [refusal], to the page of the installation. */
        data class Refused(val refusal: Refusal, override val location: String) : Outcome
    }

    @Serializable
    private class Instance(val version: String = "")

    @Serializable
    private class Application(
        @SerialName("client_id") val clientId: String,
        @SerialName("client_secret") val clientSecret: String,
    )

    @Serializable
    private class Pending(val server: String, val verifier: String)

    @Serializable
    private class Token(@SerialName("access_token") val accessToken: String)

    @Serializable
    private class Account(val id: String, val username: String = "", val bot: Boolean = false)

    private val json: Json = Json { ignoreUnknownKeys = true }

    private val redirectUri: String = "$publicUrl$CALLBACK_PATH"

    private fun page(vararg parameters: Pair<String, String>): String =
        URLBuilder("$publicUrl$PAGE_PATH").apply { parameters.forEach { (name, value) -> this.parameters.append(name, value) } }.buildString()

    /** [refusal], told to the page of the installation. */
    fun refused(refusal: Refusal): Outcome.Refused = Outcome.Refused(refusal, page("error" to refusal.code))

    private fun secret(): String = ByteArray(32).also(random::nextBytes).let(Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)::encode)

    private suspend fun <T> read(response: HttpResponse, serializer: KSerializer<T>): T {
        check(response.status.isSuccess()) { "HTTP ${response.status.value} for ${response.call.request.url.encodedPath}" }
        return json.decodeFromString(serializer, response.bodyAsText())
    }

    private suspend fun selfServiceCount(): Int = configs.all().count { it.id.startsWith(PREFIX) }

    /** The first step: the authorisation page of [input], the server of the account as typed (`piaille.fr`, its URL). */
    suspend fun start(input: String): Outcome =
        guarded {
            val server = publicHost(input) ?: return@guarded refused(Refusal.SERVER)
            if (selfServiceCount() >= maxBots) return@guarded refused(Refusal.FULL)
            val version =
                runCatching { read(http.get("https://$server/api/v2/instance"), Instance.serializer()).version }
                    .getOrElse {
                        logger.info { "Bot installation: $server not reached as a Mastodon server: $it" }
                        return@guarded refused(Refusal.SERVER)
                    }
            if (!supported(version)) return@guarded refused(Refusal.VERSION)
            val app = application(server)
            val state = secret()
            val verifier = secret()
            store.put("$STATE_KEY$state", json.encodeToString(Pending.serializer(), Pending(server, verifier)), STATE_TTL)
            val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
            Outcome.Authorize(
                URLBuilder("https://$server/oauth/authorize").apply {
                    parameters.append("response_type", "code")
                    parameters.append("client_id", app.clientId)
                    parameters.append("redirect_uri", redirectUri)
                    parameters.append("scope", SCOPES)
                    parameters.append("state", state)
                    parameters.append("code_challenge", challenge)
                    parameters.append("code_challenge_method", "S256")
                    // the login asked again: not the personal account open in the browser by mistake
                    parameters.append("force_login", "true")
                }.buildString(),
            )
        }

    /** The OAuth application of [server], registered the first time, kept [APP_TTL]. */
    private suspend fun application(server: String): Application {
        store.get("$APP_KEY$server")?.let { return json.decodeFromString(Application.serializer(), it) }
        val response =
            http.submitForm(
                "https://$server/api/v1/apps",
                parameters {
                    append("client_name", appName)
                    append("redirect_uris", redirectUri)
                    append("scopes", SCOPES)
                    append("website", publicUrl)
                },
            )
        val app = read(response, Application.serializer())
        store.put("$APP_KEY$server", json.encodeToString(Application.serializer(), app), APP_TTL)
        return app
    }

    /**
     * The second step, on the return of the server with the [code] of the authorisation [state] (or the [error] of the
     * server): the account enrolled, its pushes sent to `<pushBase><id>`.
     */
    suspend fun finish(code: String?, state: String?, error: String?, pushBase: String): Outcome =
        guarded {
            val pending =
                state?.let { store.take("$STATE_KEY$it") }?.let { json.decodeFromString(Pending.serializer(), it) }
                    ?: return@guarded refused(Refusal.EXPIRED)
            val authorization = code?.takeIf { error == null } ?: return@guarded refused(Refusal.DENIED)
            val server = pending.server
            val app = application(server)
            val response =
                http.submitForm(
                    "https://$server/oauth/token",
                    parameters {
                        append("grant_type", "authorization_code")
                        append("code", authorization)
                        append("client_id", app.clientId)
                        append("client_secret", app.clientSecret)
                        append("redirect_uri", redirectUri)
                        append("code_verifier", pending.verifier)
                        append("scope", SCOPES)
                    },
                )
            val token = read(response, Token.serializer()).accessToken
            val account = credentials(server, token)
            val refusal =
                when {
                    !account.bot -> Refusal.NOT_BOT
                    operatorBot(server, account.id) -> Refusal.OPERATOR
                    else -> null
                }
            if (refusal != null) {
                revoke(server, app, token)
                return@guarded refused(refusal)
            }
            val all = configs.all()
            val previous = all.firstOrNull { it.id.startsWith(PREFIX) && it.server == server && it.account == account.id }
            if (previous == null && all.count { it.id.startsWith(PREFIX) } >= maxBots) {
                revoke(server, app, token)
                return@guarded refused(Refusal.FULL)
            }
            val id = previous?.id ?: newId()
            val config = enroll(id, server, token, "$pushBase$id").copy(account = account.id)
            writer.write(config)
            previous?.let { revoke(server, app, it.token) }
            val handle = "@${account.username}@$server"
            logger.info { "Bot installation: bot $id installed on $handle${if (previous != null) " again" else ""}" }
            Outcome.Installed(handle, page("installed" to handle))
        }

    private suspend fun credentials(server: String, token: String): Account =
        read(http.get("https://$server/api/v1/accounts/verify_credentials") { bearerAuth(token) }, Account.serializer())

    /** Whether the account [accountId] of [server] is answered by a bot of the operator (not in self-service). */
    private suspend fun operatorBot(server: String, accountId: String): Boolean =
        configs.all()
            .filter { !it.id.startsWith(PREFIX) && it.server.equals(server, ignoreCase = true) }
            .any { bot -> (bot.account ?: runCatching { credentials(server, bot.token).id }.getOrNull()) == accountId }

    /** Revokes [token] on [server], whatever happens: a token not used must not be left valid. */
    private suspend fun revoke(server: String, app: Application, token: String) {
        runCatching {
            http.submitForm(
                "https://$server/oauth/revoke",
                parameters {
                    append("client_id", app.clientId)
                    append("client_secret", app.clientSecret)
                    append("token", token)
                },
            )
        }.onFailure { logger.warn { "Bot installation: token not revoked on $server: ${it::class.simpleName}" } }
    }

    private fun newId(): String =
        PREFIX + String(CharArray(ID_LENGTH) { ID_CHARS[random.nextInt(ID_CHARS.length)] })

    /** [block], its failures reported and refused as [Refusal.FAILED]. */
    private suspend fun guarded(block: suspend () -> Outcome): Outcome =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the type only: the text of an error of the server or of the JSON parser may quote a token
            logger.warn { "Bot failure: installation failed (${e::class.simpleName})" }
            refused(Refusal.FAILED)
        }

    /**
     * The host of the Mastodon server [input] (`piaille.fr`, `https://piaille.fr/@me`, `@me@piaille.fr`), lowercase, if it
     * is a domain name whose addresses are all public: null otherwise.
     */
    internal fun publicHost(input: String): String? {
        val host =
            input.trim().lowercase()
                .removePrefix("https://").removePrefix("http://")
                .substringBefore('/')
                .substringAfterLast('@')
        if (!HOST.matches(host)) return null
        val addresses = runCatching { resolve(host) }.getOrNull()
        return host.takeIf { !addresses.isNullOrEmpty() && addresses.all(::public) }
    }

    companion object {
        /** The prefix of the ids of the bots installed in self-service. */
        const val PREFIX: String = "s-"

        /** The path of the first step, the form of the page of the installation posting `server`. */
        const val INSTALL_PATH: String = "/bot/install"

        /** The path of the return of the servers. */
        const val CALLBACK_PATH: String = "/bot/install/callback"

        /** The page of the installation, told the outcome. */
        const val PAGE_PATH: String = "/v/bot-install"

        /** The scopes of the bots: the same as those enrolled by hand (docs/MASTODON-BOT.md). */
        const val SCOPES: String = "profile read:notifications write:statuses write:media write:notifications push"

        /** How long an authorisation may take. */
        val STATE_TTL: Duration = Duration.ofMinutes(10)

        /** How long the OAuth application of a server is kept before being registered again. */
        val APP_TTL: Duration = Duration.ofDays(30)

        private const val STATE_KEY: String = "install#state#"
        private const val APP_KEY: String = "install#app#"
        private const val ID_LENGTH: Int = 20
        private const val ID_CHARS: String = "abcdefghijklmnopqrstuvwxyz234567"

        /** A domain name, its last label starting with a letter: no IP address, no port. */
        private val HOST: Regex = Regex("""(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]""")

        /** Whether [version] (`4.4.0`, `4.5.0-beta.1`, `4.4.3+glitch`) is Mastodon 4.4 or later. */
        internal fun supported(version: String): Boolean {
            val (major, minor) = Regex("""^(\d+)\.(\d+)""").find(version)?.destructured ?: return false
            return major.toInt() > 4 || major.toInt() == 4 && minor.toInt() >= 4
        }

        /** Whether [address] is public: not loopback, private, link-local, shared (CGNAT), unique local, multicast… */
        internal fun public(address: InetAddress): Boolean {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            val second = bytes.getOrNull(1)?.toInt()?.and(0xff) ?: 0
            return !(
                address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                    address.isSiteLocalAddress || address.isMulticastAddress ||
                    (bytes.size == 4 && (first == 0 || first == 100 && second in 64..127 || first >= 240)) ||
                    (bytes.size == 16 && (first and 0xfe) == 0xfc)
            )
        }
    }
}

/** The values of the installation in memory (the tests, the server in Docker). */
class InMemoryInstallStore(private val clock: Clock = Clock.systemUTC()) : InstallStore {
    private class Entry(val value: String, val expiresAt: Instant)

    private val entries: MutableMap<String, Entry> = ConcurrentHashMap()

    override suspend fun get(key: String): String? = entries[key]?.takeIf { it.expiresAt.isAfter(clock.instant()) }?.value

    override suspend fun put(key: String, value: String, ttl: Duration) {
        entries[key] = Entry(value, clock.instant().plus(ttl))
    }

    override suspend fun take(key: String): String? = entries.remove(key)?.takeIf { it.expiresAt.isAfter(clock.instant()) }?.value
}
