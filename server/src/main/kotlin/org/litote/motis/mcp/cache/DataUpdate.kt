package org.litote.motis.mcp.cache

import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * The daily switch of a MOTIS server to the data it imported, at [time] in [zone]: the responses depending on its data
 * (e.g. the ids of the stops found by a geocoding) are kept until the next one.
 */
data class DataUpdate(val time: LocalTime, val zone: ZoneId) {
    /** How long from [now] until the next switch (at most a day). */
    fun untilNext(now: Instant): Duration {
        val current = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(now.toEpochMilliseconds()), zone)
        val today = current.with(time)
        val next = if (today.isAfter(current)) today else today.plusDays(1).with(time)
        return (next.toInstant().toEpochMilli() - now.toEpochMilliseconds()).milliseconds
    }

    override fun toString(): String = "$time $zone"

    companion object {
        /**
         * Transitous: its main server switches to the data imported in the night at 05:00 Europe/Berlin, a secondary one
         * at 02:30 UTC (systemd timer `motis-update-feeds`, `ansible/hosts` of public-transport/transitous, December
         * 2026), then restarts MOTIS: half an hour of margin.
         */
        val TRANSITOUS: DataUpdate = DataUpdate(LocalTime.of(5, 30), ZoneId.of("Europe/Berlin"))

        /** The switch written `HH:mm <zone>`, e.g. `05:30 Europe/Berlin`. */
        fun parse(value: String): DataUpdate {
            val parts = value.trim().split(Regex("\\s+"))
            require(parts.size == 2) { "MOTIS_DATA_UPDATE_TIME must be \"HH:mm <time zone>\", e.g. \"05:30 Europe/Berlin\": \"$value\"" }
            return try {
                DataUpdate(LocalTime.parse(parts[0]), ZoneId.of(parts[1]))
            } catch (e: DateTimeParseException) {
                throw IllegalArgumentException("MOTIS_DATA_UPDATE_TIME: invalid time \"${parts[0]}\"", e)
            } catch (e: java.time.DateTimeException) {
                throw IllegalArgumentException("MOTIS_DATA_UPDATE_TIME: invalid time zone \"${parts[1]}\"", e)
            }
        }
    }
}
