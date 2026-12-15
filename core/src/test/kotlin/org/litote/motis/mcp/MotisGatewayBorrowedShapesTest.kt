package org.litote.motis.mcp

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.litote.motis.mcp.dto.PolylineCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MotisGatewayBorrowedShapesTest {
    // journey of Transitous (November 2026): its TER BreizhGo from Paris Montparnasse to Versailles Chantiers is drawn
    // straight, the shape of its feed having a point per stop
    private val plan: String = javaClass.getResource("/motis/plan-ter-straight.json")!!.readText()

    // shape of the line N, serving the same stations
    private val routes: String = javaClass.getResource("/motis/routes-line-n.json")!!.readText()
    private val query: PlanQuery = PlanQuery(from = "48.8412,2.3209", to = "48.7955,2.1352")

    private fun motis(
        routesStatus: HttpStatusCode = HttpStatusCode.OK,
        routes: String = this.routes,
    ) = MockMotis { request ->
        if (request.url.encodedPath.endsWith("/map/routes")) respondJson(routes, routesStatus) else respondJson(plan)
    }

    private fun MockMotis.gateway(repairShapes: Boolean = true): MotisGateway {
        val config = MotisMcpConfig(contact = "https://example.org/tests")
        return MotisGateway(config.clientConfiguration(engine), repairShapes = repairShapes, logShapeRepair = {})
    }

    private fun MotisGateway.terPoints(): Int =
        runBlocking {
            val leg = plan(query).itineraries.single().legs.single { it.tripId != null }
            PolylineCodec.decode(leg.legGeometry.points, leg.legGeometry.precision.toInt()).size
        }

    private fun MockMotis.routesRequests() = requests.count { it.url.encodedPath.endsWith("/map/routes") }

    @Test
    fun `draws a leg without shape along another line serving its stops, fetching the shapes once`() {
        val motis = motis()
        val gateway = motis.gateway()

        assertTrue(gateway.terPoints() > 100)
        gateway.terPoints()

        assertEquals(1, motis.routesRequests())
        // the lines around the first stop, zoomed in enough for MOTIS to keep them all
        assertEquals("15.0", motis.requests.first { it.url.encodedPath.endsWith("/map/routes") }.url.parameters["zoom"])
    }

    @Test
    fun `keeps a leg straight when the shapes cannot be fetched`() {
        val motis = motis(HttpStatusCode.InternalServerError)
        assertEquals(2, motis.gateway().terPoints())
    }

    @Test
    fun `keeps a train straight rather than following a bus`() {
        val motis = motis(routes = routes.replace("\"SUBURBAN\"", "\"BUS\""))
        assertEquals(2, motis.gateway().terPoints())
    }

    @Test
    fun `keeps a leg straight when disabled`() {
        val motis = motis()
        assertEquals(2, motis.gateway(repairShapes = false).terPoints())
        assertEquals(0, motis.routesRequests())
    }
}
