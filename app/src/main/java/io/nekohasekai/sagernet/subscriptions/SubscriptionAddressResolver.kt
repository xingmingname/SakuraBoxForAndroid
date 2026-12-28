package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.ProtocolOptions
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.sudoku.SudokuBean
import io.nekohasekai.sagernet.fmt.sudoku.SudokuOptions
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.isIpAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import java.net.Inet4Address
import java.net.InetAddress

// Share the five-worker budget across subscriptions. Check cancellation before consuming
// system DNS results because some platform lookups cannot be interrupted.
@OptIn(ExperimentalCoroutinesApi::class)
private val subscriptionLookupDispatcher = Dispatchers.IO.limitedParallelism(5)

internal suspend fun resolveSubscriptionAddresses(
    profiles: List<AbstractBean>,
    onLookupFinished: suspend () -> Unit,
) = coroutineScope {
    val ipv6First = DataStore.ipv6Mode >= IPv6Mode.PREFER
    for (profile in profiles) {
        ensureActive()
        // Naive does not support preserving SNI after replacing the hostname.
        if (profile is NaiveBean || profile.serverAddress.isIpAddress()) continue
        launch(subscriptionLookupDispatcher) {
            val host = profile.serverAddress
            try {
                val network = SagerNet.underlyingNetwork
                val addresses = if (network != null && DataStore.enableFakeDns &&
                    DataStore.serviceState.started && DataStore.serviceMode == Key.MODE_VPN
                ) {
                    network.getAllByName(host).filterNotNull()
                } else {
                    InetAddress.getAllByName(host).filterNotNull()
                }
                ensureActive()
                if (addresses.isEmpty()) error("empty response")
                rewriteAddress(profile, addresses, ipv6First)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logs.d("Subscription address lookup failed (${error.javaClass.simpleName})")
            }
            ensureActive()
            onLookupFinished()
        }
    }
}

private fun rewriteAddress(
    bean: AbstractBean, addresses: List<InetAddress>, ipv6First: Boolean
) {
    val address = addresses.sortedBy { (it is Inet4Address) xor ipv6First }[0].hostAddress

    with(bean) {
        when (this) {
            is SudokuBean -> SudokuOptions.retainHostBeforeAddressRewrite(this)
            is HttpBean -> {
                if (isTLS() && sni.isBlank()) sni = bean.serverAddress
            }
            is StandardV2RayBean -> {
                when (security) {
                    "tls" -> if (sni.isBlank()) sni = bean.serverAddress
                }
            }
            is TrojanBean -> {
                if (sni.isBlank()) sni = bean.serverAddress
            }
            is TrojanGoBean -> {
                if (sni.isBlank()) sni = bean.serverAddress
            }
            is HysteriaBean -> {
                if (sni.isBlank()) sni = bean.serverAddress
            }
            is AnyTLSBean -> preserveResolvedSni(this, sni) { sni = it }
            is TuicBean -> preserveResolvedSni(this, sni) { sni = it }
        }

        bean.serverAddress = address
    }
}

private fun preserveResolvedSni(bean: AbstractBean, sni: String, setSni: (String) -> Unit) {
    if (bean.serverAddress.isIpAddress()) return
    try {
        val stored = ProtocolOptions.parse(bean.protocolOptionsJson)
        val tls = ProtocolOptions.effectiveOptions(bean, stored).getAsJsonObject("tls")
        if ((tls?.get("server_name")?.asString ?: sni).isNotBlank()) return
        if (stored.getAsJsonObject("tls")?.has("server_name") == true) {
            stored.getAsJsonObject("tls").addProperty("server_name", bean.serverAddress)
            bean.protocolOptionsJson = stored.toString()
        } else setSni(bean.serverAddress)
    } catch (_: Exception) {
        throw IllegalArgumentException("Cannot preserve SNI: invalid TLS advanced options")
    }
}
