package org.litote.motis.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.litote.motis.client.model.LocationType
import org.litote.motis.mcp.cache.InMemorySharedCache
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val STOP_MATCH =
    """[{"type":"STOP","id":"fr-lyon-tcl_S5520","name":"Gare Part-Dieu V.Merle","lat":45.7615,"lon":4.8578,
       "score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}],"modes":["SUBWAY"]}]"""

private const val ADDRESS_MATCH =
    """[{"type":"ADDRESS","id":"addr-1","name":"12 Rue de la République","street":"Rue de la République","houseNumber":"12","lat":45.76,
       "lon":4.83,"score":10.0,"tokens":[],"areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}]}]"""

private const val REVERSE_FR =
    """[{"type":"PLACE","id":"place-1","name":"Lyon","lat":45.76,"lon":4.83,"score":1.0,"tokens":[],"country":"FR",
       "areas":[{"name":"Lyon","adminLevel":8.0,"matched":true,"default":true}]}]"""

class MotisGatewaySharedCacheTest {
    private val shared = InMemorySharedCache()
    private val writes = CoroutineScope(SupervisorJob())
    private val motis =
        MockMotis { request ->
            when {
                request.url.encodedPath == "/api/v1/reverse-geocode" -> respondJson(REVERSE_FR)
                request.url.parameters["text"].orEmpty().startsWith("12 ") -> respondJson(ADDRESS_MATCH)
                else -> respondJson(STOP_MATCH)
            }
        }

    @AfterTest
    fun cancelWrites() = writes.cancel()

    private suspend fun awaitWrites() = writes.coroutineContext.job.children.toList().joinAll()

    /** A gateway of a new instance: its in-memory caches empty, its shared cache [shared]. */
    private fun instance() =
        MotisGateway(
            MotisMcpConfig(contact = "https://example.org/tests").clientConfiguration(motis.engine),
            sharedCache = shared,
            sharedWriteScope = writes,
        )

    @Test
    fun `the geocoding of a public place is shared by the instances`() =
        runBlocking {
            instance().geocode("Part-Dieu", listOf(LocationType.STOP))
            awaitWrites()

            assertEquals("Gare Part-Dieu V.Merle", instance().geocode("Part-Dieu", listOf(LocationType.STOP)).single().name)
            assertEquals(1, motis.requests.size)
        }

    @Test
    fun `a geocoding finding an address is not shared`() =
        runBlocking {
            instance().geocode("12 rue de la République")
            awaitWrites()
            instance().geocode("12 rue de la République")

            assertEquals(emptyList(), shared.writes)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `a geocoding near a position is not shared`() =
        runBlocking {
            instance().geocode("Part-Dieu", near = "45.76,4.83")
            awaitWrites()
            instance().geocode("Part-Dieu", near = "45.76,4.83")

            assertEquals(emptyList(), shared.writes)
            assertEquals(2, motis.requests.size)
        }

    @Test
    fun `the country of a station is shared by the instances`() =
        runBlocking {
            assertEquals("FR", instance().country(45.76, 4.83))
            awaitWrites()

            assertEquals("FR", instance().country(45.76, 4.83))
            assertEquals(1, motis.requests.size)
        }
}
