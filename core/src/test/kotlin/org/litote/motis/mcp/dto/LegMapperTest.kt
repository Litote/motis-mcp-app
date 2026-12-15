package org.litote.motis.mcp.dto

import org.litote.motis.client.model.EncodedPolyline
import org.litote.motis.client.model.Leg
import org.litote.motis.client.model.Mode
import org.litote.motis.client.model.Place
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class LegMapperTest {
    private val start: Instant = Instant.parse("2026-11-30T10:00:00Z")
    private val end: Instant = Instant.parse("2026-11-30T11:00:00Z")
    private val paris: Place = Place(name = "Paris Gare de Lyon", lat = 48.844, lon = 2.374)
    private val dijon: Place = Place(name = "Dijon", lat = 47.323, lon = 5.027)

    private fun leg(tripShortName: String?, headsign: String?) =
        Leg(
            mode = Mode.REGIONAL_RAIL,
            from = paris,
            to = dijon,
            duration = 3600,
            startTime = start,
            endTime = end,
            scheduledStartTime = start,
            scheduledEndTime = end,
            realTime = false,
            scheduled = true,
            headsign = headsign,
            tripTo = dijon,
            tripShortName = tripShortName,
            tripId = "trip",
            legGeometry = EncodedPolyline(0, "", 6),
        )

    @Test
    fun `the train number of a leg is its trip short name`() {
        val dto = leg(tripShortName = "6203", headsign = "Dijon").toDto()

        assertEquals("6203", dto.trainNumber)
        assertEquals("Dijon", dto.headsign)
    }

    @Test
    fun `the train number of the SNCF regional trains of some feeds is their headsign`() {
        val dto = leg(tripShortName = "", headsign = "891234").toDto()

        assertEquals("891234", dto.trainNumber)
        assertEquals("Dijon", dto.headsign)
    }

    @Test
    fun `the terminus of a leg whose headsign is not the name of its last stop`() {
        val dto = leg(tripShortName = "147205", headsign = "JUJU").toDto()

        assertEquals("JUJU", dto.headsign)
        assertEquals("Dijon", dto.terminus)
        assertNull(leg(tripShortName = "6203", headsign = "Dijon").toDto().terminus)
    }

    @Test
    fun `a leg without trip short name has no train number`() {
        assertNull(leg(tripShortName = null, headsign = "Dijon").toDto().trainNumber)
    }

    @Test
    fun `an internal reference of the feed as trip short name is not a train number`() {
        assertNull(leg(tripShortName = "REF~250426~181226~Itinéraire nominal complet", headsign = "Dijon").toDto().trainNumber)
        assertNull(leg(tripShortName = "a trip short name of more than twenty characters", headsign = "Dijon").toDto().trainNumber)
        assertEquals("147238-147239", leg(tripShortName = "147238-147239", headsign = "Dijon").toDto().trainNumber)
    }
}
