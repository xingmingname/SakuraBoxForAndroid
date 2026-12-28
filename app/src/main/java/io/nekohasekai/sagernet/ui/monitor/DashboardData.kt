package io.nekohasekai.sagernet.ui.monitor

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.bg.proto.TrafficTotals

data class DashboardStatus(
    val state: Int,
    val started: Long,
    val tun: Boolean,
    val name: String,
    val protocol: String,
    val hops: List<String>,
    val hopCount: Int,
    val sampledAt: Long,
    val bytes: TrafficTotals?,
)

internal fun dashboardRate(now: TrafficTotals, before: TrafficTotals, elapsedMs: Long): TrafficTotals? {
    if (elapsedMs <= 0 || now.rx < before.rx || now.tx < before.tx) return null
    return TrafficTotals(((now.rx - before.rx) * (1000.0 / elapsedMs)).toLong(),
        ((now.tx - before.tx) * (1000.0 / elapsedMs)).toLong())
}

/** The displayed rate needs just one baseline, scoped to a single VPN session. */
internal class DashboardSpeed {
    private var started = 0L
    private var sampledAt = 0L
    private var previous: TrafficTotals? = null
    private var rate: TrafficTotals? = null

    fun reset() {
        previous = null
        rate = null
    }

    fun update(status: DashboardStatus?): TrafficTotals? {
        if (status?.bytes == null) {
            reset()
            return null
        }
        val bytes = status.bytes
        val baseline = previous?.takeIf { started == status.started }
        val elapsed = status.sampledAt - sampledAt
        // Binding and the first monitor frame can deliver the same sample twice.
        if (baseline != null && elapsed in 0L until 500L) return rate
        rate = if (baseline != null && elapsed in 500L..4000L) {
            dashboardRate(bytes, baseline, elapsed)
        } else null
        started = status.started
        sampledAt = status.sampledAt
        previous = bytes
        return rate
    }
}

internal fun decodeDashboardTraffic(payload: String?): TrafficTotals? {
    if (payload == null) return null
    val json = JsonParser.parseString(payload).asJsonObject
    return TrafficTotals(json["rx"].asLong.coerceAtLeast(0), json["tx"].asLong.coerceAtLeast(0))
}

internal data class DashboardConnection(
    val connection: MonitoredConnection,
    val appName: String?,
    val rate: TrafficTotals?,
) {
    val speed get() = rate?.let { it.rx.toDouble() + it.tx } ?: -1.0
}

internal data class DashboardFilter(
    val query: String = "",
    val network: String = "",
    val bySpeed: Boolean = false,
    val expanded: Boolean = false,
    val page: Int = 0,
)

internal data class DashboardPage(val rows: List<DashboardConnection>, val total: Int, val page: Int, val pages: Int)

internal fun filterDashboardConnections(rows: List<DashboardConnection>, filter: DashboardFilter): DashboardPage {
    val query = filter.query.trim()
    val matching = rows.asSequence()
        .filter { filter.network.isEmpty() || it.connection.network.equals(filter.network, ignoreCase = true) }
        .filter {
            query.isEmpty() || it.connection.domain.contains(query, ignoreCase = true) ||
                it.connection.destination.contains(query, ignoreCase = true) ||
                it.appName?.contains(query, ignoreCase = true) == true ||
                (it.appName != null && it.connection.packages.any { name -> name.contains(query, ignoreCase = true) })
        }
        .toList()
    val sorted = if (filter.bySpeed) matching.sortedWith(compareByDescending<DashboardConnection> { it.speed }
        .thenBy { it.connection.createdAt }.thenBy { it.connection.id }) else matching
    val size = if (filter.expanded) 32 else 5
    val pages = if (filter.expanded) ((sorted.size + size - 1) / size).coerceAtLeast(1) else 1
    val page = filter.page.coerceIn(0, pages - 1)
    return DashboardPage(sorted.drop(page * size).take(size), sorted.size, page, pages)
}
