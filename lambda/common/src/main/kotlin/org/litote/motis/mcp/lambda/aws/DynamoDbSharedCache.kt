package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.dynamodb.putItem
import aws.smithy.kotlin.runtime.net.url.Url
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.litote.motis.mcp.cache.SHARED_CACHE_SCOPE
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cache.SharedValue

private val logger: KLogger = KotlinLogging.logger {}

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
    private val inFlight: AtomicInteger = AtomicInteger()

    /** Whether a failure was already logged as a warning: the next ones in debug. */
    private val failureLogged: AtomicBoolean = AtomicBoolean()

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
        private const val K: String = "k"
        private const val V: String = "v"
        private const val EXPIRES_AT: String = "expiresAt"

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
