package org.litote.motis.mcp

import kotlinx.coroutines.runBlocking
import org.litote.motis.client.model.LocationType
import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.cache.InMemorySharedCache
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private const val STOP_MATCH: String =
    """[{"type":"STOP","id":"fr-lyon-tcl_S5520","name":"Gare Part-Dieu V.Merle","lat":45.7615,"lon":4.8578,
       "score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}],"modes":["SUBWAY"]}]"""

private const val ADDRESS_MATCH: String =
    """[{"type":"ADDRESS","id":"addr-1","name":"12 Rue de la République","street":"Rue de la République","houseNumber":"12","lat":45.76,
       "lon":4.83,"score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}]}]"""

private const val REVERSE_FR: String =
    """[{"type":"PLACE","id":"place-1","name":"Lyon","lat":45.76,"lon":4.83,"score":1.0,"tokens":[],"country":"FR",
       "areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}]}]"""

class MotisGatewaySharedCacheTest {
    private val shared: InMemorySharedCache = InMemorySharedCache()
    private val motis: MockMotis =
        MockMotis { request ->
            when {
                request.url.encodedPath == "/api/v1/reverse-geocode" -> respondJson(REVERSE_FR)
                request.url.parameters["text"].orEmpty().startsWith("12 ") -> respondJson(ADDRESS_MATCH)
                else -> respondJson(STOP_MATCH)
            }
        }

    /** A gateway of a new instance: its in-memory caches empty, its shared cache [shared]. */
    private fun instance() =
        MotisGateway(
            MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine),
            sharedCache = shared,
        )

    @Test
    fun `the geocoding of a public place is shared by the instances`() =
        runBlocking {
            instance().geocode("Part-Dieu", listOf(LocationType.STOP))

            assertEquals("Gare Part-Dieu V.Merle", instance().geocode("Part-Dieu", listOf(LocationType.STOP)).single().name)
            assertEquals(1, motis.requests.size)
        }

    @Test
    fun `a geocoding is shared until the next data import of the server`() =
        runBlocking {
            // 2026-12-07 23:30 in Berlin: the next switch at 05:30, 6 hours later
            val clock =
                object : Clock {
                    override fun now(): Instant = Instant.parse("2026-12-07T22:30:00Z")
                }
            val gateway =
                MotisGateway(
                    MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine),
                    sharedCache = shared,
                    dataUpdate = DataUpdate.TRANSITOUS,
                    clock = clock,
                )

            gateway.geocode("Part-Dieu", listOf(LocationType.STOP))

            assertEquals(listOf(6.hours), shared.ttls.values.toList())
        }

    @Test
    fun `a geocoding finding an address is not shared`() =
        runBlocking {
            instance().geocode("12 rue de la République")
            instance().geocode("12 rue de la République")

            assertEquals(emptyList(), shared.writes)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `a geocoding with a number is not shared, even without an address found`() =
        runBlocking {
            instance().geocode("Hauptstraße 12", listOf(LocationType.STOP))
            instance().geocode("Hauptstraße 12", listOf(LocationType.STOP))

            assertEquals(emptyList(), shared.writes)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `the parts of the key of a geocoding are kept apart`() =
        runBlocking {
            instance().geocode("Part-Dieu", listOf(LocationType.STOP))
            instance().geocode("Part-Dieu\u001fSTOP")

            assertEquals(2, shared.writes.toSet().size)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `a geocoding near a position is not shared`() =
        runBlocking {
            instance().geocode("Part-Dieu", near = "45.76,4.83")
            instance().geocode("Part-Dieu", near = "45.76,4.83")

            assertEquals(emptyList(), shared.writes)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `the country of a station is shared by the instances`() =
        runBlocking {
            assertEquals("FR", instance().country(45.76, 4.83))

            assertEquals("FR", instance().country(45.76, 4.83))
            assertEquals(1, motis.requests.size)
        }
}
