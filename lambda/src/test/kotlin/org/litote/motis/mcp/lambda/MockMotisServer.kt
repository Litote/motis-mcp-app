package org.litote.motis.mcp.lambda

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess

private const val PORT: Int = 8090

private const val S3_PORT: Int = 8091

/**
 * Feeds of the SNCF served at `/sncf/<path>`: recorded ones, the trip updates feed as the alerts one (no alert), dated
 * now (see [dated]) so that the refresh does not reject them as stale.
 */
private val SNCF_FEEDS: Map<String, String> =
    mapOf(
        "sncf-gtfs-rt-trip-updates" to "sncf-trip-updates.pb",
        "sncf-siri-lite-estimated-timetable" to "sncf-siri-et.xml",
        "sncf-gtfs-rt-service-alerts" to "sncf-trip-updates.pb",
    )

/** The requests to the mock of S3, e.g. `PUT /reports/reports/2026/12/08/<id>.json`, listed by `GET /requests`. */
private val s3Requests: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

private class S3Object(val bytes: ByteArray, val lastModified: ZonedDateTime)

private val s3Objects: ConcurrentHashMap<String, S3Object> = ConcurrentHashMap()

/** Resource answering a request of the journeys from Paris to Nantes, or of the departures of a stop, null for any other request. */
private fun fixture(path: String, query: Map<String, String>): String? =
    when (path) {
        "/api/v1/geocode" -> mapOf("Paris" to "geocode-paris", "Nantes" to "geocode-nantes")[query["text"]]
        // the centers of the cities are coordinates, the stations are stop ids
        "/api/v6/plan" -> if (query["fromPlace"].orEmpty().contains(',')) "plan-centers" else "plan-stations"
        "/api/v6/stoptimes" -> "stoptimes"
        else -> null
    }

private fun HttpExchange.respond() {
    if (requestURI.path.startsWith("/sncf/")) return respondSncfFeed()
    val query = requestURI.query.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
    val body = fixture(requestURI.path, query)?.let { object {}.javaClass.getResourceAsStream("/motis/$it.json")!!.readBytes() }
    println("MOTIS: $requestMethod $requestURI -> ${if (body == null) 404 else 200}")
    if (body == null) {
        sendResponseHeaders(404, -1)
    } else {
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(200, body.size.toLong())
        responseBody.write(body)
    }
    close()
}

private fun HttpExchange.respondSncfFeed() {
    val body = SNCF_FEEDS[requestURI.path.removePrefix("/sncf/")]?.let { dated(it, object {}.javaClass.getResourceAsStream("/sncf/$it")!!.readBytes()) }
    println("SNCF: $requestMethod $requestURI -> ${if (body == null) 404 else 200}")
    send(if (body == null) 404 else 200, body)
}

/** The recorded feed [name] dated now: the timestamp of the header of a GTFS-RT feed, the `ResponseTimestamp` of a SIRI one. */
internal fun dated(name: String, feed: ByteArray): ByteArray {
    val now = Instant.now()
    return if (name.endsWith(".xml")) {
        feed.decodeToString().replace(Regex("<ResponseTimestamp>[^<]*</ResponseTimestamp>"), "<ResponseTimestamp>$now</ResponseTimestamp>").encodeToByteArray()
    } else {
        // FeedMessage: header (1, length-delimited) whose timestamp is field 3 (varint)
        rewriteField(feed, 1) { header -> rewriteField(header, 3, varint = now.epochSecond) }
    }
}

/**
 * The protobuf [message] with its field [number]: the length-delimited one changed by [nested], or the varint one replaced
 * by [varint].
 */
