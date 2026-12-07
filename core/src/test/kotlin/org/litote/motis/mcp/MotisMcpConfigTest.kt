package org.litote.motis.mcp

import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.logging.LogLevel
import org.litote.motis.mcp.cache.DataUpdate
import org.litote.motis.mcp.realtime.InMemoryFeedStore
import org.litote.motis.mcp.realtime.sncf.SNCF_FEED_BASE_URL
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MotisMcpConfigTest {
    @Test
    fun `contact is required with Transitous`() {
        val error = assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(emptyMap()) }
        assertTrue(error.message!!.contains("MOTIS_APP_CONTACT"))
        assertFailsWith<IllegalArgumentException> {
            MotisMcpConfig.fromEnv(mapOf("MOTIS_APP_CONTACT" to " ", "MOTIS_BASE_URL" to "https://api.transitous.org/"))
        }
    }

    @Test
    fun `contact is optional with another MOTIS server`() {
        val config = MotisMcpConfig.fromEnv(mapOf("MOTIS_BASE_URL" to "http://motis:8080/"))
        assertNull(config.contact)
        assertEquals("http://motis:8080/", config.baseUrl)
        val userAgent = config.clientConfiguration().userAgent!!
        assertTrue(userAgent.startsWith("$APP_NAME/$APP_VERSION (+$APP_URL) "), userAgent)
    }

    @Test
    fun `contact is sent in the User-Agent`() {
        val config = MotisMcpConfig.fromEnv(mapOf("MOTIS_APP_CONTACT" to "you@example.org"))
        assertEquals(MotisMcpConfig.DEFAULT_BASE_URL, config.baseUrl)
        assertTrue(config.clientConfiguration().userAgent!!.contains("(+you@example.org)"))
    }

    @Test
    fun `identity is the project by default, configurable per instance`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(ServerIdentity("MOTIS explorer", APP_URL), MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_APP_TITLE" to " ")).identity)
        assertEquals(
            ServerIdentity("Errance", "https://errance.litote.org"),
            MotisMcpConfig.fromEnv(
                mapOf(contact, "MOTIS_APP_TITLE" to "Errance", "MOTIS_APP_WEBSITE_URL" to "https://errance.litote.org"),
            ).identity,
        )
    }

    @Test
    fun `view domains are optional, per host`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(emptyMap(), MotisMcpConfig.fromEnv(mapOf(contact)).viewDomains)
        assertEquals(
            mapOf(McpHost.CHATGPT to "https://motis.example.org"),
            MotisMcpConfig.fromEnv(
                mapOf(contact, "MOTIS_VIEW_DOMAIN_CHATGPT" to "https://motis.example.org", "MOTIS_VIEW_DOMAIN_CLAUDE" to " "),
            ).viewDomains,
        )
    }

    @Test
    fun `log level is case-insensitive and validated`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(LogLevel.NONE, MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_LOG_LEVEL" to " ")).logLevel)
        assertEquals(LogLevel.HEADERS, MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_LOG_LEVEL" to "headers")).logLevel)
        val error = assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_LOG_LEVEL" to "verbose")) }
        assertTrue(error.message!!.startsWith("MOTIS_LOG_LEVEL must be one of "), error.message)
    }

    @Test
    fun `rail overlays are off by default, a comma-separated list otherwise`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(emptyList(), MotisMcpConfig.fromEnv(mapOf(contact)).tiles.railOverlays)
        assertEquals(emptyList(), MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_RAIL_OVERLAY" to " , ")).tiles.railOverlays)
        assertEquals(
            listOf(RailOverlay.IGN, RailOverlay.OPENRAILWAYMAP),
            MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_RAIL_OVERLAY" to "IGN, openrailwaymap,ign")).tiles.railOverlays,
        )
        val error = assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_RAIL_OVERLAY" to "ign,osm")) }
        assertEquals("MOTIS_RAIL_OVERLAY must be a comma-separated list of ign, openrailwaymap: \"ign,osm\"", error.message)
    }

    @Test
    fun `vector tiles are optional`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertNull(MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_VECTOR_TILE_URL" to " ")).tiles.vectorUrl)
        val tiles =
            MotisMcpConfig
                .fromEnv(
                    mapOf(
                        contact,
                        "MOTIS_VECTOR_TILE_URL" to "https://tiles.example.org/planet/{z}/{x}/{y}.mvt",
                        "MOTIS_VECTOR_TILE_ATTRIBUTION" to "Example",
                    ),
                ).tiles
        assertEquals("https://tiles.example.org/planet/{z}/{x}/{y}.mvt", tiles.vectorUrl)
        assertEquals("Example", tiles.vectorAttribution)
        assertEquals(
            MapTiles.PROTOMAPS_ATTRIBUTION,
            MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_VECTOR_TILE_URL" to "https://tiles.example.org/{z}/{x}/{y}.mvt")).tiles.vectorAttribution,
        )
    }

    @Test
    fun `allowed hosts are a comma-separated list`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertNull(MotisMcpConfig.fromEnv(mapOf(contact)).allowedHosts)
        assertNull(MotisMcpConfig.fromEnv(mapOf(contact, "MCP_ALLOWED_HOSTS" to " , ")).allowedHosts)
        assertEquals(
            listOf("mcp.example.org", "motis.example.org"),
            MotisMcpConfig.fromEnv(mapOf(contact, "MCP_ALLOWED_HOSTS" to "mcp.example.org, motis.example.org,")).allowedHosts,
        )
    }

    @Test
    fun `the SNCF real time overlay and alerts share one HTTP client`() {
        val config = MotisMcpConfig.fromEnv(mapOf("MOTIS_APP_CONTACT" to "you@example.org"))
        assertSame(config.sncfHttpClient(OkHttp), config.sncfHttpClient(OkHttp))
    }

    @Test
    fun `the SNCF real time overlay and alerts are on by default`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(1, MotisMcpConfig.fromEnv(mapOf(contact)).realtimeOverlays(userAgent = null).size)
        assertEquals(1, MotisMcpConfig.fromEnv(mapOf(contact)).alertSources(userAgent = null).size)
        assertTrue(MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_SNCF_REALTIME" to " TRUE ")).sncfRealtime)
        assertEquals(emptyList(), MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_SNCF_REALTIME" to "false")).realtimeOverlays(userAgent = null))
        assertEquals(emptyList(), MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_SNCF_REALTIME" to "false")).alertSources(userAgent = null))
        val error = assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_SNCF_REALTIME" to "off")) }
        assertTrue(error.message!!.startsWith("MOTIS_SNCF_REALTIME must be true or false"), error.message)
    }

    @Test
    fun `the SNCF feeds are downloaded, or read from the store where they are refreshed`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(SNCF_FEED_BASE_URL, MotisMcpConfig.fromEnv(mapOf(contact)).sncfFeedBaseUrl)

        val mirror = MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_SNCF_FEED_BASE_URL" to "http://mirror.test/"))
        assertEquals("http://mirror.test/", mirror.sncfFeedBaseUrl)
        val store = InMemoryFeedStore()
        assertEquals(1, mirror.realtimeOverlays(userAgent = null, store).size)
        assertEquals(1, mirror.alertSources(userAgent = null, store).size)
        mirror.sncfFeedRefresher(userAgent = null, store)
    }

    @Test
    fun `the shapes are repaired by default`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertTrue(MotisMcpConfig.fromEnv(mapOf(contact)).repairShapes)
        assertTrue(MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_REPAIR_SHAPES" to " ")).repairShapes)
        assertFalse(MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_REPAIR_SHAPES" to "False")).repairShapes)
        val error = assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_REPAIR_SHAPES" to "no")) }
        assertEquals("MOTIS_REPAIR_SHAPES must be true or false: \"no\"", error.message)
    }

    @Test
    fun `the data of Transitous are switched daily at half past five in Berlin, of another server when configured`() {
        val contact = "MOTIS_APP_CONTACT" to "you@example.org"
        assertEquals(DataUpdate.TRANSITOUS, MotisMcpConfig.fromEnv(mapOf(contact)).dataUpdate)
        assertNull(MotisMcpConfig.fromEnv(mapOf("MOTIS_BASE_URL" to "https://motis.example.org")).dataUpdate)
        assertEquals(
            DataUpdate(LocalTime.of(3, 0), ZoneId.of("UTC")),
            MotisMcpConfig.fromEnv(mapOf("MOTIS_BASE_URL" to "https://motis.example.org", "MOTIS_DATA_UPDATE_TIME" to "03:00 UTC")).dataUpdate,
        )
        assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_DATA_UPDATE_TIME" to "3h")) }
        assertFailsWith<IllegalArgumentException> { MotisMcpConfig.fromEnv(mapOf(contact, "MOTIS_DATA_UPDATE_TIME" to "03:00 Mars/Olympus")) }
    }

    @Test
    fun `Claude view domain is derived from the endpoint URL`() {
        // first 32 hexadecimal characters of sha256("https://example.com/mcp"), as computeAppDomainForClaude of ext-apps
        assertEquals("c3d80a4ed901ee05b21755a88273b4a4.claudemcpcontent.com", claudeViewDomain("https://example.com/mcp"))
    }

    @Test
    fun `Transitous hosts are detected`() {
        assertTrue(MotisMcpConfig.isTransitous("https://api.transitous.org/"))
        assertTrue(MotisMcpConfig.isTransitous("https://API.Transitous.org:443"))
        assertTrue(MotisMcpConfig.isTransitous("https://transitous.org"))
        assertFalse(MotisMcpConfig.isTransitous("http://motis:8080/"))
        assertFalse(MotisMcpConfig.isTransitous("https://nottransitous.org/"))
        assertFalse(MotisMcpConfig.isTransitous("https://example.org/?transitous.org"))
    }
}
