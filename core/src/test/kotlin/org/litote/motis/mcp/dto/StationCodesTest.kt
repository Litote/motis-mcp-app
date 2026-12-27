package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StationCodesTest {
    private val codes: StationCodes =
        StationCodes(
            """
            # uic	feed	name	lat	lon	moved
            8774172	fr-horaires-sncf	Moûtiers-Salins-Brides-les-B.	45.48647	6.53140	
            8774172	nl-OpenOV	Moutiers-Salins-Brides	45.48052	6.52140	1
            8776535	fr-zou	Gare SNCF	43.80000	4.65000	
            8775365	fr-zou	Gare SNCF	43.68500	4.63200	
            8775365	fr-horaires-sncf	Arles	43.68500	4.63200	
            """.trimIndent(),
        )

    @Test
    fun `a stop has the code of the station of its feed, its name and its place`() {
        assertEquals("8774172", codes.station("nl-OpenOV_stoparea:28347", "moutiers salins brides", 45.4806, 6.5215)?.uic)
        assertEquals("8775365", codes.station("fr-zou_1", "Gare SNCF", 43.6851, 4.6321)?.uic)
        assertNull(codes.station("be-sncb_1", "Moutiers-Salins-Brides", 45.4806, 6.5215))
        assertNull(codes.station("nl-OpenOV_1", "Moutiers-Salins-Brides", 46.0, 6.5215))
    }

    @Test
    fun `a station at the wrong place is replaced, not the others`() {
        val moved = codes.station("nl-OpenOV_1", "Moutiers-Salins-Brides", 45.48052, 6.5214)!!
        val station = codes.instead(moved)!!

        assertEquals("fr-horaires-sncf", station.feed)
        assertNull(codes.instead(station))
    }

    @Test
    fun `the name of any station has no code, but for the feed of a trip with one such station`() {
        assertEquals(emptySet(), codes.codes("Gare SNCF"))
        assertEquals(setOf("8775365"), codes.codes("Arles"))
        assertNull(codes.codeInTrip("20261226_07:23_fr-zou_1", "Gare SNCF"))
        assertEquals("8774172", codes.codeInTrip("20261226_07:23_nl-OpenOV_1", "Moutiers-Salins-Brides"))
    }

    @Test
    fun `the version of a feed does not matter`() {
        val versioned = StationCodes("8101003\tat-Railway-Data\tWien Hbf\t48.18500\t16.37600\t")

        assertEquals("8101003", versioned.codeInTrip("20261226_07:23_at-Railway-Data-2027_1", "Wien Hbf"))
    }

    @Test
    fun `the codes of the application have each moved station placed elsewhere`() {
        assertTrue("8814001" in StationCodes.default.codes("Brussel-Zuid"))
        assertEquals(StationCodes.default.codes("Brussel-Zuid"), StationCodes.default.codes("Bruxelles-Midi"))
        assertEquals("Moûtiers-Salins-Brides-les-Bai", StationCodes.default.station("nl-OpenOV_1", "Moutiers-Salins-Brides", 45.48052, 6.5214)?.let(StationCodes.default::instead)?.name)
    }
}
