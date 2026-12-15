@file:OptIn(ExperimentalSerializationApi::class)

package org.litote.motis.mcp.realtime.sncf

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.litote.motis.client.model.StopTime
import java.io.InputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader
import kotlin.time.Instant

/**
 * Tracks of the SNCF trains from the SIRI Lite estimated timetable of the SNCF, by train number (`TrainNumberRef`), the
 * tracks of each journey by aimed time. The tracks are only known shortly before the departure. [time] is the time of the
 * feed (its first `ResponseTimestamp`), null when unknown.
 */
internal class TrackIndex(private val journeys: Map<String, List<Journey>>, val time: Instant? = null) {
    /** Tracks by aimed time, null when not known yet; a time shared by several calls of the journey matches none of them. */
    class Journey(val departures: Map<Instant, String?>, val arrivals: Map<Instant, String?>)

    val size: Int get() = journeys.values.sumOf { it.size }

    /**
     * The journeys of each train number with a track known in one of them, as indexes of their own, without time (the
     * items of a [SncfTrainStore]): all the journeys of such a number are kept, a stop time matching only one of them.
     */
    fun byTrain(): Map<String, TrackIndex> =
        journeys
            .filterValues { list -> list.any { j -> j.departures.values.any { it != null } || j.arrivals.values.any { it != null } } }
            .mapValues { (number, list) -> TrackIndex(mapOf(number to list.sortedWith(JOURNEY_ORDER))) }

    /** [stopTime] with the track of its journey, null when it has one or when no journey, or more than one, matches. */
    fun patch(stopTime: StopTime): StopTime? {
        if (stopTime.place.track != null || stopTime.place.scheduledTrack != null) return null
        val number = stopTime.tripShortName.trimStart('0').takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val departure = stopTime.place.scheduledDeparture
        val arrival = stopTime.place.scheduledArrival
        val journey =
            journeys[number]
                ?.filter { if (departure != null) departure in it.departures else arrival != null && arrival in it.arrivals }
                ?.singleOrNull()
                ?: return null
        val track = (if (departure != null) journey.departures[departure] else journey.arrivals[arrival]) ?: return null
        return stopTime.copy(place = stopTime.place.copy(track = track))
    }

    /**
     * The index in protobuf (see [Encoded]): what the refresh of the feeds stores, about ten times smaller than the
     * feed, and read without parsing XML.
     */
    fun encode(): ByteArray =
        ProtoBuf.encodeToByteArray(
            Encoded.serializer(),
            Encoded(
                journeys.flatMap { (number, list) ->
                    list.map { EncodedJourney(number, it.departures.encoded(), it.arrivals.encoded()) }
                },
                time?.epochSeconds,
            ),
        )

    private fun Map<Instant, String?>.encoded(): List<EncodedCall> = entries.sortedBy { it.key }.map { (time, track) -> EncodedCall(time.epochSeconds, track) }

    /** Format of [encode]: a new format gets a new key in the store (see [SncfFeed.TRACKS]). */
    @Serializable
    private class Encoded(
        @ProtoNumber(1) val journeys: List<EncodedJourney> = emptyList(),
        /** [time] in epoch seconds. */
        @ProtoNumber(2) val time: Long? = null,
    )

    @Serializable
    private class EncodedJourney(
        @ProtoNumber(1) val number: String,
        @ProtoNumber(2) val departures: List<EncodedCall> = emptyList(),
        @ProtoNumber(3) val arrivals: List<EncodedCall> = emptyList(),
    )

    /** A call at [time] (epoch seconds), its [track] null when not known yet. */
    @Serializable
    private class EncodedCall(@ProtoNumber(1) val time: Long, @ProtoNumber(2) val track: String? = null)

    private class Call(
        var aimedDeparture: Instant? = null,
        var aimedArrival: Instant? = null,
        var departurePlatform: String? = null,
        var arrivalPlatform: String? = null,
    )

