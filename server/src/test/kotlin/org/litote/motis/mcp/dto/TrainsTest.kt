package org.litote.motis.mcp.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class TrainsTest {
    @Test
    fun `the brand, the logo and the number of the trains`() {
        assertEquals(TrainDto("TGV INOUI", "6633", "inoui"), trainOf("HIGHSPEED_RAIL", "TGV INOUI 6633", "SNCF VOYAGEURS", "6633"))
        assertEquals(TrainDto("TGV INOUI", "6633", "inoui"), trainOf("HIGHSPEED_RAIL", "TGV INOUI 6633", null, null))
        assertEquals("ouigo", trainOf("HIGHSPEED_RAIL", "OUIGO 7805", null, null)?.logo)
        assertEquals("lyria", trainOf("HIGHSPEED_RAIL", "TGV Lyria 9277", null, null)?.logo)
        assertEquals(TrainDto("EST", "9014", "eurostar"), trainOf("HIGHSPEED_RAIL", "EST", "Eurostar", "9014"))
        assertEquals(TrainDto("FR", "6650", "frecciarossa"), trainOf("HIGHSPEED_RAIL", "FR 6650", "TRENITALIA", "6650"))
        assertNull(trainOf("HIGHSPEED_RAIL", "FRS 9281", null, null)?.logo)
        assertEquals("intercites", trainOf("LONG_DISTANCE", "IC 4202", "SNCF VOYAGEURS", "4202")?.logo)
        assertEquals("intercites", trainOf("LONG_DISTANCE", "IC 4202", "", null)?.logo)
        // the Intercity of other countries
        assertNull(trainOf("LONG_DISTANCE", "IC 2084", "DB Fernverkehr AG", null)?.logo)
        // the line of an area, without its agency: an Intercity of any country
        assertNull(trainOf("LONG_DISTANCE", "IC", null, null)?.logo)
        assertEquals(TrainDto("TER", "891001"), trainOf("REGIONAL_RAIL", "TER", "SNCF VOYAGEURS", "891001"))
        // line codes of the SNCF regional trains
        assertEquals(TrainDto("TER", "847459"), trainOf("REGIONAL_RAIL", "C17", "SNCF VOYAGEURS", "847459"))
        assertEquals("C17", trainOf("REGIONAL_RAIL", "C17", "NMBS/SNCB", "63")?.brand)
        // the line of a TER agency named by its route: a TER all the same
        assertEquals(TrainDto("TER"), trainOf("REGIONAL_RAIL", "Nantes - Clisson", "TER BreizhGo", null))
        assertNull(trainOf("BUS", "Nantes - Clisson", "TER BreizhGo", null))
        // the number of the line name is not the train number
        assertEquals(TrainDto("K 14", "123"), trainOf("REGIONAL_RAIL", "K 14", "SNCF VOYAGEURS", "123"))
        // a number with its category or line: its digits
        assertEquals(TrainDto("ICE", "546"), trainOf("HIGHSPEED_RAIL", "ICE 546", "DB Fernverkehr AG", "ICE 546"))
        assertEquals(TrainDto("RE_2", "2229"), trainOf("REGIONAL_RAIL", "RE_2", "DB Regio", "RE_2 - 2229"))
        assertNull(trainOf("BUS", "TGV INOUI 6633", null, null))
        assertNull(trainOf("RAIL", null, null, null))
    }

    @Test
    fun `the pictograms of the Île-de-France lines only`() {
        assertEquals("A", trainOf("REGIONAL_RAIL", "A", "RER", null)?.pictogram)
        assertEquals("N", trainOf("REGIONAL_RAIL", "N", "Transilien", null)?.pictogram)
        assertEquals(TrainDto(pictogram = "T4"), trainOf("TRAM", "T4", "SNCF", null))
        // lines of other networks
        assertNull(trainOf("SUBURBAN", "A", "DSB", null)?.pictogram)
        assertNull(trainOf("TRAM", "T1", "TCL", null))
        assertNull(trainOf("SUBWAY", "A", "RATP", null))
        assertNull(trainOf("REGIONAL_RAIL", "T4", "SNCF", null)?.pictogram)
        assertNull(trainOf("REGIONAL_RAIL", "Z", "RER", null)?.pictogram)
        assertNull(trainOf("REGIONAL_RAIL", "A", null, null)?.pictogram)
    }

    @Test
    fun `the mission code of a RER train, not its terminus nor the code of a tram`() {
        assertEquals("JUJU", trainOf("REGIONAL_RAIL", "C", "RER", "JUJU", headsign = "Juju", end = "Juvisy")?.mission)
        assertNull(trainOf("REGIONAL_RAIL", "C", "RER", null, headsign = "Orly", end = "Orly")?.mission)
        assertNull(trainOf("REGIONAL_RAIL", "C", "RER", null, headsign = "Versailles Château", end = "Versailles")?.mission)
        assertNull(trainOf("TRAM", "T4", "SNCF", null, headsign = "ABCD", end = "Bondy")?.mission)
        assertNull(trainOf("REGIONAL_RAIL", "TER", "SNCF", null, headsign = "ABCD", end = "Lyon")?.mission)
    }

    @Test
    fun `the pictograms are those of the views`() {
        val files = File("../ui/src/shared/sncf").listFiles()!!.map { it.name }.filter { it.startsWith("line-") }.map { it.removePrefix("line-").removeSuffix(".svg") }
        assertEquals(files.toSet(), IDF_LINE_PICTOGRAMS)
        listOf("inoui", "ouigo", "lyria", "thalys", "eurostar", "frecciarossa", "intercites").forEach {
            assert(File("../ui/src/shared/sncf/$it.svg").isFile) { it }
        }
    }

    private fun departures(country: String?, tz: String?, vararg modes: String) =
        DeparturesResult(
            stop = PlaceDto(name = "Gare", lat = 0.0, lon = 0.0, country = country, tz = tz),
            arriveBy = false,
            stopTimes =
                modes.map { mode ->
                    StopTimeDto(
                        time = null, scheduledTime = null, realTime = false, cancelled = false, mode = mode, line = "RER A",
                        headsign = "JUJU", agency = "RER", tripId = "t",
                        stops = listOf(StopCallDto("Châtelet"), StopCallDto("Marne-la-Vallée")),
                    )
                },
        )

    @Test
    fun `the board of a railway station of a country, by its country else its time zone`() {
        assertEquals("sncf", departures("FR", null, "BUS", "REGIONAL_RAIL").withTrains().board)
        assertEquals("db", departures(null, "Europe/Berlin", "HIGHSPEED_RAIL").withTrains().board)
        assertEquals("sncb", departures("BE", "Europe/Paris", "REGIONAL_RAIL").withTrains().board)
        assertNull(departures("FR", null, "BUS", "SUBWAY").withTrains().board)
        assertNull(departures("JP", "Asia/Tokyo", "REGIONAL_RAIL").withTrains().board)
        // the end of the trip tells the mission code: the last stop of a departure
        val rer = departures("FR", null, "REGIONAL_RAIL").copy(stopTimes = departures("FR", null, "REGIONAL_RAIL").stopTimes.map { it.copy(line = "A") })
        assertEquals("JUJU", rer.withTrains().stopTimes.single().train?.mission)
    }

    @Serializable
    private data class Case(
        val mode: String,
        val line: String? = null,
        val agency: String? = null,
        val trainNumber: String? = null,
        val headsign: String? = null,
        val end: String? = null,
        val train: TrainDto? = null,
    )

    /**
     * The trains of these cases, as the server computes them, in ui/src/test/trains.json: the fixtures of the tests of
     * the views get their trains from a copy of [trainOf] (ui/src/test/trains.ts), checked against them.
     */
    @Test
    fun `the cases of the trains of the tests of the views are up to date`() {
        val cases =
            listOf(
                Case("HIGHSPEED_RAIL", "TGV INOUI 6633", "SNCF VOYAGEURS", "6633"),
                Case("HIGHSPEED_RAIL", "TGV INOUI", "SNCF VOYAGEURS", "6633"),
                Case("HIGHSPEED_RAIL", "OUIGO 7805"),
                Case("HIGHSPEED_RAIL", "TGV Lyria 9277"),
                Case("HIGHSPEED_RAIL", "EST", "Eurostar", "9014"),
                Case("HIGHSPEED_RAIL", "FR 6650", "TRENITALIA", "6650"),
                Case("HIGHSPEED_RAIL", "FRS 9281"),
                Case("LONG_DISTANCE", "IC 4202", "SNCF VOYAGEURS", "4202"),
                Case("LONG_DISTANCE", "IC 2084", "DB Fernverkehr AG"),
                Case("HIGHSPEED_RAIL", "ICE 546", "DB Fernverkehr AG", "ICE 546"),
                Case("REGIONAL_RAIL", "RE_2", "DB Regio", "RE_2 - 2229"),
                Case("REGIONAL_RAIL", "TER", "SNCF VOYAGEURS", "891001"),
                Case("REGIONAL_RAIL", "C17", "SNCF VOYAGEURS", "847459"),
                Case("REGIONAL_RAIL", "C17", "NMBS/SNCB", "63"),
                Case("REGIONAL_RAIL", "Nantes - Clisson", "TER BreizhGo"),
                Case("REGIONAL_RAIL", "K 14", "SNCF VOYAGEURS", "123"),
                Case("REGIONAL_RAIL", "A", "RER", "ZUMO83", "ZUMO", "Marne-la-Vallée Chessy"),
                Case("REGIONAL_RAIL", "C", "RER", null, "Orly", "Orly"),
                Case("REGIONAL_RAIL", "N", "Transilien"),
                Case("SUBURBAN", "A", "DSB"),
                Case("TRAM", "T4", "SNCF", null, "ABCD", "Bondy"),
                Case("TRAM", "T1", "TCL"),
                Case("SUBWAY", "A", "RATP"),
                Case("BUS", "TGV INOUI 6633"),
                Case("RAIL"),
            ).map { it.copy(train = trainOf(it.mode, it.line, it.agency, it.trainNumber, it.headsign, it.end)) }
        val json = Json { prettyPrint = true; explicitNulls = false }
        val text = json.encodeToString(cases) + "\n"
        val file = File("../ui/src/test/trains.json")
        if (!file.isFile || file.readText() != text) {
            file.writeText(text)
            fail("${file.canonicalPath} written again: commit it, and check ui/src/test/trains.ts against it (npm test in ui/)")
        }
    }
}
