package org.litote.motis.mcp.lambda

import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.MotisMcpConfig
import org.litote.motis.mcp.ServerStores

/** The gateway to the MOTIS server of [config], with the real-time sources and the caches of [stores]. */
fun motisGateway(config: MotisMcpConfig, stores: ServerStores): MotisGateway {
    val motis = config.clientConfiguration()
    return MotisGateway(
        motis,
        overlays = config.realtimeOverlays(motis.userAgent, trains = stores.sncfTrains),
        alertSources = config.alertSources(motis.userAgent, trains = stores.sncfTrains),
        repairShapes = config.repairShapes,
        sharedCache = stores.sharedCache,
        dataUpdate = stores.dataUpdate,
    )
}
