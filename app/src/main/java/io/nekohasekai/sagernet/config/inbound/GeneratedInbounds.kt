package io.nekohasekai.sagernet.config.inbound

import io.nekohasekai.sagernet.fmt.TAG_MIXED
import moe.matsuri.nb4a.SingBoxOptions.Inbound
import moe.matsuri.nb4a.SingBoxOptions.Inbound_MixedOptions

internal fun buildGeneratedInbounds(
    vpn: Boolean,
    tunImplementation: Int,
    mtu: Int,
    bindAddress: String,
    mixedPort: Int,
    domainStrategy: String,
    sniffTraffic: Boolean,
    overrideDestination: Boolean,
    ipv6Mode: Int,
): List<Inbound> = buildList {
    if (vpn) add(buildTunInbound(tunImplementation, mtu, domainStrategy, sniffTraffic, overrideDestination, ipv6Mode))
    add(Inbound_MixedOptions().apply {
        type = "mixed"
        tag = TAG_MIXED
        listen = bindAddress
        listen_port = mixedPort
        domain_strategy = domainStrategy
        sniff = sniffTraffic
        sniff_override_destination = overrideDestination
    })
}
