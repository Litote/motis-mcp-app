package org.litote.motis.mastodon.alerts

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** The alerts of the accounts, kept until they are over. */
interface AlertStore {
    /** Keeps the new [alert]: false when its account has another one of the same number. */
    suspend fun create(alert: Alert): Boolean

    /** Replaces [alert], unless it was stopped meanwhile (or stopped, and its number taken by another one). */
    suspend fun update(alert: Alert)

    /** Deletes [alert], not another one having taken its number. */
    suspend fun delete(alert: Alert)

    /** The alerts of [owner] ([Alert.owner]), by their number. */
    suspend fun of(owner: String): List<Alert>

    /** The alerts to check at [now], the oldest first, [limit] at most. */
    suspend fun due(now: Instant, limit: Int): List<Alert>

    /** The alerts of all the accounts. */
    suspend fun count(): Int
}

/** An [AlertStore] in memory, for a single process (the server in Docker) and the tests: lost when the process stops. */
class InMemoryAlertStore : AlertStore {
    private val alerts: ConcurrentHashMap<Pair<String, Int>, Alert> = ConcurrentHashMap()

    private fun key(alert: Alert): Pair<String, Int> = alert.owner to alert.number

    override suspend fun create(alert: Alert): Boolean = alerts.putIfAbsent(key(alert), alert) == null

    override suspend fun update(alert: Alert) {
        alerts.computeIfPresent(key(alert)) { _, kept -> if (kept.id == alert.id) alert else kept }
    }

    override suspend fun delete(alert: Alert) {
        alerts.computeIfPresent(key(alert)) { _, kept -> kept.takeIf { it.id != alert.id } }
    }

    override suspend fun of(owner: String): List<Alert> = alerts.values.filter { it.owner == owner }.sortedBy { it.number }

    override suspend fun due(now: Instant, limit: Int): List<Alert> = alerts.values.filter { it.nextAt <= now }.sortedBy { it.nextAt }.take(limit)

    override suspend fun count(): Int = alerts.size
}
