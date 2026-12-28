package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import libcore.Libcore
import moe.matsuri.nb4a.proxy.config.ConfigBean

internal fun buildWholeConfig(
    proxy: ProxyEntity,
    source: AbstractBean,
    forTest: Boolean,
    forVpn: Boolean,
    activateClashApi: ((String, String) -> Unit)?,
    running: Boolean,
): ConfigBuildResult? {
    val jsonState = NodeJson.state(source)

    fun parseCompleteConfig(text: String, legacy: Boolean = false): com.google.gson.JsonObject {
        val root = NodeJson.parse(Libcore.migrateConfig(text))
        if (running) requireAndroidJsonVpn(root, forVpn, legacy)
        return root
    }

    if (jsonState.mode == NodeJson.FULL) {
        val root = parseCompleteConfig(jsonState.full)
        NodeJson.validateReferences(root)
        val effective = if (forTest) NodeJson.testConfig(root) else root
        val target = NodeJson.runtimeTag(root)
        return ConfigBuildResult(
            migrateAndSecureConfig(effective.toString(), activateClashApi),
            emptyList(), proxy.id, mapOf(target to listOf(proxy)), mapOf(proxy.id to target), -1L,
            mapOf(proxy.id to jsonState),
        )
    }

    if (proxy.type != TYPE_CONFIG || jsonState.mode == NodeJson.OUTBOUND) return null
    val bean = source as ConfigBean
    if (bean.type != 0) return null
    val root = parseCompleteConfig(bean.config, legacy = true)
    return ConfigBuildResult(
        migrateAndSecureConfig(root.toString(), activateClashApi),
        emptyList(), proxy.id, mapOf(TAG_PROXY to listOf(proxy)), mapOf(proxy.id to TAG_PROXY), -1L,
    )
}

internal fun migrateAndSecureConfig(text: String, activateClashApi: ((String, String) -> Unit)?) =
    Libcore.migrateConfig(secureClashApiConfig(text, activateClashApi))
