package org.litote.motis.mcp.realtime

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.NoSuchKey
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A feed written by the refresh of the feeds: its content, and when it was written (the age of its data). */
class StoredFeed(val bytes: ByteArray, val writtenAt: Instant)

/**
 * Feeds refreshed out of the tool calls (on AWS, by a scheduled Lambda into S3), read by the tool calls: a read of about
 * 1 MB in the region rather than the download and the parsing of the feed of the operator.
 */
interface FeedStore {
    /** The feed of [key], null when it was never written. */
    suspend fun read(key: String): StoredFeed?

    suspend fun write(key: String, bytes: ByteArray)
}

/** A read of a [FeedStore] without an answer in time: an error, unlike the cancellation of its caller. */
class FeedStoreTimeoutException(timeout: Duration) : Exception("no answer within $timeout")

/**
 * Feeds in the S3 [bucket]: the time they were written is their `Last-Modified`. A read without an answer within
 * [readTimeout] fails with a [FeedStoreTimeoutException], leaving the rest of the timeout of its load to the download
 * of the feed (see `SncfFeedReader`).
 */
class S3FeedStore(
    private val client: S3Client,
    private val bucket: String,
    private val readTimeout: Duration = READ_TIMEOUT,
) : FeedStore {
    override suspend fun read(key: String): StoredFeed? =
        // a list: a missing feed (null) is not a timeout
        (withTimeoutOrNull(readTimeout) { listOfNotNull(readNow(key)) } ?: throw FeedStoreTimeoutException(readTimeout)).firstOrNull()

    private suspend fun readNow(key: String): StoredFeed? =
        try {
            val request =
                GetObjectRequest {
                    bucket = this@S3FeedStore.bucket
                    this.key = key
                }
            client.getObject(request) { response ->
                StoredFeed(
                    bytes = checkNotNull(response.body) { "no body" }.toByteArray(),
                    writtenAt = Instant.fromEpochSeconds(checkNotNull(response.lastModified) { "no Last-Modified" }.epochSeconds),
                )
            }
        } catch (e: NoSuchKey) {
            null
        }

    override suspend fun write(key: String, bytes: ByteArray) {
        client.putObject {
            bucket = this@S3FeedStore.bucket
            this.key = key
            body = ByteStream.fromBytes(bytes)
            contentType = "application/octet-stream"
        }
    }

    companion object {
        /** Bound of a read: a feed of about 1 MB in the region, read in less than 100 ms. */
        val READ_TIMEOUT: Duration = 1.seconds

        /**
         * Client of the AWS [region], with the default AWS credentials. [endpoint] replaces the endpoint of the region
         * (path-style addressing), e.g. a mock of S3. Its timeouts are short (defaults of 10 or 30 seconds): a slow S3
         * fails the read, which the tool calls replace by the download of the feed.
         */
        fun create(bucket: String, region: String, endpoint: String? = null): S3FeedStore =
            S3FeedStore(
                S3Client {
                    this.region = region
                    endpoint?.let {
                        endpointUrl = Url.parse(it)
                        forcePathStyle = true
                    }
                    // a checksum only when the operation requires one: a plain body rather than an aws-chunked one
                    requestChecksumCalculation = RequestHttpChecksumConfig.WHEN_REQUIRED
                    httpClient {
                        connectTimeout = 1.seconds
                        connectionAcquireTimeout = 1.seconds
                        socketReadTimeout = 2.seconds
                        socketWriteTimeout = 5.seconds
                    }
                },
                bucket,
            )
    }
}

/** Feeds in memory, written now by the [clock]: tests, and a process without S3. */
class InMemoryFeedStore(private val clock: Clock = Clock.System) : FeedStore {
    private val feeds = ConcurrentHashMap<String, StoredFeed>()

    override suspend fun read(key: String): StoredFeed? = feeds[key]

    override suspend fun write(key: String, bytes: ByteArray) {
        feeds[key] = StoredFeed(bytes, clock.now())
    }

    fun put(key: String, feed: StoredFeed) {
        feeds[key] = feed
    }
}