    companion object {
        /** A total order of the journeys of a train: the same journeys give the same encoding, whatever their order. */
        private val JOURNEY_ORDER: Comparator<Journey> =
            compareBy<Journey> { j -> (j.departures.keys + j.arrivals.keys).minOrNull() }
                .thenBy { j -> j.departures.entries.sortedBy { it.key }.toString() }
                .thenBy { j -> j.arrivals.entries.sortedBy { it.key }.toString() }

        /** The journeys of [indexes] in one index, without time (the trains read from a [SncfTrainStore]). */
        fun merge(indexes: Collection<TrackIndex>): TrackIndex =
            TrackIndex(indexes.flatMap { it.journeys.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.flatten() })

        /** Reads an index written by [encode]. */
        fun decode(bytes: ByteArray): TrackIndex =
            ProtoBuf.decodeFromByteArray(Encoded.serializer(), bytes).let { encoded ->
                TrackIndex(
                    encoded.journeys.groupBy({ it.number }) { Journey(it.departures.decoded(), it.arrivals.decoded()) },
                    encoded.time?.let(Instant::fromEpochSeconds),
                )
            }

        private fun List<EncodedCall>.decoded(): Map<Instant, String?> = associate { Instant.fromEpochSeconds(it.time) to it.track }

        /** Reads the journeys of a SIRI Lite `EstimatedTimetableDelivery`, in a stream: the feed is about 16 MB. */
        fun parse(input: InputStream): TrackIndex {
            val factory =
                XMLInputFactory.newDefaultFactory().apply {
                    setProperty(XMLInputFactory.SUPPORT_DTD, false)
                    setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
                }
            val reader = factory.createXMLStreamReader(input)
            val parser = SiriParser()
            try {
                while (reader.hasNext()) {
                    when (reader.next()) {
                        XMLStreamConstants.START_ELEMENT -> parser.start(reader)
                        XMLStreamConstants.END_ELEMENT -> parser.end(reader.localName)
                    }
                }
            } finally {
                reader.close()
            }
            return parser.index()
        }

        /** The state of a [parse]: the journey and the call being read. */
        private class SiriParser {
            private val journeys: MutableList<Pair<String, TrackIndex.Journey>> = mutableListOf<Pair<String, Journey>>()
            private var number: String? = null
            private var calls: MutableList<TrackIndex.Call> = mutableListOf<Call>()
            private var call: Call? = null
            private var time: Instant? = null

            fun start(reader: XMLStreamReader) {
                when (reader.localName) {
                    "ResponseTimestamp" -> if (time == null) time = instant(reader.elementText)
                    "EstimatedVehicleJourney" -> {
                        number = null
                        calls = mutableListOf()
                    }
                    "TrainNumberRef" -> reader.elementText.trim().trimStart('0').let { if (number == null && it.isNotEmpty()) number = it }
                    "RecordedCall", "EstimatedCall" -> call = Call()
                    "AimedDepartureTime" -> call?.aimedDeparture = instant(reader.elementText)
                    "AimedArrivalTime" -> call?.aimedArrival = instant(reader.elementText)
                    "DeparturePlatformName" -> call?.departurePlatform = reader.elementText.trim().ifEmpty { null }
                    "ArrivalPlatformName" -> call?.arrivalPlatform = reader.elementText.trim().ifEmpty { null }
                }
            }

            fun end(name: String) {
                when (name) {
                    "RecordedCall", "EstimatedCall" -> {
                        call?.let { calls += it }
                        call = null
                    }
                    "EstimatedVehicleJourney" ->
                        number?.let { journeys += it to Journey(calls.byTime({ it.aimedDeparture }) { it.departurePlatform }, calls.byTime({ it.aimedArrival }) { it.arrivalPlatform }) }
                }
            }

            fun index(): TrackIndex = TrackIndex(journeys.groupBy({ it.first }, { it.second }), time)
        }

        private fun instant(text: String): Instant? = runCatching { Instant.parse(text.trim()) }.getOrNull()

        private fun List<Call>.byTime(time: (Call) -> Instant?, track: (Call) -> String?): Map<Instant, String?> =
            mapNotNull { c -> time(c)?.let { it to c } }
                .groupBy({ it.first }, { it.second })
                .mapNotNull { (t, c) -> c.singleOrNull()?.let { t to track(it) } }
                .toMap()
    }
}
