package org.litote.motis.mastodon

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.prepareForm
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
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

    /** Takes [key] for [ttl], if no one holds it: false otherwise. */
    suspend fun claim(key: String, ttl: Duration): Boolean

    /** Gives [key] back. */
    suspend fun release(key: String)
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
 * [http] calls the Mastodon servers: without redirects (a server cannot send it elsewhere), and with a resolver checking
 * at each connection that the addresses are public, as [resolve] does for the name typed: the function does not call a
 * private network for whoever gives its name, even one whose answers change (DNS rebinding). The responses are read up
 * to [MAX_BODY]. Two installations of the same account, or two new bots, are not made at the same time ([InstallStore.claim]).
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
    /** Told each configuration written: the bots running read it at once (an account installed again has new keys). */
    private val installed: suspend (BotConfig) -> Unit = {},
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

    /** An authorisation under way, with the application it was asked for (whatever happens to that of the server meanwhile). */
    @Serializable
    private class Pending(val server: String, val verifier: String, val app: Application)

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

    /** The JSON of [statement], read up to [MAX_BODY]: a server cannot fill the memory of the function. */
    private suspend fun <T> read(statement: HttpStatement, serializer: KSerializer<T>): T =
        statement.execute { response ->
            check(response.status.isSuccess()) { "HTTP ${response.status.value} for ${response.call.request.url.encodedPath}" }
            check((response.contentLength() ?: 0) <= MAX_BODY) { "Response too large" }
            val bytes = response.bodyAsChannel().readRemaining(MAX_BODY + 1L).readByteArray()
            check(bytes.size <= MAX_BODY) { "Response too large" }
            json.decodeFromString(serializer, bytes.decodeToString())
        }

    /** Whether [statement] succeeds, its body not read. */
    private suspend fun succeeds(statement: HttpStatement): Boolean = statement.execute { it.status.isSuccess() }

    private suspend fun selfServiceCount(): Int = configs.all().count { it.id.startsWith(PREFIX) }

    /** The first step: the authorisation page of [input], the server of the account as typed (`piaille.fr`, its URL). */
    suspend fun start(input: String): Outcome =
        guarded {
            val server = publicHost(input) ?: return@guarded refused(Refusal.SERVER)
            if (selfServiceCount() >= maxBots) return@guarded refused(Refusal.FULL)
            val version =
                runCatching { read(http.prepareGet("https://$server/api/v2/instance"), Instance.serializer()).version }
                    .getOrElse {
                        logger.info { "Bot installation: $server not reached as a Mastodon server: $it" }
                        return@guarded refused(Refusal.SERVER)
                    }
            if (!supported(version)) return@guarded refused(Refusal.VERSION)
            val app = application(server)
            val state = secret()
            val verifier = secret()
            store.put("$STATE_KEY$state", json.encodeToString(Pending.serializer(), Pending(server, verifier, app)), STATE_TTL)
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

    /**
     * The OAuth application of [server], registered the first time, kept [APP_TTL] (in practice for good: the tokens are
     * revoked with the application that issued them, kept in their configuration).
     */
    private suspend fun application(server: String): Application {
        store.get("$APP_KEY$server")?.let { return json.decodeFromString(Application.serializer(), it) }
        val response =
            http.prepareForm(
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
            val app = pending.app
            val response =
                http.prepareForm(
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
            // from here, the token is revoked unless the bot is installed: none left valid and unknown
            var subscribed = false
            try {
                install(server, app, token, pushBase) { subscribed = true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (subscribed) unsubscribe(server, token)
                revoke(server, app.clientId, app.clientSecret, token)
                throw e
            }
        }

    /** Installs the account of [token], once the authorisation given: [subscribed] told once its pushes are subscribed. */
    private suspend fun install(server: String, app: Application, token: String, pushBase: String, subscribed: () -> Unit): Outcome {
        val account = credentials(server, token)
        val refusal =
            when {
                !account.bot -> Refusal.NOT_BOT
                operatorBot(server, account.id) -> Refusal.OPERATOR
                else -> null
            }
        if (refusal != null) {
            revoke(server, app.clientId, app.clientSecret, token)
            return refused(refusal)
        }
        val accountKey = "$ACCOUNT_KEY$server#${account.id}"
        check(store.claim(accountKey, LOCK_TTL)) { "Installation of the account under way" }
        try {
            val previous = configs.all().firstOrNull { it.id.startsWith(PREFIX) && it.server == server && it.account == account.id }
            if (previous != null) return installed(previous.id, server, app, token, pushBase, account, previous, subscribed)
            // a new bot: one at a time, under the most bots
            check(store.claim(NEW_KEY, LOCK_TTL)) { "Installation of another bot under way" }
            try {
                if (selfServiceCount() >= maxBots) {
                    revoke(server, app.clientId, app.clientSecret, token)
                    return refused(Refusal.FULL)
                }
                return installed(newId(), server, app, token, pushBase, account, null, subscribed)
            } finally {
                store.release(NEW_KEY)
            }
        } finally {
            store.release(accountKey)
        }
    }

    /** The account enrolled under [id], its configuration written, the [previous] one's token revoked. */
    private suspend fun installed(
        id: String,
        server: String,
        app: Application,
        token: String,
        pushBase: String,
        account: Account,
        previous: BotConfig?,
        subscribed: () -> Unit,
    ): Outcome {
        val config = enroll(id, server, token, "$pushBase$id").copy(account = account.id, clientId = app.clientId, clientSecret = app.clientSecret)
        subscribed()
        writer.write(config)
        runCatching { installed(config) }.onFailure { logger.warn { "Bot installation: bot $id not reloaded (${it::class.simpleName})" } }
        previous?.let { old ->
            // with the application that issued it, if known
            revoke(server, old.clientId ?: app.clientId, old.clientSecret ?: app.clientSecret, old.token)
        }
        val handle = "@${account.username}@$server"
        logger.info { "Bot installation: bot $id installed on $handle${if (previous != null) " again" else ""}" }
        return Outcome.Installed(handle, page("installed" to handle))
    }

    private suspend fun credentials(server: String, token: String): Account =
        read(http.prepareGet("https://$server/api/v1/accounts/verify_credentials") { bearerAuth(token) }, Account.serializer())

    /**
     * Whether the account [accountId] of [server] is answered by a bot of the operator (not in self-service): fails when
     * one of them on that server cannot tell its account.
     */
    private suspend fun operatorBot(server: String, accountId: String): Boolean =
        configs.all()
            .filter { !it.id.startsWith(PREFIX) && it.server.equals(server, ignoreCase = true) }
            .any { bot -> (bot.account ?: credentials(server, bot.token).id) == accountId }

    /** Revokes [token] on [server], issued to the application [clientId]: a token not used must not be left valid. */
    private suspend fun revoke(server: String, clientId: String, clientSecret: String, token: String) {
        val revoked =
            runCatching {
                succeeds(
                    http.prepareForm(
                        "https://$server/oauth/revoke",
                        parameters {
                            append("client_id", clientId)
                            append("client_secret", clientSecret)
                            append("token", token)
                        },
                    ),
                )
            }
        if (revoked.getOrNull() != true) {
            logger.warn { "Bot failure: installation, token not revoked on $server (${revoked.exceptionOrNull()?.let { it::class.simpleName } ?: "refused"})" }
        }
    }

    /** Removes the subscription of [token] to its mentions on [server]. */
    private suspend fun unsubscribe(server: String, token: String) {
        val removed = runCatching { succeeds(http.prepareDelete("https://$server/api/v1/push/subscription") { bearerAuth(token) }) }
        if (removed.getOrNull() != true) logger.warn { "Bot failure: installation, push subscription not removed on $server" }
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
        val APP_TTL: Duration = Duration.ofDays(3650)

        /** How long an installation holds its locks at most. */
        val LOCK_TTL: Duration = Duration.ofMinutes(2)

        /** The largest response of a Mastodon server read. */
        const val MAX_BODY: Int = 64 * 1024

        private const val STATE_KEY: String = "install#state#"
        private const val APP_KEY: String = "install#app#"
        private const val ACCOUNT_KEY: String = "install#account#"
        private const val NEW_KEY: String = "install#new"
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
        fun public(address: InetAddress): Boolean {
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

    override suspend fun claim(key: String, ttl: Duration): Boolean {
        val now = clock.instant()
        var claimed = false
        entries.compute(key) { _, entry ->
            if (entry == null || !entry.expiresAt.isAfter(now)) {
                claimed = true
                Entry("", now.plus(ttl))
            } else {
                entry
            }
        }
        return claimed
    }

    override suspend fun release(key: String) {
        entries.remove(key)
    }
}
