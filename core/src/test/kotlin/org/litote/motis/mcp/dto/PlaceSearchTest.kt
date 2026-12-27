package org.litote.motis.mcp.dto

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaceSearchTest {
    private class Place(val name: String, val area: String? = null, val country: String? = null, val city: Boolean = false)

    private fun ranked(text: String, vararg places: Place) = places.toList().rankedFor(text, { it.name }, { it.area }).map { it.name }

    @Test
    fun `the names with the words typed come before those looking like them`() {
        assertEquals(listOf("Lahore Zoo", "Lahore Adda", "Latores"), ranked("Lahore", Place("Latores", "Oviedo"), Place("Lahore Zoo"), Place("Lahore Adda")))
        assertEquals(listOf("Wrocław Główny", "Wroclaw, Bus Station"), ranked("Wroclaw Glowny", Place("Wroclaw, Bus Station"), Place("Wrocław Główny")))
        assertEquals(listOf("Marseille-Saint-Charles", "Marseille"), ranked("marseille st char", Place("Marseille"), Place("Marseille-Saint-Charles")))
        // the area of a stop
        assertEquals(listOf("Centre", "Biver"), ranked("Centre Gardanne", Place("Biver", "Gardanne"), Place("Centre", "Gardanne")))
    }

    @Test
    fun `the number of an address is entire, the street without number before another one`() {
        val street = arrayOf(Place("50 Rue de Rivoli", "Paris"), Place("Rue de Rivoli", "Paris"))
        assertEquals(listOf("5 Rue de Rivoli", "Rue de Rivoli", "50 Rue de Rivoli"), ranked("5 rue de Rivoli, Paris", *street, Place("5 Rue de Rivoli", "Paris")))
        assertEquals(listOf("Rue de Rivoli", "50 Rue de Rivoli"), ranked("5 rue de Rivoli, Paris", *street))
    }

    @Test
    fun `the cities of the countries of the language come first`() {
        val places = listOf(Place("Brest", country = "BY", city = true), Place("Brest", country = "FR"), Place("Brest", country = "FR", city = true))
        fun first(language: String?) = places.nearestCitiesFirst("brest", language, { it.city }, { it.name }, { it.country })
        assertEquals(listOf(places[2], places[1], places[0]), first("fr-FR"))
        assertEquals(places, first("ru"))
        assertEquals(places, first(null))
    }

    @Test
    fun `the stations of a city are those of its own name`() {
        fun stations(city: String) = StationNames.default.ofCity(city).map { it.name }
        // not Valencia, "Valence" in French only
        assertEquals(listOf("Valence Ville"), stations("Valence"))
        assertEquals(listOf("Belfort-Ville", "Belfort – Montbéliard TGV"), stations("Belfort"))
        assertEquals(listOf("Avignon Centre"), stations("avignon"))
        // not its airport too, which would make "München" ambiguous
        assertEquals(listOf("München Hbf"), stations("München"))
        assertEquals(listOf("St-Raphaël – Valescure"), stations("Saint-Raphaël"))
        assertEquals(emptyList(), stations("Place du Capitole"))
    }

    @Test
    fun `a station is known by its name in all the languages`() {
        val names = StationNames.default
        assertEquals("Ventimiglia", names.localCity("Vintimille"))
        assertEquals("Genova Piazza Principe", names.station("Gênes Piazza Principe")?.name)
        assertEquals("Melun", names.station("Gare de Melun")?.name)
        assertEquals(false, names.station("Gare de Melun")?.namedAfterCity)
        assertEquals(true, names.station("Melun")?.namedAfterCity)
        assertEquals(false, names.station("Aix en Provence Centre")?.namedAfterCity)
        assertEquals(null, names.station("Place du Capitole"))
        assertEquals("Edinburgh Waverley", names.station("edinburgh waverley")?.name)
        assertEquals("Warszawa", names.localCity("Varsovie"))
        assertEquals("London", names.localCity("Londres"))
        assertEquals(null, names.localCity("Warszawa"))
        assertEquals(null, names.localCity("Lyon"))
    }
}
