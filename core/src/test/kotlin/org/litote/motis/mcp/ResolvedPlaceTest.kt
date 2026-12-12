package org.litote.motis.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResolvedPlaceTest {
    private fun city(name: String, country: String) = ResolvedPlace("0,0", name, 0.0, 0.0, isStop = false, area = country, country = country)

    @Test
    fun `the country shared by the two ends of a journey is dropped`() {
        val lyon = city("Lyon", "France")

        assertNull(lyon.withoutCountryOf(city("Paris", "France")).area)
        assertEquals("Lyon", lyon.withoutCountryOf(city("Paris", "France")).label)
    }

    @Test
    fun `the country of a foreign end of a journey is kept`() {
        assertEquals("Amsterdam (Pays-Bas)", city("Amsterdam", "Pays-Bas").withoutCountryOf(city("Paris", "France")).label)
    }

    @Test
    fun `an area other than the country is kept`() {
        val stop = ResolvedPlace("s", "Saint Michel", 0.0, 0.0, isStop = true, area = "Bordeaux", country = "France")

        assertEquals("Bordeaux", stop.withoutCountryOf(city("Paris", "France")).area)
    }
}
