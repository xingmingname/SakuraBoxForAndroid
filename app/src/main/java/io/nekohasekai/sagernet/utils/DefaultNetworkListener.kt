package io.nekohasekai.sagernet.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.runBlocking

object DefaultNetworkListener {
    data class Snapshot(
        val network: Network,
        val linkProperties: LinkProperties? = null,
        val capabilities: NetworkCapabilities? = null,
    )

    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Snapshot?) -> Unit) : NetworkMessage()
        class Stop(val key: Any) : NetworkMessage()

        class Put(val callback: Callback, val network: Network) : NetworkMessage()
        class Update(
            val callback: Callback,
            val network: Network,
            val linkProperties: LinkProperties? = null,
            val capabilities: NetworkCapabilities? = null,
        ) : NetworkMessage()
        class Lost(val callback: Callback, val network: Network) : NetworkMessage()
    }

    private val networkActor = GlobalScope.actor<NetworkMessage>(Dispatchers.Unconfined) {
        val listeners = mutableMapOf<Any, (Snapshot?) -> Unit>()
        var current: Snapshot? = null
        for (message in channel) when (message) {
            is NetworkMessage.Start -> {
                if (listeners.isEmpty()) register()
                listeners[message.key] = message.listener
                message.listener(current)
            }
            is NetworkMessage.Stop -> if (listeners.isNotEmpty() && // was not empty
                listeners.remove(message.key) != null && listeners.isEmpty()
            ) {
                current = null
                unregister()
            }

            is NetworkMessage.Put -> if (message.callback === registeredCallback && listeners.isNotEmpty()) {
                if (current?.network != message.network) {
                    current = Snapshot(message.network)
                    listeners.values.forEach { it(current) }
                }
            }
            is NetworkMessage.Update -> {
                val old = current
                if (message.callback === registeredCallback && old?.network == message.network) {
                    current = old.copy(
                        linkProperties = message.linkProperties ?: old.linkProperties,
                        capabilities = message.capabilities ?: old.capabilities,
                    )
                    listeners.values.forEach { it(current) }
                }
            }
            is NetworkMessage.Lost -> if (message.callback === registeredCallback && current?.network == message.network) {
                current = null
                listeners.values.forEach { it(null) }
            }
        }
    }

    suspend fun start(key: Any, listener: (Snapshot?) -> Unit) =
        networkActor.send(NetworkMessage.Start(key, listener))

    suspend fun stop(key: Any) = networkActor.send(NetworkMessage.Stop(key))

    // NB: this runs in ConnectivityThread, and this behavior cannot be changed until API 26
    private class Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) =
            runBlocking { networkActor.send(NetworkMessage.Put(this@Callback, network)) }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
            runBlocking { networkActor.send(NetworkMessage.Update(this@Callback, network, capabilities = networkCapabilities)) }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            runBlocking { networkActor.send(NetworkMessage.Update(this@Callback, network, linkProperties = linkProperties)) }

        override fun onLost(network: Network) =
            runBlocking { networkActor.send(NetworkMessage.Lost(this@Callback, network)) }
    }

    // Only the actor reads or replaces this callback. Android can still
    // deliver an event from a registration that has already been closed.
    private var registeredCallback: Callback? = null
    private val registration = NetworkCallbackRegistration(::registerCallback, ::unregisterCallback) { Logs.w(it) }
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) {  // workarounds for OEM bugs
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() = registration.start()

    private fun registerCallback() {
        val callback = Callback()
        when (Build.VERSION.SDK_INT) {
            in 31..Int.MAX_VALUE -> @TargetApi(31) {
                SagerNet.connectivity.registerBestMatchingNetworkCallback(
                    request, callback, mainHandler
                )
            }
            in 28 until 31 -> @TargetApi(28) {  // we want REQUEST here instead of LISTEN
                SagerNet.connectivity.requestNetwork(request, callback, mainHandler)
            }
            in 26 until 28 -> @TargetApi(26) {
                SagerNet.connectivity.registerDefaultNetworkCallback(callback, mainHandler)
            }
            in 24 until 26 -> @TargetApi(24) {
                SagerNet.connectivity.registerDefaultNetworkCallback(callback)
            }
            else -> {
                SagerNet.connectivity.requestNetwork(request, callback)
                // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
            }
        }
        registeredCallback = callback
    }

    private fun unregisterCallback() {
        val callback = registeredCallback ?: return
        try {
            SagerNet.connectivity.unregisterNetworkCallback(callback)
        } catch (error: IllegalArgumentException) {
            registeredCallback = null
            throw error
        }
        registeredCallback = null
    }

    private fun unregister() = registration.stop()
}
