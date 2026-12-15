package org.litote.motis.mcp.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import org.litote.motis.mcp.MotisGateway
import org.litote.motis.mcp.apps.AppViews
import org.litote.motis.mcp.apps.UiView
import org.litote.motis.mcp.dto.RentalProviderDto
import org.litote.motis.mcp.dto.RentalStationDto
import org.litote.motis.mcp.dto.RentalsResult
import org.litote.motis.mcp.dto.latLon
import org.litote.motis.mcp.dto.toDto
import kotlin.math.roundToInt

/** Stations with vehicles listed in the summary, closest first. */
private const val NEAREST_STATIONS: Int = 5

fun Server.addRentalTools(gateway: MotisGateway, views: AppViews) {
    motisTool(
        name = "rentals",
        labels = ToolLabels("Shared vehicles", "🚲 Finding shared vehicles…", "🚲 Shared vehicles found"),
        description =
            """
            Use this when the user looks for shared bikes, scooters or cars around a place, or asks whether some are
            available there (e.g. "are there shared bikes near Châtelet?", "where can I rent a scooter?"). Gives the
            real-time availability, which you cannot know without it: the sharing providers of the area (e.g. Vélib',
            Lime), their stations with the vehicles and free docks available now, and the free-floating vehicles,
            shown on a map. Not for public transport stops and lines (explore_area).
            """.trimIndent(),
        output = OutputSchema(RentalsResult.serializer(), RENTALS_VIEW_FIELDS),
        view = views[UiView.RENTALS],
        schema = {
            areaArguments()
            stringArray("providers", "Only these provider ids.")
            boolean("withVehicles", "Include free-floating vehicles (default true).")
            // MOTIS rentals have no language: the names of the providers and stations are those of the feeds
            string("language", "Preferred language of the place name, as ISO 639-1 code (e.g. fr, de).")
        },
    ) { args ->
        val (title, bbox) = args.area(gateway)
        val providers = args.stringList("providers")
        val withVehicles = args.boolean("withVehicles") ?: true
        val body = gateway.rentals(bbox = bbox, providers = providers, withVehicles = withVehicles)
        // a provider asked by id is kept, and without the vehicles a free-floating provider has nothing in the area
        val result = body.toDto(title, bbox, dropEmptyProviders = providers == null && withVehicles)
        val summary = rentalsSummary(title, result)
        // the stations and vehicles are for the map (up to a thousand of each): the summary tells the nearest to the model
        ToolOutput.of(summary, RentalsResult.serializer(), result, viewFields = RENTALS_VIEW_FIELDS)
    }
}

/** The stations and vehicles are for the map (up to a thousand of each): the summary tells the nearest to the model. */
private val RENTALS_VIEW_FIELDS: Set<String> = setOf("stations", "vehicles")

/** Line of a provider in the summary, with its [stations] shown on the map. */
private fun providerLine(p: RentalProviderDto, stations: List<RentalStationDto>): String =
    buildString {
        append("- ${p.name} (id=\"${p.id}\"${p.operator?.let { ", operator $it" } ?: ""}): ${p.formFactors.joinToString(",")}")
        append(", ${p.stations} station(s) or parking spot(s)")
        if (p.stations > 0) append(" with ${p.stationVehicles} vehicle(s) available")
        if (stations.isNotEmpty()) append(" (${stations.count { it.vehiclesAvailable > 0 }} shown with vehicles)")
        append(", ${p.vehicles} free-floating vehicle(s)")
        if (p.areaVehicles > 0) append(", ${p.areaVehicles} vehicle(s) reported for its whole service area (not located)")
    }

/** Line of a station of [provider] in the summary: its address when its name is an internal id of the provider. */
private fun stationLine(s: RentalStationDto, provider: String): String {
    val distance = s.distanceKm?.let { " — ${(it * 1000).roundToInt()} m" } ?: ""
    val name = s.address ?: if (s.unnamed) "parking spot at ${latLon(s.lat, s.lon)}" else s.name
    return "- $name ($provider): ${s.vehiclesAvailable} vehicle(s)$distance"
}

/**
 * Summary for the model. Station counts are given per provider, not added up: free-floating operators report their
 * parking spots as stations, which would make a total meaningless next to docking stations.
 */
internal fun rentalsSummary(title: String, result: RentalsResult): String =
    buildString {
        appendLine("Shared mobility around $title: ${result.providers.size} provider(s).")
        result.providers.forEach { appendLine(providerLine(it, result.stations.filter { s -> s.providerId == it.id })) }
        val nearest = result.stations.filter { it.vehiclesAvailable > 0 && it.isRenting }.take(NEAREST_STATIONS)
        if (nearest.isNotEmpty()) {
            val names = result.providers.associate { it.id to it.name }
            appendLine("Nearest stations with vehicles:")
            nearest.forEach { appendLine(stationLine(it, names[it.providerId] ?: it.providerId)) }
        }
        if (result.stations.size < result.totalStations || result.vehicles.size < result.totalVehicles) {
            appendLine("Only the closest ${result.stations.size} stations and ${result.vehicles.size} vehicles are shown on the map.")
        }
    }.trimEnd()
