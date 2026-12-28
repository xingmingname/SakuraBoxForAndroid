package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.nekohasekai.sagernet.config.chain.OutboundChainBuilder
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import kotlinx.coroutines.CancellationException
import moe.matsuri.nb4a.SingBoxOptions.MyOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_SelectorOptions

internal fun MyOptions.buildPrimaryOutbounds(
    proxy: ProxyEntity,
    groupId: Long?,
    chainBuilder: OutboundChainBuilder,
    tagMap: MutableMap<Long, String>,
) {
    if (groupId != null) {
        val list = SagerDatabase.proxyDao.getByGroup(groupId).map { if (it.id == proxy.id) proxy else it }.toMutableList()
        if (list.none { it.id == proxy.id }) list.add(proxy)
        list.filter { entry ->
            val bean = entry.requireBean()
            when {
                bean.jsonMode == NodeJson.FULL -> false
                entry.id == proxy.id || bean.jsonMode != NodeJson.OUTBOUND -> true
                else -> try {
                    val out = NodeJson.outbound(bean.customOutboundJson, TAG_PROXY)
                    val standalone = JsonObject().apply {
                        add(if (NodeJson.string(out, "type") == "wireguard") "endpoints" else "outbounds",
                            JsonArray().apply { add(out) })
                    }
                    NodeJsonProfile.validateCore(standalone)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalArgumentException) {
                    // A broken inactive JSON node must not stop the selected node.
                    false
                } catch (_: Exception) {
                    // The native bridge raises checked exceptions for invalid configurations.
                    false
                }
            }
        }.forEach {
            tagMap[it.id] = chainBuilder.build(it.id, it)
        }
        outbounds.add(0, Outbound_SelectorOptions().apply {
            type = "selector"
            tag = TAG_PROXY
            route.final_ = TAG_PROXY
            default_ = tagMap[proxy.id]
            outbounds = tagMap.values.toList()
        })
    } else {
        route.final_ = chainBuilder.build(0, proxy)
        tagMap[proxy.id] = route.final_
    }
}
