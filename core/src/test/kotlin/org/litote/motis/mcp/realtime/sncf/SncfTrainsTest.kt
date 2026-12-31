package org.litote.motis.mcp.realtime.sncf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SncfTrainsTest {
    @Test
    fun `feedNumber reads the train number of an OCE trip id`() {
        assertEquals("5537", SncfTrains.feedNumber("OCESN5537F3779532:2026-11-20T10:12:00+01:00"))
        assertEquals("849606", SncfTrains.feedNumber("OCESN849606F"))
        assertEquals("17703", SncfTrains.feedNumber("OCESA017703F"))
        // the trains of a company running the TER of a region: its code instead of the letters
        assertEquals("891400", SncfTrains.feedNumber("OCE5733891400F"))
        assertEquals("17752", SncfTrains.feedNumber("OCE573317752F3779532:2026-12-26T06:35:00+01:00"))
    }

    @Test
    fun `feedNumber reads the train number of a NeTEx service journey`() {
        assertEquals("6823", SncfTrains.feedNumber("FR:ServiceJourney::SN6823FERRE_20261124:LOC"))
        assertEquals("17703", SncfTrains.feedNumber("SNC:FR:ServiceJourney::SN017703FERRE_20261124:LOC"))
        assertEquals("6823", SncfTrains.feedNumber("2026-11-24_10:12_fr-horaires-sncf_FR:ServiceJourney::SN6823FERRE_x"))
    }

    @Test
    fun `feedStation reads the UIC code of a stop`() {
        assertEquals("8747300", SncfTrains.feedStation("StopArea:OCE87473009"))
        assertEquals("8747300", SncfTrains.feedStation("StopPoint:OCETrain TER-87473009"))
        assertNull(SncfTrains.feedStation(""))
        assertNull(SncfTrains.feedStation("IDFM:71410"))
    }

    @Test
    fun `feedNumber is null for a trip id that is not an SNCF train`() {
        assertNull(SncfTrains.feedNumber("FR:ServiceJourney::BUS_42"))
        assertNull(SncfTrains.feedNumber("trip-123"))
        assertNull(SncfTrains.feedNumber("XOCESN5537F"))
    }

    @Test
    fun `the trips of the regional feeds with the ids of the GTFS of the SNCF are SNCF trains, their number in their id`() {
        val hautsDeFrance = "20261231_11:21_fr-horaires-theoriques-de-loffre-du-reseau-ferre-regional-de-transport_OCESN847633F1187_F:TER:FR:Line::X"
        val brittany = "20261231_11:35_fr-breizhgo-ter_OCESN854333F12860616"

        assertTrue(SncfTrains.isSncfTrip(hautsDeFrance))
        assertTrue(SncfTrains.isSncfTrip(brittany))
        assertEquals("847633", SncfTrains.number(hautsDeFrance, ""))
        assertEquals("854333", SncfTrains.number(brittany, null))
    }

    @Test
    fun `the number of the other trips is their short name`() {
        val netex = "20261231_12:34_fr-horaires-sncf_FR:ServiceJourney::SN8921FERRE_12762699"

        assertTrue(SncfTrains.isSncfTrip(netex))
        assertEquals("8921", SncfTrains.number(netex, "08921"))
        assertNull(SncfTrains.number(netex, "TER"))
        assertNull(SncfTrains.number(netex, ""))
        assertFalse(SncfTrains.isSncfTrip("20261231_11:11_fr-reseau-urbain-et-interurbain-dile-de-france-mobilites_IDFM:TN:SNCF:cf2dace4"))
        assertFalse(SncfTrains.isSncfTrip("20261231_11:12_be-sncb_88____:102::8727100"))
        assertFalse(SncfTrains.isSncfTrip(null))
    }
}
