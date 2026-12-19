package org.litote.motis.mcp.lambda.aws

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.ssm.SsmClient
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.net.url.Url
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.litote.motis.mastodon.BotConfig
import org.litote.motis.mastodon.BotConfig.Companion.toJson
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SsmBotConfigsTest {
    private fun config(id: String): BotConfig = BotConfig(id, "example.social", "token", "private", "p256dh", "auth", "server", "https://bot.example.org/bot/push/$id")

    private val parameters: Map<String, String> =
        mapOf(
            "/x/bot/a" to config("a").toJson(),
            "/x/bot/b" to "{not json",
            "/x/bot/c" to config("other").toJson(),
        )

    private val paths: MutableList<String> = mutableListOf()

    private val configs: SsmBotConfigs =
        SsmBotConfigs(prefix = "/x/bot/", expected = listOf("a", "missing")) { path ->
            paths += path
            parameters.toList()
        }

    @Test
    fun `all the bots are the parameters of the path that are configurations of their id`() =
        runBlocking {
            assertEquals(listOf(config("a")), configs.all())
            assertEquals(listOf("/x/bot"), paths)
        }

    /**
     * A mock of SSM (its JSON protocol, the operation in `X-Amz-Target`) serving [parameters], those of a path in pages
     * of two, to [test] through [SsmBotConfigs.of]; the requests are recorded in [requests].
     */
    private fun withSsm(requests: MutableList<JsonObject>, test: suspend (SsmClient) -> Unit) {
        val stored = parameters + ("/x/bot/empty" to null)
        val names = stored.keys.sorted()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { exchange ->
            val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
            requests += request
            fun parameter(name: String) = buildJsonObject {
                put("Name", name)
                stored[name]?.let { put("Value", it) }
            }
            val (status, body) =
                when (exchange.requestHeaders.getFirst("X-Amz-Target")) {
                    "AmazonSSM.GetParametersByPath" -> {
                        val start = (request["NextToken"] as? JsonPrimitive)?.content?.toInt() ?: 0
                        val page = names.drop(start).take(2)
                        200 to buildJsonObject {
                            put("Parameters", buildJsonArray { page.forEach { add(parameter(it)) } })
                            if (start + 2 < names.size) put("NextToken", (start + 2).toString())
                        }
                    }
                    "AmazonSSM.PutParameter" -> 200 to buildJsonObject { put("Version", 1); put("Tier", "Standard") }
                    "AmazonSSM.DeleteParameter" ->
                        if (request.getValue("Name").jsonPrimitive.content.endsWith("gone")) {
                            400 to buildJsonObject { put("__type", "ParameterNotFound") }
                        } else {
                            200 to buildJsonObject {}
                        }
                    else -> 400 to buildJsonObject { put("__type", "UnknownOperationException") }
                }
            val bytes = body.toString().encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/x-amz-json-1.1")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            runBlocking {
                SsmClient {
                    region = "eu-west-3"
                    endpointUrl = Url.parse("http://127.0.0.1:${http.address.port}")
                    credentialsProvider = StaticCredentialsProvider(Credentials("local", "local"))
                }.use { ssm -> test(ssm) }
            }
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun `the parameters of the path are read from SSM, decrypted, page after page`() {
        val requests = mutableListOf<JsonObject>()
        withSsm(requests) { ssm -> assertEquals(listOf(config("a")), SsmBotConfigs.of(ssm, "/x/bot/", listOf("a")).all()) }
        assertEquals(true, requests.all { it.getValue("WithDecryption").jsonPrimitive.content == "true" })
        val paths = requests
        // 4 parameters (one without value), 2 a page
        assertEquals(2, paths.size)
        assertEquals(listOf("/x/bot"), paths.map { it.getValue("Path").jsonPrimitive.content }.distinct())
        assertEquals(listOf("false"), paths.map { it.getValue("Recursive").jsonPrimitive.content }.distinct())
    }

    @Test
    fun `the configuration of a bot installed in self-service is written as a SecureString, replacing the previous one`() {
        val requests = mutableListOf<JsonObject>()
        withSsm(requests) { ssm -> SsmBotConfigWriter(ssm, "/x/bot/").write(config("s-abc")) }
        val put = requests.single()
        assertEquals("/x/bot/s-abc", put.getValue("Name").jsonPrimitive.content)
        assertEquals(config("s-abc"), BotConfig.parse(put.getValue("Value").jsonPrimitive.content))
        assertEquals("SecureString", put.getValue("Type").jsonPrimitive.content)
        assertEquals("true", put.getValue("Overwrite").jsonPrimitive.content)
    }

    @Test
    fun `the parameter of a bot installed in self-service is removed, once, never that of a bot of the operator`() {
        val requests = mutableListOf<JsonObject>()
        withSsm(requests) { ssm ->
            val writer = SsmBotConfigWriter(ssm, "/x/bot/")
            writer.remove("s-abc")
            // removed already by another instance
            writer.remove("s-gone")
            assertFailsWith<IllegalArgumentException> { writer.remove("errance") }
        }
        assertEquals(listOf("/x/bot/s-abc", "/x/bot/s-gone"), requests.map { it.getValue("Name").jsonPrimitive.content })
    }
}
