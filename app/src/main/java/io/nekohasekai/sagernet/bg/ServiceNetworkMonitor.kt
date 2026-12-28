package io.nekohasekai.sagernet.bg

import android.net.Network
import android.net.NetworkCapabilities
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.defaultInterfaceSnapshot
import io.nekohasekai.sagernet.utils.networkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One upstream observation per service. The service dispatcher owns the latest
 * Android snapshot. Interface lookup and native handoff run on IO.
 */
internal class ServiceNetworkMonitor(private val service: BaseService.Interface) {
    @Volatile private var latestSnapshot: DefaultNetworkListener.Snapshot? = null
    private val publishMutex = Mutex()

    private data class UpstreamUpdate(val network: Network?, val nativePayload: String?)

    suspend fun start(owner: ProxyInstance) {
        if (!isCurrent(owner)) return
        latestSnapshot = null
        SagerNet.underlyingNetwork = null
        DefaultNetworkListener.start(this) { snapshot ->
            // Dispatch even when the platform delivers the callback on Main.
            service.data.scope.launch(Dispatchers.Main) {
                if (!isCurrent(owner)) return@launch
                latestSnapshot = snapshot
                publish(owner)
            }
        }
    }

    suspend fun stop() = DefaultNetworkListener.stop(this)

    // The Android network token needs physical capabilities, while the core
    // also needs a valid link name and index. Prepare both from the same event.
    suspend fun publish(owner: ProxyInstance) = publishMutex.withLock {
        if (!isCurrent(owner)) return@withLock
        val snapshot = latestSnapshot
        fun hasSameOwnerAndSnapshot() = latestSnapshot === snapshot && isCurrent(owner)

        try {
            val update = withContext(Dispatchers.IO) {
                prepareUpdate(snapshot)
            } ?: return@withLock
            if (!hasSameOwnerAndSnapshot()) return@withLock

            val network = update.network
            if (network != SagerNet.underlyingNetwork) {
                SagerNet.underlyingNetwork = network
                if (DataStore.vpnService === service) {
                    (service as? VpnService)?.updateUnderlyingNetwork()
                }
            }

            val payload = update.nativePayload
            if (payload != null && owner.isInitialized()) {
                withContext(Dispatchers.IO) {
                    if (hasSameOwnerAndSnapshot()) {
                        owner.box.updateDefaultInterface(payload, DataStore.networkChangeResetConnections)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logs.w("Could not update the core's Android default interface: " + error.javaClass.simpleName)
        }
    }

    private fun prepareUpdate(snapshot: DefaultNetworkListener.Snapshot?): UpstreamUpdate? {
        if (snapshot == null) return UpstreamUpdate(null, "")
        val capabilities = networkCapabilities(snapshot) ?: return null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            // A different VPN token must never replace the last physical network.
            return if (snapshot.network == SagerNet.underlyingNetwork) UpstreamUpdate(null, "") else null
        }
        return UpstreamUpdate(snapshot.network, defaultInterfaceSnapshot(snapshot, capabilities))
    }

    private fun isCurrent(owner: ProxyInstance): Boolean =
        DataStore.baseService === service && service.data.state.started && service.data.proxy === owner
}
