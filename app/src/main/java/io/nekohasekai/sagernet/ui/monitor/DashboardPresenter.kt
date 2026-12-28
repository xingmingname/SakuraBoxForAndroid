package io.nekohasekai.sagernet.ui.monitor

import android.content.Context
import io.nekohasekai.sagernet.bg.proto.TrafficTotals

internal data class DashboardFrame(
    val monitor: ConnectionMonitorState,
    val rate: TrafficTotals?,
    val connections: DashboardPage,
)

/** All package lookups, rate calculations and filtering are performed off the UI thread. */
internal class DashboardPresenter(context: Context) {
    private val applications = DashboardAppLookup(context.applicationContext.packageManager)
    private var previousConnections = emptyMap<String, DashboardConnection>()
    private var previousSession = 0L
    private val speed = DashboardSpeed()
    private var last: ConnectionMonitorState? = null
    private var rows = emptyList<DashboardConnection>()
    private var rate: TrafficTotals? = null

    fun pause() {
        speed.reset()
        previousConnections = emptyMap()
        last = null
    }

    fun frame(state: ConnectionMonitorState, filter: DashboardFilter): DashboardFrame {
        if (last !== state) {
            val session = state.dashboard?.started ?: 0
            if (session != previousSession) previousConnections = emptyMap()
            previousSession = session
            applications.beginBatch()
            rows = state.connections.map { item ->
                val old = previousConnections[item.id]
                val bytes = TrafficTotals(item.download, item.upload)
                val elapsed = item.duration - (old?.connection?.duration ?: 0)
                val rate = when {
                    old == null -> null
                    elapsed == 0L && item.download == old.connection.download && item.upload == old.connection.upload -> old.rate
                    elapsed in 1..4000 -> dashboardRate(bytes,
                        TrafficTotals(old.connection.download, old.connection.upload), elapsed)
                    else -> null
                }
                val packageName = item.packages.singleOrNull()
                val name = if (packageName != null && item.ownerUid != null) {
                    applications.label(item.ownerUid, packageName)
                } else null
                DashboardConnection(item, name, rate)
            }
            previousConnections = rows.associateBy { it.connection.id }
            rate = speed.update(state.dashboard)
            last = state
        }
        return DashboardFrame(state, rate, filterDashboardConnections(rows, filter))
    }
}
