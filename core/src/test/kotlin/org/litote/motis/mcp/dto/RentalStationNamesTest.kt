package org.litote.motis.mcp.dto

import kotlinx.serialization.json.Json
import org.litote.motis.client.client.MapClient
import kotlin.test.Test
import kotlin.test.assertEquals

private val json: Json = Json { ignoreUnknownKeys = true }

class RentalStationNamesTest {
    private val rentals: MapClient.RentalsResponseBody =
        json.decodeFromString<MapClient.RentalsResponseBody>(RentalStationNamesTest::class.java.getResource("/rentals-paris.json")!!.readText())

    private fun names(vararg names: String): List<Pair<String, Boolean>> {
        val station = rentals.stations.first()
        val stations = names.mapIndexed { i, name -> station.copy(id = "s$i", name = name) }
        return rentals.copy(stations = stations).toDto("Paris", null).stations.map { it.name to it.unnamed }
    }

    @Test
    fun `the internal ids and notes of the providers are not names`() {
        val raw =
            listOf(
                "id_47388", "id_old889414G200509050637", "updated", "Audit Feb 26", "Pin audited Sep 25 Part 2 46",
                "August 1.9k missing pins", "Limitrophes Settings Update Jan 26", "name 12", "new name 3", "add name 4",
                "Merged Lat, lng with OpenData", "Automated report - added 28/09/2026", "feb' 4 routific 2", "PP 12",
                "PP_AUDIT_RFP_3", "Blocked Parking- Emilia Audit 2", "like scooters a", "suggested adds from automated report 1/2/2026",
            )

        assertEquals(raw.map { it to true }, names(*raw.toTypedArray()))
    }

    @Test
    fun `the real names are kept, without the tag of their category`() {
        assertEquals(
            listOf("Pont Neuf - Rivoli" to false, "4 RUE BALARD" to false, "12 rue Saint Maur" to false, "Updated Street" to false),
            names("Pont Neuf - Rivoli", "*MAIRIE* - 4 RUE BALARD", "*BIKE* -  12 rue Saint Maur", "Updated Street"),
        )
    }

    @Test
    fun `only the vehicles at a station shown are left out of those of the street`() {
        val dock = rentals.stations.first()
        val area = rentals.stations.single { it.numVehiclesAvailable > AREA_STATION_MIN_VEHICLES }
        // far from the stations: only their station tells where they are
        val vehicle = rentals.vehicles.single().copy(lat = 48.9, lon = 2.4)
        val vehicles =
            listOf(
                vehicle.copy(id = "docked", providerId = dock.providerId, stationId = dock.id),
                vehicle.copy(id = "area", providerId = area.providerId, stationId = area.id),
                vehicle.copy(id = "elsewhere", providerId = dock.providerId, stationId = "not in this area"),
            )

        assertEquals(listOf("area", "elsewhere"), rentals.copy(vehicles = vehicles).toDto("Paris", null).vehicles.map { it.id })
    }
}
