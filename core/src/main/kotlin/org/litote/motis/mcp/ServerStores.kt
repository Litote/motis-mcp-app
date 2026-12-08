package org.litote.motis.mcp

import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.cache.NoSharedCache
import org.litote.motis.mcp.cache.SharedCache
import org.litote.motis.mcp.cities.CityStationsStore
import org.litote.motis.mcp.cities.InMemoryCityStationsStore
import org.litote.motis.mcp.realtime.FeedStore
import org.litote.motis.mcp.realtime.sncf.SncfTrainReader
import org.litote.motis.mcp.reports.LogReportSink
import org.litote.motis.mcp.reports.ProblemReports
import org.litote.motis.mcp.reports.ReportSink

/**
 * Where the server keeps what outlives a tool call, given by the deliverable that runs it: by default in the process
 * (memory, logs), as a self-hosted server; the Lambda gives its own (DynamoDB, S3). Created once, shared by the server
 * instances of the process.
 *
 * [sharedCache] is the second level of the caches of the responses of MOTIS (see [MotisGateway]), its geocodings kept
 * until [dataUpdate], the daily switch of the MOTIS server to the data it imported (6 hours when null); [cityStations] the
 * stations of the journeys between cities (see [org.litote.motis.mcp.cities.CityJourneys]), [sncfFeeds] the feeds of
 * the SNCF refreshed out of the tool calls, null to download them in the tool calls (see
 * [org.litote.motis.mcp.realtime.sncf.SncfRealtimeOverlay]), [sncfTrains] the real time of the SNCF train by train,
 * read rather than the feeds when given (see [SncfTrainReader]), and [reports] where the problems reported are kept.
 */
class ServerStores(
    val sharedCache: SharedCache = NoSharedCache,
    val dataUpdate: DataUpdate? = null,
    val cityStations: CityStationsStore = InMemoryCityStationsStore(),
    val sncfFeeds: FeedStore? = null,
    val sncfTrains: SncfTrainReader? = null,
    reports: ReportSink = LogReportSink,
) {
    /** The problems reported, kept by the sink given: one per process, which bounds the reports an hour. */
    val problemReports: ProblemReports = ProblemReports(reports)
}
