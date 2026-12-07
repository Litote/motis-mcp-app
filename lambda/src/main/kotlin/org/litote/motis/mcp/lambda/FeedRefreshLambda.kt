package org.litote.motis.mcp.lambda

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.lambda.aws.AwsConfig
import org.litote.motis.mcp.realtime.sncf.SncfFeed
import org.litote.motis.mcp.realtime.sncf.SncfFeedRefresher

private val logger by lazy { KotlinLogging.logger("org.litote.motis.mcp.lambda.FeedRefreshLambda") }

/** Handler of the function refreshing the feeds (the `handler` of the Lambda, given in `_HANDLER`). */
internal const val REFRESH_HANDLER = "refresh"

/** Event of EventBridge Scheduler: the [feed] to refresh, an [SncfFeed.id]. */
@Serializable
internal class FeedRefreshEvent(val feed: String)

@Serializable
internal class FeedRefreshResult(val feed: String, val bytes: Int)

/**
 * Refresh of a feed of the SNCF into S3, run by EventBridge Scheduler (see infra/feeds.tf): the MCP Lambda reads it
 * rather than downloading and parsing it in a tool call. A failure fails the invocation, logged: the next schedule
 * refreshes it again.
 */
class FeedRefreshLambda(private val refresher: SncfFeedRefresher) {
    fun handle(event: String): String {
        // a malformed event or an unknown feed logged too: its failure would only be in the response of the runtime
        var feed: SncfFeed? = null
        try {
            val read = SncfFeed.byId(lambdaJson.decodeFromString<FeedRefreshEvent>(event).feed).also { feed = it }
            val bytes = runBlocking { refresher.refresh(read) }
            return lambdaJson.encodeToString(FeedRefreshResult(read.id, bytes))
        } catch (e: Exception) {
            logger.error(e) { "SNCF ${feed?.id ?: "feed of $event"} not refreshed: $e" }
            throw e
        }
    }
}

/**
 * Refresh of the feeds, configured from the environment (`MOTIS_SNCF_FEEDS_BUCKET`, `MOTIS_APP_CONTACT`), and of the
 * trains with `MOTIS_SNCF_TRAINS_TABLE`.
 */
fun createFeedRefreshLambda(): FeedRefreshLambda {
    val config = MotisMcpConfig.fromEnv()
    val aws = AwsConfig.fromEnv()
    // the store checked before the client of the feeds is created (and kept)
    val store = requireNotNull(aws.sncfFeedStore()) { "MOTIS_SNCF_FEEDS_BUCKET is required to refresh the SNCF feeds" }
    return FeedRefreshLambda(config.sncfFeedRefresher(config.userAgent(), store, aws.sncfTrainStore()))
}
