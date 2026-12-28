package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.ktx.isIpAddress
import moe.matsuri.nb4a.SingBoxOptions.DNSOptions
import moe.matsuri.nb4a.SingBoxOptions.DNSRule_DefaultOptions
import moe.matsuri.nb4a.SingBoxOptions.DNSServerOptions
import moe.matsuri.nb4a.checkEmpty
import moe.matsuri.nb4a.makeSingBoxRule
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.JavaUtil.gson

internal const val GENERATED_FAKE_IP_V4_RANGE = "198.18.0.0/15"
internal const val GENERATED_FAKE_IP_V6_RANGE = "fc00::/18"
internal const val GENERATED_DNS_FINAL_POLICY = "_neko_final_dns_policy"

internal fun generatedAddressStrategy(ipv6Mode: Int): String? = when (ipv6Mode) {
    IPv6Mode.DISABLE -> "ipv4_only"
    IPv6Mode.ENABLE -> "prefer_ipv4"
    IPv6Mode.PREFER -> "prefer_ipv6"
    IPv6Mode.ONLY -> "ipv6_only"
    else -> null
}

internal class GeneratedDnsConfig(
    directPreference: String,
    remotePreference: String,
    val directStrategy: String?,
    val remoteStrategy: String?,
    val fakeIpStrategy: String?,
    private val forTest: Boolean,
) {
    private val directAddresses = parsePreference(directPreference)
    private val remoteAddresses = parsePreference(remotePreference)
    val bootstrapDomains = mutableListOf<String>()

    fun addBootstrapServers(firstHopBeans: Iterable<AbstractBean>) {
        for (bean in firstHopBeans) {
            val address = if (bean is ConfigBean) {
                gson.fromJson(bean.config, mutableMapOf<String, Any>().javaClass)["server"]?.toString()
                    ?: bean.serverAddress
            } else {
                bean.serverAddress
            }
            if (!address.isIpAddress()) bootstrapDomains.add("full:$address")
        }

        for (remoteAddress in remoteAddresses) {
            val host = runCatching { parseDnsServerAddress(remoteAddress).server }.getOrNull()
            if (host != null && !host.isIpAddress()) bootstrapDomains.add("full:$host")
        }
    }

    fun appendTo(options: DNSOptions, userRules: List<DNSRule_DefaultOptions>, useUserRules: Boolean) {
        options.servers.addAll(buildDnsServers(
            directAddresses.firstOrNull() ?: error("No direct DNS, check your settings!"),
            if (forTest) null else remoteAddresses.firstOrNull() ?: error("No remote DNS, check your settings!"),
            TAG_PROXY,
        ))
        options.final_ = if (forTest) "dns-direct" else "dns-remote"
        val finalStrategy = if (forTest) directStrategy else remoteStrategy
        options.strategy = dnsLookupPreference(finalStrategy)
        // The generated only-mode guards are expanded after user overrides have been merged.
        options._hack_config_map[GENERATED_DNS_FINAL_POLICY] = finalStrategy

        if (forTest) {
            options.rules = listOf()
            return
        }
        if (useUserRules) options.rules.addAll(userRules.filterNot { it.checkEmpty() })
        if (fakeIpStrategy != null) {
            options.servers.add(DNSServerOptions().apply {
                type = "fakeip"
                tag = "dns-fake"
                inet4_range = GENERATED_FAKE_IP_V4_RANGE
                inet6_range = GENERATED_FAKE_IP_V6_RANGE
            })
            options.rules.add(DNSRule_DefaultOptions().apply {
                inbound = listOf("tun-in")
                routeDnsRule(this, "dns-fake", fakeIpStrategy)
                disable_cache = true
            })
        }
        if (bootstrapDomains.isNotEmpty()) {
            options.rules.add(0, DNSRule_DefaultOptions().apply {
                makeSingBoxRule(bootstrapDomains.toHashSet().toList())
                routeDnsRule(this, "dns-direct", directStrategy)
            })
        }
    }

    private fun parsePreference(value: String) = value.lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .toList()
}
