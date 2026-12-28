package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.snell.SnellBean
import moe.matsuri.nb4a.SingBoxOptions.CustomSingBoxOption
import moe.matsuri.nb4a.SingBoxOptions.SingBoxOption

internal fun applyProfileDialOptions(
    outbound: SingBoxOption,
    bean: AbstractBean,
    external: Boolean,
    strategy: String,
    forTest: Boolean,
    chained: Boolean,
) {
    if (bean is SnellBean) {
        // Native Snell JSON can specify a complete resolver or delegate resolution to a
        // detour. Only add a default for a standalone dial without either setting.
        ProtocolOptions.applyTo(outbound, bean, external)
        val dial = outbound._hack_config_map
        if (!chained && dial["domain_resolver"] == null && (dial["detour"] as? String).isNullOrEmpty()) {
            configureOutboundResolver(outbound, strategy, forTest)
        }
        return
    }
    configureOutboundResolver(outbound, strategy, forTest)
    ProtocolOptions.applyTo(outbound, bean, external)
}

private fun configureOutboundResolver(outbound: SingBoxOption, strategy: String, forTest: Boolean) {
    if (outbound is CustomSingBoxOption && outbound.basicMap.containsKey("domain_resolver")) return
    outbound._hack_config_map["domain_resolver"] = mapOf(
        "server" to "dns-direct",
        "strategy" to if (forTest || strategy.isBlank()) "as_is" else strategy,
    )
}

internal fun setChainDetour(outbound: SingBoxOption, tag: String, bean: AbstractBean) {
    outbound._hack_config_map["detour"] = tag
    // Preserve the previous chain behavior: later dialers receive the domain.
    // Explicit user resolver options in custom JSON still take precedence.
    if (bean !is SnellBean) outbound._hack_config_map.remove("domain_resolver")
}
