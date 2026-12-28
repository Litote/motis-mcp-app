package org.litote.motis.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecentTripsTest {
    private val id: String = "20261210_11:00_fr-horaires-sncf_FR:ServiceJourney::SN6611FERRE_12908916"

    @Test
    fun `a trip id copied with another start time is the one given`() {
        val trips = RecentTrips().apply { remember(sequenceOf(id)) }
        assertEquals(id, trips.resolve("20261210_11:44_fr-horaires-sncf_FR:ServiceJourney::SN6611FERRE_12908916"))
    }

    @Test
    fun `nothing for a trip id given, of another day or of another form`() {
        val trips = RecentTrips().apply { remember(sequenceOf(id, "node/1")) }
        assertNull(trips.resolve(id))
        assertNull(trips.resolve("20261211_11:44_fr-horaires-sncf_FR:ServiceJourney::SN6611FERRE_12908916"))
        assertNull(trips.resolve("node/1"))
    }

    @Test
    fun `nothing for a trip given with several start times`() {
        val trips = RecentTrips().apply { remember(sequenceOf("20261210_11:00_feed_T1", "20261210_11:10_feed_T1", "20261210_11:10_feed_T1")) }
        assertNull(trips.resolve("20261210_11:00_feed_T1"))
        assertNull(trips.resolve("20261210_11:04_feed_T1"))
        // the same id given again: still a single trip
        trips.remember(sequenceOf(id, id))
        assertEquals(id, trips.resolve("20261210_11:44_fr-horaires-sncf_FR:ServiceJourney::SN6611FERRE_12908916"))
    }

    @Test
    fun `the least recently used trips evicted`() {
        val trips = RecentTrips(maxSize = 1).apply { remember(sequenceOf(id, "20261210_12:00_feed_other")) }
        assertNull(trips.resolve("20261210_11:44_fr-horaires-sncf_FR:ServiceJourney::SN6611FERRE_12908916"))
        assertEquals("20261210_12:00_feed_other", trips.resolve("20261210_12:30_feed_other"))
    }
}
