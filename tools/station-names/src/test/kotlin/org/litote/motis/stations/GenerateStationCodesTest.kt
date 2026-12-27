package org.litote.motis.stations

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals

class GenerateStationCodesTest {
    private val references: List<Reference> =
        listOf(
            Reference("8814001", "Bruxelles-Midi", 50.83571, 4.33653),
            Reference("8774172", "Moûtiers – Salins", 45.48634, 6.53142),
            Reference("8501120", "Lausanne", 46.51679, 6.62909),
        )

    private fun stop(id: String, name: String, lat: Double, lon: Double) = FeedStop(id, name, lat, lon)

    private fun coder(vararg stops: FeedStop, decisions: String = ""): StationCoder =
        StationCoder(references, parseDecisions(decisions)).apply { code(stationsOf(stops.toList())) }

    @Test
    fun `only the stops of the trains are read`() {
        fun stop(id: String, modes: String) = """{"name":"$id","stopId":"$id","lat":60.17,"lon":24.94,"level":0.0$modes}"""
        val stops =
            listOf(
                stop("fi-digitraffic_HKI", ""","modes":["LONG_DISTANCE"]"""),
                stop("fi-hsl_1020128", ""","modes":["BUS"]"""),
                stop("fi-hsl_mixed", ""","modes":["TRAM","REGIONAL_RAIL"]"""),
                stop("fi-hsl_none", ""","modes":[]"""),
                stop("fi-hsl_unknown", ""),
            )

        assertEquals(listOf("fi-digitraffic_HKI", "fi-hsl_mixed"), parseStops(Json.parseToJsonElement("$stops").jsonArray).map { it.id })
    }

    @Test
    fun `the feed of a stop has no version`() {
        assertEquals("nl-OpenOV", feedOf("nl-OpenOV_stoparea:28347"))
        assertEquals("at-Railway-Current-Reference-Data", feedOf("at-Railway-Current-Reference-Data-2027_at:49:1349"))
        assertEquals("ch-plan-tpg", feedOf("ch-plan-tpg--82497_1"))
    }

    @Test
    fun `the names are compared by the words that tell the stations of a city apart`() {
        assertEquals(setOf("paris", "est"), properWords("Paris Gare de l'Est"))
        assertEquals(3, likeness(properWords("Bourg-St-Maurice"), properWords("Bourg-Saint-Maurice")))
        assertEquals(2, likeness(properWords("Moutiers-Salins-Brides"), properWords("Moûtiers – Salins")))
        assertEquals(0, likeness(properWords("Gare SNCF"), properWords("Arles")))
    }

    @Test
    fun `a station has the code of its id, of its name or of its place`() {
        val coded =
            coder(
                stop("be-sncb_S8814001", "Brussel-Zuid/Bruxelles-Midi", 50.8357, 4.3365),
                stop("nl-OpenOV_1", "Brussel-Zuid", 50.8356, 4.3361),
                stop("fr-zou_1", "Gare SNCF", 45.4864, 6.5314),
            ).coded

        assertEquals(listOf("8814001", "8814001", "8774172"), coded.map { it.uic })
    }

    @Test
    fun `a station named after another one a kilometer away is to review`() {
        val moutiers = stop("nl-OpenOV_stoparea:28347", "Moutiers-Salins-Brides", 45.48052, 6.5214)

        val coder = coder(moutiers)

        assertEquals(emptyList(), coder.coded)
        assertEquals(listOf("name" to "8774172"), coder.toReview.map { it.reason to it.reference.uic })
    }

    @Test
    fun `a decision codes the station, whatever its id`() {
        val decisions = "# comment\nmoved\tnl-OpenOV\tMoutiers-Salins-Brides\t45.48052\t6.52140\t8774172\n"

        val coder = coder(stop("nl-OpenOV_other", "Moutiers-Salins-Brides", 45.4806, 6.5215), decisions = decisions)

        assertEquals(listOf("8774172" to true), coder.coded.map { it.uic to it.moved })
        assertEquals(0, coder.toReview.size)
    }

    @Test
    fun `the neighbor of a station its feed already has is not to review`() {
        val coder = coder(stop("ch-opentransportdataswiss27_1", "Lausanne", 46.5168, 6.6291), stop("ch-opentransportdataswiss27_2", "Lausanne-Flon", 46.5206, 6.6303))

        assertEquals(listOf("Lausanne"), coder.coded.map { it.station.name })
        assertEquals(0, coder.toReview.size)
    }

    @Test
    fun `the stations of two feeds too far to be merged are to review`() {
        val coder = coder(stop("fr-horaires-sncf_1", "Lausanne", 46.5168, 6.6291), stop("it-trenitalia_1", "Lausanne", 46.5210, 6.6291))

        assertEquals(listOf("far", "far"), coder.toReview.map { it.reason })
    }

    @Test
    fun `only the stations of several names, or moved, are written, the one merging the most feeds first`() {
        fun coded(uic: String, feed: String, name: String, lat: Double, moved: Boolean = false) =
            Coded(FeedStation(feed, name, lat, 6.0, listOf("${feed}_1")), uic, moved)
        val lines =
            usefulCodes(
                listOf(
                    coded("1", "a", "Same", 45.0),
                    coded("1", "b", "SAME", 45.0),
                    coded("2", "a", "Alone", 46.0),
                    coded("3", "a", "Moved", 47.01, moved = true),
                    coded("3", "b", "Moved", 47.0),
                    coded("4", "a", "Far", 48.01),
                    coded("4", "b", "Midi", 48.0),
                    coded("4", "c", "Zuid", 48.0),
                ),
            )

        assertEquals(listOf("3" to "b", "3" to "a", "4" to "b", "4" to "c", "4" to "a"), lines.map { it.uic to it.station.feed })
    }

    @Test
    fun `the names of a station in several languages are written, even with one feed`() {
        fun names(feed: String) =
            usefulCodes(
                listOf("Courtrai", "Kortrijk").map { Coded(FeedStation(feed, it, 50.82, 3.26, listOf("${feed}_8896008")), "8896008", moved = false) },
            ).map { it.station.name }

        assertEquals(listOf("Courtrai", "Kortrijk"), names("be-sncb"))
        assertEquals(emptyList(), names("fr-horaires-sncf"))
    }

    @Test
    fun `a station that did not move is written as before`() {
        val previous = PreviousStations("# uic\tfeed\tname\tlat\tlon\tmoved\n8501120\tnl-OpenOV\tLausanne\t46.51680\t6.62910\t\n")
        fun unchanged(name: String, lat: Double) = previous.unchanged(FeedStation("nl-OpenOV", name, lat, 6.6291, listOf("nl-OpenOV_new")))

        assertEquals(FeedStation("nl-OpenOV", "Lausanne", 46.5168, 6.6291, listOf("nl-OpenOV_new")), unchanged("LAUSANNE", 46.5174))
        assertEquals(46.5210, unchanged("Lausanne", 46.5210).lat, "moved")
        assertEquals("Lausanne-Flon", unchanged("Lausanne-Flon", 46.5168).name)
    }
}
