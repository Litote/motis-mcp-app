package org.litote.motis.mcp.cache

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.putItem
import aws.smithy.kotlin.runtime.net.url.Url
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/** A value of a [SharedCache], and how long it is still to be kept: an in-memory copy is not kept longer. */
class SharedValue(val bytes: ByteArray, val ttl: Duration)

/**
 * Responses of the data sources shared by the processes (on AWS, by the Lambda instances): the second level of the
 * in-memory caches ([org.litote.motis.mcp.TtlCache]), read after their miss. A cold instance gets there what another one
 * loaded. Its reads and writes never fail: a failure, or an answer too slow, is a miss.
 */
interface SharedCache {
    /** The value of [key], null when missing, expired or not read in time. */
    suspend fun get(key: String): SharedValue?

    /** Keeps [value] under [key] for [ttl]. */
    suspend fun put(key: String, value: ByteArray, ttl: Duration)

    /**
     * Opens its connection, e.g. when a Lambda instance starts: the first read of a new client (DNS, TLS) would be slower
     * than the bound of a read, a miss.
     */
    suspend fun warmUp() = Unit
}

/** No shared cache: the in-memory caches only. */
object NoSharedCache : SharedCache {
    override suspend fun get(key: String): SharedValue? = null

    override suspend fun put(key: String, value: ByteArray, ttl: Duration) = Unit
}

/** Shared cache of the process: tests, and a process without DynamoDB. */
class InMemorySharedCache(private val clock: Clock = Clock.System) : SharedCache {
    private class Entry(val value: ByteArray, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Keys written, in order: tests. */
    val writes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Lifetime of the values written, by key: tests. */
    val ttls: MutableMap<String, Duration> = ConcurrentHashMap()

    override suspend fun get(key: String): SharedValue? =
        entries[key]?.let { entry -> (entry.expiresAt - clock.now()).takeIf { it.isPositive() }?.let { SharedValue(entry.value, it) } }

    override suspend fun put(key: String, value: ByteArray, ttl: Duration) {
        writes += key
        ttls[key] = ttl
        entries[key] = Entry(value, clock.now() + ttl)
    }
}

/**
 * Shared cache in the DynamoDB table [table] (partition key `k`, string; TTL attribute `expiresAt`): items
 * `{k, v (bytes), expiresAt}`, the key being the SHA-256 of the key of the value prefixed by [namespace] (e.g. the URL
 * of the MOTIS server, its responses not those of another one). A read without an answer within [readTimeout] is a miss
 * (the data source is called instead); a value of more than [maxBytes] is not written (a write costs a unit per KB, an
 * item at most 400 KB). DynamoDB deletes the expired items up to a few days late: their expiry is checked when read.
 *
 * A request beyond its bound ends in [scope] rather than being cancelled (cut in the middle, its HTTP connection would be
 * closed, the next request opening another one, slower than the bound of a read); at most [maxInFlight] of them, beyond
 * which a request is a miss without being sent (DynamoDB slow or unreachable). The client of [create] makes one attempt
 * with short timeouts: such a request ends within about a second.
 */
class DynamoDbSharedCache(
    private val client: DynamoDbClient,
    private val table: String,
    private val namespace: String,
    private val readTimeout: Duration = READ_TIMEOUT,
    private val maxBytes: Int = MAX_BYTES,
    private val clock: Clock = Clock.System,
    private val writeTimeout: Duration = WRITE_TIMEOUT,
    private val scope: CoroutineScope = SHARED_CACHE_SCOPE,
    private val maxInFlight: Int = MAX_IN_FLIGHT,
) : SharedCache {
    private val inFlight = AtomicInteger()

    /** Whether a failure was already logged as a warning: the next ones in debug. */
    private val failureLogged = AtomicBoolean()

    /** The result of [request], run in [scope] and waited for at most [bound], null beyond it or when too many run. */
    private suspend fun <R> bounded(bound: Duration, request: suspend () -> R): R? {
        if (inFlight.incrementAndGet() > maxInFlight) {
            inFlight.decrementAndGet()
            return null
        }
        val call =
            scope.async {
                try {
                    request()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        return withTimeoutOrNull(bound) { call.await() }
    }

    /** Logs [e]: the first failure as a warning (e.g. a table or a permission missing), the next ones in debug. */
    private fun failed(what: String, e: Exception) {
        if (failureLogged.compareAndSet(false, true)) {
            logger.warn { "Shared cache $what ($e): a miss, the next failures logged in debug" }
        } else {
            logger.debug(e) { "Shared cache $what: $e" }
        }
    }

    override suspend fun get(key: String): SharedValue? =
        try {
            bounded(readTimeout) {
                client
                    .getItem {
                        tableName = table
                        this.key = mapOf(K to AttributeValue.S(hash(key)))
                    }.item
            }?.let { item ->
                val expiresAt = item[EXPIRES_AT]?.asN()?.toLongOrNull()?.let(Instant::fromEpochSeconds)
                val ttl = expiresAt?.minus(clock.now())?.takeIf { it.isPositive() }
                val bytes = item[V]?.asB()
                if (ttl != null && bytes != null) SharedValue(bytes, ttl) else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed("not read", e)
            null
        }

    override suspend fun warmUp() {
        try {
            bounded(WARM_UP_TIMEOUT) {
                client.getItem {
                    tableName = table
                    this.key = mapOf(K to AttributeValue.S("warm-up"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed("not warmed up", e)
        }
    }

    override suspend fun put(key: String, value: ByteArray, ttl: Duration) {
        if (value.size > maxBytes) return
        try {
            bounded(writeTimeout) {
                client.putItem {
                    tableName = table
                    item =
                        mapOf(
                            K to AttributeValue.S(hash(key)),
                            V to AttributeValue.B(value),
                            EXPIRES_AT to AttributeValue.N((clock.now() + ttl).epochSeconds.toString()),
                        )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed("not written", e)
        }
    }

    private fun hash(key: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("$namespace\n$key".encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val K = "k"
        private const val V = "v"
        private const val EXPIRES_AT = "expiresAt"

        /** Bound of a read, in the region: about 10 ms when warm, beyond it the data source is called instead. */
        val READ_TIMEOUT: Duration = 150.milliseconds

        /** Bound of a write, in the region: about 10 ms when warm. */
        val WRITE_TIMEOUT: Duration = 300.milliseconds

        /** Bound of the first read of a new client, opening its connection. */
        val WARM_UP_TIMEOUT: Duration = 3.seconds

        /** Largest value written, compressed. */
        const val MAX_BYTES: Int = 100_000

        /** Requests running at most, those beyond their bound included. */
        const val MAX_IN_FLIGHT: Int = 16

        /**
         * Shared cache in [table] of the AWS [region], with the default credentials. [endpoint]: another endpoint than
         * the one of the region, e.g. DynamoDB Local. One attempt, short timeouts: a request ends within about a second,
         * a cache being called again by the next miss.
         */
        fun create(table: String, namespace: String, region: String, endpoint: String? = null): DynamoDbSharedCache =
            DynamoDbSharedCache(
                DynamoDbClient {
                    this.region = region
                    endpointUrl = endpoint?.let(Url::parse)
                    retryStrategy { maxAttempts = 1 }
                    httpClient {
                        connectTimeout = 1.seconds
                        connectionAcquireTimeout = 1.seconds
                        socketReadTimeout = 1.seconds
                        socketWriteTimeout = 1.seconds
                    }
                },
                table,
                namespace,
            )
    }
}

/** Requests to the shared cache, ending out of the tool calls that stopped waiting for them. */
internal val SHARED_CACHE_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("shared cache"))