private fun rewriteField(message: ByteArray, number: Int, varint: Long? = null, nested: ((ByteArray) -> ByteArray)? = null): ByteArray {
    val out = ByteArrayOutputStream()
    var i = 0

    fun readVarint(): Long {
        var value = 0L
        var shift = 0
        while (true) {
            val b = message[i++].toInt()
            value = value or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return value
            shift += 7
        }
    }
    while (i < message.size) {
        val start = i
        val tag = readVarint()
        val field = (tag ushr 3).toInt()
        when ((tag and 7).toInt()) {
            0 -> {
                readVarint()
                if (field == number && varint != null) {
                    out.writeVarint(tag)
                    out.writeVarint(varint)
                    continue
                }
            }
            1 -> i += 8
            2 -> {
                val length = readVarint().toInt()
                if (field == number && nested != null) {
                    val value = nested(message.copyOfRange(i, i + length))
                    i += length
                    out.writeVarint(tag)
                    out.writeVarint(value.size.toLong())
                    out.write(value)
                    continue
                }
                i += length
            }
            5 -> i += 4
            else -> error("wire type ${tag and 7} not supported")
        }
        out.write(message, start, i - start)
    }
    return out.toByteArray()
}

private fun ByteArrayOutputStream.writeVarint(value: Long) {
    var v = value
    while (v and 0x7fL.inv() != 0L) {
        write(((v and 0x7f) or 0x80).toInt())
        v = v ushr 7
    }
    write(v.toInt())
}

private fun HttpExchange.send(status: Int, body: ByteArray?) {
    sendResponseHeaders(status, body?.size?.toLong() ?: -1)
    body?.let { responseBody.write(it) }
    close()
}

/**
 * Mock of S3 in path style (`/<bucket>/<key>`), without checking the signatures: PutObject keeps the object, GetObject
 * returns it with its `Last-Modified`, `NoSuchKey` when missing. `GET /requests` lists the requests received.
 */
private fun HttpExchange.respondS3() {
    val path = requestURI.path
    if (path == "/requests") {
        responseHeaders.add("Content-Type", "text/plain")
        return send(200, s3Requests.joinToString("\n").encodeToByteArray())
    }
    s3Requests += "$requestMethod $path"
    when (requestMethod) {
        "PUT" -> {
            s3Objects[path] = S3Object(requestBody.readBytes(), ZonedDateTime.now(ZoneOffset.UTC))
            responseHeaders.add("ETag", "\"${path.hashCode()}\"")
            send(200, null)
        }
        "GET" -> {
            val stored = s3Objects[path]
            if (stored == null) {
                responseHeaders.add("Content-Type", "application/xml")
                send(404, "<Error><Code>NoSuchKey</Code><Message>missing</Message></Error>".encodeToByteArray())
            } else {
                responseHeaders.add("Content-Type", "application/octet-stream")
                responseHeaders.add("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME.format(stored.lastModified))
                responseHeaders.add("ETag", "\"${path.hashCode()}\"")
                send(200, stored.bytes)
            }
        }
        else -> send(405, null)
    }
}

/**
 * Runs the command [args] (the smoke test of the native executable, see `:lambda:smokeTest`) with a mock of the MOTIS API,
 * so that it does not depend on Transitous: its port is in `MOCK_MOTIS_PORT`. The fixtures are answers of Transitous,
 * shortened (2 itineraries, without geometry); any other request gets a 404, which fails the smoke test. The same
 * server serves the feeds of the SNCF at `/sncf/` (`MOTIS_SNCF_FEED_BASE_URL`), and a mock of S3 listens on
 * `MOCK_S3_PORT` (see [respondS3]).
 */
fun main(args: Array<String>) {
    val server = HttpServer.create(InetSocketAddress(PORT), 0)
    server.createContext("/") { it.respond() }
    server.start()
    val s3 = HttpServer.create(InetSocketAddress(S3_PORT), 0)
    s3.createContext("/") { it.respondS3() }
    s3.start()
    val command = ProcessBuilder(*args).inheritIO()
    command.environment()["MOCK_MOTIS_PORT"] = "$PORT"
    command.environment()["MOCK_S3_PORT"] = "$S3_PORT"
    val status = command.start().waitFor()
    server.stop(0)
    s3.stop(0)
    exitProcess(status)
}
