package io.nekohasekai.sagernet.fmt

import moe.matsuri.nb4a.SingBoxOptions.RouteOptions
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions

/** Keep DNS interception ahead of user rules, with local traffic restrictions at the end. */
internal fun appendBuiltInTrafficRules(route: RouteOptions, bypassLan: Boolean) {
    route.rules.add(0, Rule_DefaultOptions().apply {
        protocol = listOf("dns")
        action = "hijack-dns"
    })
    route.rules.add(0, Rule_DefaultOptions().apply {
        port = listOf(53)
        action = "hijack-dns"
    })
    if (bypassLan) {
        route.rules.add(Rule_DefaultOptions().apply {
            outbound = TAG_BYPASS
            ip_is_private = true
        })
    }
    route.rules.add(Rule_DefaultOptions().apply {
        ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
        source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
        action = "reject"
    })
}
