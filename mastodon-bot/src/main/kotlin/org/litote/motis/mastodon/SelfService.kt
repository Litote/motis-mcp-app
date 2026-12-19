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
import io.ktor.utils.io.readBuffer
import io.ktor.client.request.parameter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private val enroll: suspend (id: String, server: String, token: String, endpoint: String) -> BotConfig = { i, s, t, e -> org.litote.motis.mastodon.enroll(i, s, t, e, pushSdk(s, t, http)) },
    /** The longest time of each step ([STEP_TIMEOUT]). */
    private val stepTimeout: Duration = STEP_TIMEOUT,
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

        /** [MAX_PER_SERVER] bots installed already on the server of the account. */
        SERVER_FULL("server-full"),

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

    /** A Mastodon server: its [domain], that of its accounts (`example.com` for `social.example.com`). */
    @Serializable
    private class Instance(val domain: String = "", val version: String = "")

    @Serializable
    private class Application(
        @SerialName("client_id") val clientId: String,
        @SerialName("client_secret") val clientSecret: String,
    )

    /** An authorisation under way, with the application it was asked for (whatever happens to that of the server meanwhile). */
    @Serializable
    private class Pending(val server: String, val verifier: String, val app: Application, val domain: String = server)

    @Serializable
    private class Finger(val links: List<FingerLink> = emptyList())

    @Serializable
    private class FingerLink(val rel: String = "", val href: String? = null)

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
    private suspend fun <T> read(statement: HttpStatement, serializer: KSerializer<T>): T = statement.execute { parse(it, serializer) }

    private suspend fun <T> parse(response: HttpResponse, serializer: KSerializer<T>): T {
        check(response.status.isSuccess()) { "HTTP ${response.status.value} for ${response.call.request.url.encodedPath}" }
        check((response.contentLength() ?: 0) <= MAX_BODY) { "Response too large" }
        val bytes = response.bodyAsChannel().readBuffer(MAX_BODY + 1L).readByteArray()
        check(bytes.size <= MAX_BODY) { "Response too large" }
        return json.decodeFromString(serializer, bytes.decodeToString())
    }

    /** Whether [statement] succeeds, its body not read. */
    private suspend fun succeeds(statement: HttpStatement): Boolean = statement.execute { it.status.isSuccess() }

    /** The Mastodon server [server], null when it cannot be read. */
    private suspend fun instance(server: String): Instance? =
        attempt { read(http.prepareGet("https://$server/api/v2/instance"), Instance.serializer()) }
            ?: null.also { logger.info { "Bot installation: $server not reached as a Mastodon server" } }

    /**
     * The web domain of the server of the account [input] when typed as `@me@example.com` on [host], a domain whose
     * Mastodon runs on another (`social.example.com`): the host of the account WebFinger gives, if public.
     */
    private suspend fun webDomain(input: String, host: String): String? {
        val account = input.trim().lowercase().removePrefix("@").takeIf { '@' in it && '/' !in it && ':' !in it } ?: return null
        val finger = finger(host, account) ?: return null
        val self = finger.links.firstOrNull { it.rel == "self" }?.href ?: return null
        return publicHost(self)?.takeIf { it != host }
    }

    /**
     * The WebFinger of [account] on [host], or on the public host it redirects to ([hops] times at most: the redirect
     * Mastodon documents for a domain whose server runs on another), null when it cannot be read.
     */
    private suspend fun finger(host: String, account: String, hops: Int = 1): Finger? {
        val statement = http.prepareGet("https://$host/.well-known/webfinger") { parameter("resource", "acct:$account") }
        val (location, finger) =
            attempt {
                statement.execute { response ->
                    if (response.status.value in 300..399) {
                        response.headers[HttpHeaders.Location].orEmpty() to null
                    } else {
                        null to parse(response, Finger.serializer())
                    }
                }
            } ?: return null
        if (location == null) return finger
        // the host of the redirect checked as that typed, not followed by the client
        if (hops == 0) return null
        return finger(publicHost(location) ?: return null, account, hops - 1)
    }

    /** The first step: the authorisation page of [input], the server of the account as typed (`piaille.fr`, its URL). */
    suspend fun start(input: String): Outcome =
        guarded {
            withTimeoutOrNull(stepTimeout.toMillis()) { authorize(input) }
                ?: refused(Refusal.FAILED).also { logger.warn { "Bot failure: installation, first step too long" } }
        }

    private suspend fun authorize(input: String): Outcome {
        val host = publicHost(input) ?: return refused(Refusal.SERVER)
        // the most bots told at the end only: an account installed again does not add one
        var server = host
        var instance = instance(host)
        if (instance == null) {
            server = webDomain(input, host) ?: return refused(Refusal.SERVER)
            instance = instance(server) ?: return refused(Refusal.SERVER)
        }
        if (!supported(instance.version)) return refused(Refusal.VERSION)
        val app = application(server)
        val state = secret()
        val verifier = secret()
        store.put("$STATE_KEY$state", json.encodeToString(Pending.serializer(), Pending(server, verifier, app, instance.domain.lowercase().ifBlank { server })), STATE_TTL)
        val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
        return Outcome.Authorize(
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
     * The OAuth application of [server] for [redirectUri], registered the first time, kept [APP_TTL]: less than a day,
     * Mastodon deleting after a day an application without token (an installation given up, or refused). A bot keeps the
     * application of its token in its configuration, to revoke it.
     */
    private suspend fun application(server: String): Application {
        val key = "$APP_KEY$server#$redirectUri"
        store.get(key)?.let { return json.decodeFromString(Application.serializer(), it) }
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
        store.put(key, json.encodeToString(Application.serializer(), app), APP_TTL)
        return app
    }

    /** An authorisation given: the [token] of [server] issued to [app], for the bot's pushes on `<pushBase><id>`. */
    private class Grant(val server: String, val domain: String, val app: Application, val token: String, val pushBase: String) {
        /** Whether the pushes of [token] may have been subscribed. */
        @Volatile var subscribed: Boolean = false

        /** The outcome, once the configuration written: the installation is done whatever happens next. */
        @Volatile var done: Outcome? = null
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
            // not bounded by the step: a token issued must be read to be revoked if need be (bounded by the call only, a
            // token issued but not read in time left valid, unknown: the one known limit)
            val token = exchange(pending, authorization)
            val grant = Grant(pending.server, pending.domain, pending.app, token, pushBase)
            // from here, the token is revoked unless the bot is installed: none left valid and unknown
            val outcome =
                try {
                    withTimeoutOrNull(stepTimeout.toMillis()) { install(grant) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (grant.done == null) discard(grant)
                    throw e
                }
            outcome ?: grant.done ?: refused(Refusal.FAILED).also {
                logger.warn { "Bot failure: installation, second step too long" }
                discard(grant)
            }
        }

    /** The token of the authorisation [code] of [pending]. */
    private suspend fun exchange(pending: Pending, code: String): String {
        val response =
            http.prepareForm(
                "https://${pending.server}/oauth/token",
                parameters {
                    append("grant_type", "authorization_code")
                    append("code", code)
                    append("client_id", pending.app.clientId)
                    append("client_secret", pending.app.clientSecret)
                    append("redirect_uri", redirectUri)
                    append("code_verifier", pending.verifier)
                    append("scope", SCOPES)
                },
            )
        return read(response, Token.serializer()).accessToken
    }

    /** The token of [grant] revoked, its subscription removed if it may have been made. */
    private suspend fun discard(grant: Grant) {
        if (grant.subscribed) unsubscribe(grant.server, grant.token)
        revoke(grant.server, grant.app.clientId, grant.app.clientSecret, grant.token)
    }

    /** Installs the account of [grant], once the authorisation given. */
    private suspend fun install(grant: Grant): Outcome {
        val server = grant.server
        val account = credentials(server, grant.token)
        val refusal =
            when {
                !account.bot -> Refusal.NOT_BOT
                operatorBot(server, account.id) -> Refusal.OPERATOR
                else -> null
            }
        if (refusal != null) {
            discard(grant)
            return refused(refusal)
        }
        return locked("$ACCOUNT_KEY$server#${account.id}", "Installation of the account under way") {
            val previous = configs.all().firstOrNull { it.id.startsWith(PREFIX) && it.server == server && it.account == account.id }
            if (previous != null) {
                installed(grant, previous.id, account, previous)
            } else {
                // a new bot: one at a time, under the most bots, and under the most of its server (one person
                // controlling a server does not take every place)
                locked(NEW_KEY, "Installation of another bot under way") {
                    val installed = configs.all().filter { it.id.startsWith(PREFIX) }
                    val full =
                        when {
                            installed.size >= maxBots -> Refusal.FULL
                            installed.count { it.server == server } >= MAX_PER_SERVER -> Refusal.SERVER_FULL
                            else -> null
                        }
                    if (full != null) {
                        discard(grant)
                        refused(full)
                    } else {
                        installed(grant, newId(), account, null)
                    }
                }
            }
        }
    }

    /** [block] holding [key], failing with [busy] when another holds it: given back whatever happens. */
    private suspend fun locked(key: String, busy: String, block: suspend () -> Outcome): Outcome {
        check(store.claim(key, LOCK_TTL)) { busy }
        try {
            return block()
        } finally {
            withContext(NonCancellable) { store.release(key) }
        }
    }

    /** The account enrolled under [id], its configuration written, the [previous] one's token revoked. */
    private suspend fun installed(grant: Grant, id: String, account: Account, previous: BotConfig?): Outcome {
        val server = grant.server
        val app = grant.app
        grant.subscribed = true
        val config =
            enroll(id, server, grant.token, "${grant.pushBase}$id").copy(account = account.id, clientId = app.clientId, clientSecret = app.clientSecret)
        // the configuration written, the installation is done: nothing after stops it
        return withContext(NonCancellable) {
            writer.write(config)
            val handle = "@${account.username}@${grant.domain}"
            val outcome = Outcome.Installed(handle, page("installed" to handle))
            grant.done = outcome
            attempt { installed(config) } ?: logger.warn { "Bot installation: bot $id not reloaded" }
            previous?.let { old ->
                // with the application that issued it, if known
                revoke(server, old.clientId ?: app.clientId, old.clientSecret ?: app.clientSecret, old.token)
            }
            logger.info { "Bot installation: bot $id installed on $handle${if (previous != null) " again" else ""}" }
            outcome
        }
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
            attempt {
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
        if (revoked != true) logger.warn { "Bot failure: installation, token not revoked on $server" }
    }

    /** Removes the subscription of [token] to its mentions on [server]. */
    private suspend fun unsubscribe(server: String, token: String) {
        val removed = attempt { succeeds(http.prepareDelete("https://$server/api/v1/push/subscription") { bearerAuth(token) }) }
        if (removed != true) logger.warn { "Bot failure: installation, push subscription not removed on $server" }
    }

    private fun newId(): String =
        PREFIX + String(CharArray(ID_LENGTH) { ID_CHARS[random.nextInt(ID_CHARS.length)] })

    /** [block], null when it fails (its failure logged by type only): a cancellation goes on. */
    private suspend fun <T : Any> attempt(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug { "Bot installation: call failed (${e::class.simpleName})" }
            null
        }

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
    internal suspend fun publicHost(input: String): String? {
        val host =
            input.trim().lowercase()
                .removePrefix("https://").removePrefix("http://")
                .substringBefore('/')
                .substringAfterLast('@')
        if (!HOST.matches(host)) return null
        val addresses = resolved(host)
        return host.takeIf { !addresses.isNullOrEmpty() && addresses.all(::public) }
    }

    /**
     * The addresses of [host], null when not resolved in [RESOLVE_TIMEOUT]: the resolution of the JVM, blocking, is not
     * cut by the timeout of the step, but no longer holds it.
     */
    private suspend fun resolved(host: String): List<InetAddress>? {
        val lookup = resolving.async { resolve(host) }
        return try {
            withTimeoutOrNull(RESOLVE_TIMEOUT.toMillis()) { lookup.await() }.also { if (it == null) lookup.cancel() }
        } catch (e: CancellationException) {
            lookup.cancel()
            throw e
        } catch (e: Exception) {
            logger.debug { "Bot installation: $host not resolved (${e::class.simpleName})" }
            null
        }
    }

    companion object {
        /** Where the names are resolved, apart from the requests (their threads may outlive them). */
        private val resolving: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The longest time of the resolution of a name. */
        val RESOLVE_TIMEOUT: Duration = Duration.ofSeconds(3)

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
        val APP_TTL: Duration = Duration.ofHours(12)

        /**
         * The longest time of each step of an installation: a slow server does not hold the function, shared with the
         * pushes of the bots.
         */
        val STEP_TIMEOUT: Duration = Duration.ofSeconds(15)

        /** The most bots installed on one server. */
        const val MAX_PER_SERVER: Int = 5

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

        /**
         * Whether [address] is public: not loopback, private, link-local, shared (CGNAT), unique local, multicast,
         * reserved (IETF, benchmarks)…, nor an IPv6 address carrying an IPv4 one that is not (NAT64, 6to4,
         * IPv4-compatible), nor a tunnel (Teredo).
         */
        fun public(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address.map { it.toInt() and 0xff }
            if (bytes.size == 4) {
                val (first, second, third) = bytes
                return !(
                    first == 0 || first >= 240 ||
                        first == 100 && second in 64..127 ||
                        first == 192 && second == 0 && third == 0 ||
                        first == 198 && second in 18..19
                )
            }
            val prefix = bytes.take(12)
            return when {
                // unique local fc00::/7
                bytes[0] and 0xfe == 0xfc -> false
                // Teredo 2001:0::/32, local NAT64 64:ff9b:1::/48
                bytes.take(4) == listOf(0x20, 0x01, 0, 0) || bytes.take(6) == listOf(0, 0x64, 0xff, 0x9b, 0, 1) -> false
                // NAT64 64:ff9b::/96, IPv4-compatible ::a.b.c.d
                prefix == listOf(0, 0x64, 0xff, 0x9b) + List(8) { 0 } || prefix == List(12) { 0 } -> public(ipv4(bytes.drop(12)))
                // 6to4 2002:a.b.c.d::/48
                bytes[0] == 0x20 && bytes[1] == 0x02 -> public(ipv4(bytes.subList(2, 6)))
                else -> true
            }
        }

        private fun ipv4(bytes: List<Int>): InetAddress = InetAddress.getByAddress(ByteArray(4) { bytes[it].toByte() })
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
