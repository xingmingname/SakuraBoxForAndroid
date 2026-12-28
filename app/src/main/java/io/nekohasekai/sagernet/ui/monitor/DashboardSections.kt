package io.nekohasekai.sagernet.ui.monitor

import android.content.Context
import android.os.SystemClock
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.use
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.proto.TrafficTotals

internal class DashboardSections(
    private val context: Context,
    private val onFilter: (DashboardFilter) -> Unit,
) {
    val header = sectionColumn()
    val footer = sectionColumn()
    private val secondary = context.obtainStyledAttributes(intArrayOf(android.R.attr.textColorSecondary))
        .use { it.getColorStateList(0) }
    private val status: TextView
    private val node: TextView
    private val count: TextView
    private val memory: TextView
    private val downloadRate: TextView
    private val uploadRate: TextView
    private val connections: TextView
    private val navigation = ChipGroup(context).apply { isVisible = false }
    private val expand: Chip
    private val previous: Chip
    private val next: Chip
    private val page: TextView
    private val download: TextView
    private val upload: TextView
    private val recordedDownload: TextView
    private val recordedUpload: TextView
    private val topology: TextView
    private var currentPage = 0
    private var filter = DashboardFilter()

    init {
        status = heading(header)
        node = text(header)
        val overview = pair(header)
        count = metric(overview, R.string.monitor_active_count)
        memory = metric(overview, R.string.monitor_memory)

        section(header, R.string.dashboard_traffic)
        val speed = pair(header)
        downloadRate = metric(speed, R.string.dashboard_speed_rx)
        uploadRate = metric(speed, R.string.dashboard_speed_tx)
        val current = pair(header)
        download = metric(current, R.string.dashboard_session_rx)
        upload = metric(current, R.string.dashboard_session_tx)
        val history = pair(header)
        recordedDownload = metric(history, R.string.dashboard_history_rx)
        recordedUpload = metric(history, R.string.dashboard_history_tx)

        section(header, R.string.dashboard_connections)
        val input = TextInputLayout(context).apply { hint = string(R.string.dashboard_query) }
        val edit = TextInputEditText(input.context).apply {
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(256))
            doAfterTextChanged { value -> updateFilter { it.copy(query = value.toString(), page = 0) } }
        }
        input.addView(edit, LinearLayout.LayoutParams(MATCH, WRAP))
        header.addView(input, LinearLayout.LayoutParams(MATCH, WRAP))
        addNetworkFilter()
        header.addView(MaterialCheckBox(context).apply {
            setText(R.string.dashboard_speed_sort)
            setOnCheckedChangeListener { _, checked -> updateFilter { it.copy(bySpeed = checked, page = 0) } }
        })
        connections = text(header, small = true)

        footer.addView(navigation, LinearLayout.LayoutParams(MATCH, WRAP))
        expand = chip(navigation, string(R.string.dashboard_expand)) {
            updateFilter { it.copy(expanded = !it.expanded, page = 0) }
        }
        previous = chip(navigation, string(R.string.dashboard_previous)) {
            updateFilter { it.copy(page = (currentPage - 1).coerceAtLeast(0)) }
        }
        next = chip(navigation, string(R.string.dashboard_next)) {
            updateFilter { it.copy(page = currentPage + 1) }
        }
        page = text(footer, small = true).apply { isVisible = false }

        section(footer, R.string.dashboard_topology)
        topology = text(footer)
        text(footer, small = true).setText(R.string.dashboard_topology_scope)
    }

    fun render(frame: DashboardFrame) {
        val monitor = frame.monitor
        val value = monitor.dashboard
        val state = when (value?.state) {
            BaseService.State.Connected.ordinal -> R.string.dashboard_connected
            BaseService.State.Connecting.ordinal -> R.string.dashboard_connecting
            BaseService.State.Stopping.ordinal -> R.string.dashboard_stopping
            BaseService.State.Stopped.ordinal -> R.string.monitor_disconnected
            else -> if (monitor.connected == false) R.string.monitor_disconnected else R.string.monitor_unavailable
        }
        val statusText = string(state)
        val active = value?.takeIf { state == R.string.dashboard_connected && it.started > 0 }
        val unknown = string(R.string.monitor_unavailable)
        status.update(if (active != null) {
            val mode = if (active.tun) R.string.dashboard_tun else R.string.dashboard_proxy_only
            val duration = monitorDuration(SystemClock.elapsedRealtime() - active.started)
            string(R.string.dashboard_status_summary, statusText, string(mode), duration)
        } else statusText)
        node.isVisible = active != null
        if (active != null) {
            node.update(if (active.name.isNotBlank()) {
                string(R.string.dashboard_node, active.name, active.protocol)
            } else string(R.string.monitor_unknown))
        }

        val available = active != null && monitor.available
        count.update(monitor.count?.takeIf { available }?.toString()
            ?: if (state == R.string.monitor_disconnected) "0" else unknown)
        memory.update(monitor.memory?.takeIf { available }?.let(::bytes) ?: unknown)
        val waiting = if (active?.tun == true) string(R.string.dashboard_rates_unavailable) else unknown
        downloadRate.update(frame.rate?.rx?.let(::bytesPerSecond) ?: waiting)
        uploadRate.update(frame.rate?.tx?.let(::bytesPerSecond) ?: waiting)
        download.update(active?.bytes?.rx?.let(::bytes) ?: unknown)
        upload.update(active?.bytes?.tx?.let(::bytes) ?: unknown)
        val listing = frame.connections
        connections.update(when {
            state == R.string.monitor_disconnected -> statusText
            !monitor.available -> unknown
            monitor.connections.isEmpty() -> string(R.string.monitor_no_connections)
            listing.total == 0 -> string(R.string.dashboard_no_matches)
            else -> string(R.string.dashboard_matching, listing.total)
        })
        currentPage = listing.page
        navigation.isVisible = listing.total > 5 || filter.expanded
        expand.update(if (filter.expanded) string(R.string.dashboard_collapse) else string(R.string.dashboard_expand))
        previous.isVisible = filter.expanded && listing.pages > 1
        next.isVisible = previous.isVisible
        previous.isEnabled = listing.page > 0
        next.isEnabled = listing.page + 1 < listing.pages
        page.isVisible = previous.isVisible
        page.update(string(R.string.dashboard_page, listing.page + 1, listing.pages))

        topology.update(if (active != null && active.hops.isNotEmpty()) {
            (listOf(string(R.string.dashboard_device)) + active.hops).joinToString(" → ") +
                if (active.hopCount > active.hops.size) "\n" + string(R.string.dashboard_more_hops, active.hopCount - active.hops.size) else ""
        } else string(if (active != null) R.string.dashboard_no_topology else R.string.monitor_unavailable))
    }

    fun renderRecordedTotals(total: TrafficTotals?) {
        val unknown = string(R.string.monitor_unavailable)
        recordedDownload.update(total?.rx?.let(::bytes) ?: unknown)
        recordedUpload.update(total?.tx?.let(::bytes) ?: unknown)
    }

    private fun updateFilter(transform: (DashboardFilter) -> DashboardFilter) {
        filter = transform(filter)
        onFilter(filter)
    }

    private fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
    private fun bytesPerSecond(value: Long) = string(R.string.dashboard_per_second, bytes(value))
    private fun string(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun dp(value: Int) = (context.resources.displayMetrics.density * value + 0.5f).toInt()
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun pair(parent: LinearLayout) = LinearLayout(context).also {
        it.orientation = LinearLayout.HORIZONTAL
        it.isBaselineAligned = false
        parent.addView(it, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun sectionColumn() = column().apply { setPadding(dp(16), 0, dp(16), 0) }

    private fun heading(parent: LinearLayout) = text(parent, strong = true).apply {
        setPadding(0, dp(12), 0, dp(4))
        androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun section(parent: LinearLayout, label: Int) {
        parent.addView(MaterialDivider(context), LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = dp(12)
        })
        heading(parent).setText(label)
    }

    private fun metric(parent: LinearLayout, label: Int): TextView {
        val content = column().apply { setPaddingRelative(0, dp(4), dp(8), dp(4)) }
        parent.addView(content, LinearLayout.LayoutParams(0, WRAP, 1f))
        text(content, small = true).setText(label)
        return text(content, strong = true).apply { setText(R.string.monitor_unavailable) }
    }

    private fun text(parent: LinearLayout, strong: Boolean = false, small: Boolean = false) =
        TextView(context).apply {
            TextViewCompat.setTextAppearance(this, when {
                strong -> com.google.android.material.R.style.TextAppearance_MaterialComponents_Subtitle1
                small -> com.google.android.material.R.style.TextAppearance_MaterialComponents_Caption
                else -> com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2
            })
            if (small && secondary != null) setTextColor(secondary)
            parent.addView(this, LinearLayout.LayoutParams(MATCH, WRAP))
        }

    private fun chip(group: ChipGroup, label: String, action: () -> Unit) = Chip(context).apply {
        id = View.generateViewId()
        text = label
        group.addView(this)
        setOnClickListener { action() }
    }

    private fun addNetworkFilter() {
        val group = ChipGroup(context).apply { isSingleSelection = true; isSelectionRequired = true }
        header.addView(group, LinearLayout.LayoutParams(MATCH, WRAP))
        for (network in listOf("", "tcp", "udp")) {
            val label = if (network.isEmpty()) string(R.string.dashboard_all) else network.uppercase(java.util.Locale.ROOT)
            chip(group, label) { updateFilter { it.copy(network = network, page = 0) } }.apply {
                isCheckable = true
                isChecked = network.isEmpty()
            }
        }
    }

    private fun TextView.update(value: String) { if (text.toString() != value) text = value }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
