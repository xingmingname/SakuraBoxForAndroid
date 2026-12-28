package io.nekohasekai.sagernet.utils

import android.net.NetworkCapabilities
import android.os.Build
import io.nekohasekai.sagernet.SagerNet
import org.json.JSONArray
import org.json.JSONObject
import java.net.NetworkInterface
import java.net.SocketException

internal fun networkCapabilities(snapshot: DefaultNetworkListener.Snapshot): NetworkCapabilities? =
    snapshot.capabilities ?: if (Build.VERSION.SDK_INT < 26) {
        SagerNet.connectivity.getNetworkCapabilities(snapshot.network)
    } else null

// An empty snapshot reports an actual loss. Null means Android has not supplied
// enough metadata for the core yet; retain its previous interface snapshot.
internal fun defaultInterfaceSnapshot(
    snapshot: DefaultNetworkListener.Snapshot?,
    capabilities: NetworkCapabilities? = snapshot?.let(::networkCapabilities),
): String? {
    if (snapshot == null) return ""
    val network = snapshot.network
    val connectivity = SagerNet.connectivity
    val link = snapshot.linkProperties
        ?: if (Build.VERSION.SDK_INT < 26) connectivity.getLinkProperties(network) else null
    link ?: return null
    val name = link.interfaceName ?: return null
    capabilities ?: return null
    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
    val netInterface = try {
        NetworkInterface.getByName(name)
    } catch (_: SocketException) {
        null
    } catch (_: SecurityException) {
        null
    } ?: return null
    val index = netInterface.index.takeIf { it > 0 } ?: return null
    val mtu = try {
        netInterface.mtu
    } catch (_: SocketException) {
        0
    }
    val type = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }
    val hardwareAddress = try {
        netInterface.hardwareAddress?.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
    } catch (_: SocketException) {
        null
    } catch (_: SecurityException) {
        null
    }
    return JSONObject()
        .put("network", network.hashCode())
        .put("index", index)
        .put("name", name)
        .put("mtu", mtu)
        .put("type", type)
        .put("metered", !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        .put("hardware_address", hardwareAddress ?: "")
        .put("addresses", JSONArray(link.linkAddresses.map { it.toString() }))
        .put("dns_servers", JSONArray(link.dnsServers.mapNotNull { it.hostAddress }))
        .put("gateways", JSONArray(link.routes.filter { it.isDefaultRoute }.mapNotNull { route ->
            route.gateway?.takeUnless { it.isAnyLocalAddress }?.hostAddress
        }))
        .toString()
}

