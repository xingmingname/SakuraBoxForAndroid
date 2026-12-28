package io.nekohasekai.sagernet.widget

import android.annotation.SuppressLint
import android.content.Context
import android.text.format.Formatter
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomappbar.BottomAppBar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class StatsBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = R.attr.bottomAppBarStyle,
) : BottomAppBar(context, attrs, defStyleAttr) {
    private lateinit var statusText: TextView
    private lateinit var txText: TextView
    private lateinit var rxText: TextView
    private lateinit var behavior: YourBehavior

    private var testJob: Job? = null
    private var allowedOnPage = true
    private var connected = false
    private var visibilityPendingLayout = false

    override fun getBehavior(): YourBehavior {
        if (!this::behavior.isInitialized) behavior = YourBehavior()
        return behavior
    }

    class YourBehavior : Behavior() {

        override fun onNestedScroll(
            coordinatorLayout: CoordinatorLayout, child: BottomAppBar, target: View,
            dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int, dyUnconsumed: Int,
            type: Int, consumed: IntArray,
        ) {
            if (!child.hideOnScroll) return
            super.onNestedScroll(
                coordinatorLayout,
                child,
                target,
                dxConsumed,
                dyConsumed + dyUnconsumed,
                dxUnconsumed,
                0,
                type,
                consumed
            )
        }

    }


    override fun setOnClickListener(l: OnClickListener?) {
        statusText = findViewById(R.id.status)
        txText = findViewById(R.id.tx)
        rxText = findViewById(R.id.rx)
        super.setOnClickListener(l)
    }

    private fun setStatus(text: CharSequence) {
        statusText.text = text
        TooltipCompat.setTooltipText(this, text)
    }

    fun setAllowedOnPage(allowed: Boolean) {
        allowedOnPage = allowed
        if (!allowed) cancelConnectionTest()
        refreshVisibility(animate = false)
    }

    private fun refreshVisibility(animate: Boolean) {
        val show = allowedOnPage && connected
        hideOnScroll = show
        if (!isLaidOut) {
            // The scroll behavior measures the hide offset during its first layout.
            if (!visibilityPendingLayout) {
                visibilityPendingLayout = true
                doOnPreDraw {
                    visibilityPendingLayout = false
                    refreshVisibility(animate = false)
                }
            }
            return
        }
        if (show) performShow(animate) else performHide(animate)
    }

    fun changeState(state: BaseService.State) {
        connected = state.connected
        refreshVisibility(animate = true)
        if (connected) {
            setStatus(context.getText(R.string.vpn_connected))
        } else {
            cancelConnectionTest()
            updateSpeed(0, 0)
            setStatus(
                context.getText(
                    when (state) {
                        BaseService.State.Connecting -> R.string.connecting
                        BaseService.State.Stopping -> R.string.stopping
                        else -> R.string.not_connected
                    }
                )
            )
        }
    }

    @SuppressLint("SetTextI18n")
    fun updateSpeed(txRate: Long, rxRate: Long) {
        txText.text = "▲  ${
            context.getString(
                R.string.speed, Formatter.formatFileSize(context, txRate)
            )
        }"
        rxText.text = "▼  ${
            context.getString(
                R.string.speed, Formatter.formatFileSize(context, rxRate)
            )
        }"
    }

    fun cancelConnectionTest() {
        val job = testJob ?: return
        testJob = null
        job.cancel()
        isEnabled = true
        if (connected) setStatus(context.getText(R.string.vpn_connected))
    }

    override fun onDetachedFromWindow() {
        cancelConnectionTest()
        super.onDetachedFromWindow()
    }

    fun testConnection() {
        if (!connected || !allowedOnPage || testJob != null) return
        val activity = context as MainActivity
        isEnabled = false
        setStatus(app.getText(R.string.connection_test_testing))
        val request = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val elapsed = activity.urlTest()
                setStatus(app.getString(
                    if (DataStore.connectionTestURL.startsWith("https://")) R.string.connection_test_available
                    else R.string.connection_test_available_http,
                    elapsed,
                ))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (connected) setStatus(context.getText(R.string.vpn_connected))
                activity.snackbar(app.getString(R.string.connection_test_error, error.readableMessage)).show()
            } finally {
                if (testJob === coroutineContext[Job]) {
                    testJob = null
                    isEnabled = true
                }
            }
        }
        testJob = request
        request.start()
    }
}
