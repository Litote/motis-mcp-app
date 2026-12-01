package org.litote.motis.mcp.realtime

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.NoSuchKey
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.client.config.RequestHttpChecksumConfig
import aws.smithy.kotlin.runtime.net.url.Url
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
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

/** Feeds in the S3 [bucket]: the time they were written is their `Last-Modified`. */
class S3FeedStore(private val client: S3Client, private val bucket: String) : FeedStore {
    override suspend fun read(key: String): StoredFeed? =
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
        /**
         * Client of the AWS [region], with the default AWS credentials. [endpoint] replaces the endpoint of the region
         * (path-style addressing), e.g. a mock of S3.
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
