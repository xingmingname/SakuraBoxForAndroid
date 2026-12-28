package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.config.chain.OutboundChainBuilder
import io.nekohasekai.sagernet.config.inbound.buildGeneratedInbounds
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import moe.matsuri.nb4a.SingBoxOptionsUtil
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    val jsonSources: Map<Long, NodeJson.State> = emptyMap(),
    val dashboardRoutes: Map<String, DashboardRoute> = emptyMap(),
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
    data class DashboardRoute(val name: String, val protocol: String, val hops: List<String>, val hopCount: Int)
}

fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false, forPreview: Boolean = false
): ConfigBuildResult {
    val running = !forTest && !forExport && !forPreview
    val activateClashApi = if (running) DataStore::activateClashApi else null
    val vpn = DataStore.serviceMode == Key.MODE_VPN
    val source = proxy.requireBean()
    buildWholeConfig(proxy, source, forTest, vpn, activateClashApi, running)?.let { return it }

    val group = SagerDatabase.groupDao.getById(proxy.groupId)
    val selectorGroupId = group?.takeIf { !forTest && !forExport && it.isSelector }?.id
    val savedRules = if (forTest) emptyList() else SagerDatabase.rulesDao.enabledRules()
    val ruleTargetIds = savedRules.mapNotNull { rule ->
        rule.outbound.takeIf { it > 0 && it != proxy.id }
    }.toHashSet()
    val ruleTargets = if (forTest) emptyList() else SagerDatabase.proxyDao.getEntities(ruleTargetIds.toList())
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode
    val fakeIp = DataStore.enableFakeDns && !forTest
    val defaultStrategy = generatedAddressStrategy(ipv6Mode)
    val dnsConfig = GeneratedDnsConfig(
        directPreference = DataStore.directDns,
        remotePreference = DataStore.remoteDns,
        directStrategy = SingBoxOptionsUtil.domainStrategy("dns-direct").ifEmpty { defaultStrategy },
        remoteStrategy = SingBoxOptionsUtil.domainStrategy("dns-remote").ifEmpty { defaultStrategy },
        fakeIpStrategy = if (fakeIp) fakeDnsStrategy(ipv6Mode == IPv6Mode.ONLY) else null,
        forTest = forTest,
    )

    val config = MyOptions().apply {
        experimental = buildGeneratedExperimentalOptions(!forTest && DataStore.enableClashAPI)
        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }
        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
        }
        endpoints = mutableListOf()
        inbounds = if (forTest) mutableListOf() else buildGeneratedInbounds(
            vpn = vpn,
            tunImplementation = DataStore.tunImplementation,
            mtu = DataStore.mtu,
            bindAddress = if (DataStore.allowAccess) "0.0.0.0" else LOCALHOST,
            mixedPort = DataStore.mixedPort,
            domainStrategy = if (DataStore.resolveDestination) defaultStrategy ?: "prefer_ipv4" else "",
            sniffTraffic = DataStore.trafficSniffing > 0,
            overrideDestination = DataStore.trafficSniffing == 2,
            ipv6Mode = ipv6Mode,
        ).toMutableList()
        outbounds = mutableListOf()
        route = RouteOptions().apply {
            auto_detect_interface = true
            rules = mutableListOf()
            rule_set = mutableListOf()
            _hack_config_map["default_domain_resolver"] = mapOf(
                "server" to "dns-direct",
                "strategy" to if (forTest) "as_is" else (dnsConfig.directStrategy ?: "as_is"),
            )
        }
    }
    val chainProfiles = ChainProfileResolver()
    val chainBuilder = OutboundChainBuilder(
        config = config,
        primaryProfile = proxy,
        buildSelector = selectorGroupId != null,
        forTest = forTest,
        collectDashboardRoutes = running,
        directDnsDomains = dnsConfig.bootstrapDomains,
        resolveProfiles = chainProfiles::resolve,
        serverDomainStrategy = { SingBoxOptionsUtil.domainStrategy("server") },
    )

    val outboundTags = HashMap<Long, String>()
    config.buildPrimaryOutbounds(proxy, selectorGroupId, chainBuilder, outboundTags)
    for (profile in ruleTargets) {
        // A rule targeting a selector member must reuse its existing chain.
        outboundTags.getOrPut(profile.id) { chainBuilder.build(profile.id, profile) }
    }
    val dnsRules = mutableListOf<DNSRule_DefaultOptions>()
    appendUserRoutingRules(
        config.route, savedRules, proxy.id, outboundTags, vpn, dnsRules,
        dnsConfig.directStrategy, dnsConfig.remoteStrategy, dnsConfig.fakeIpStrategy,
    )
    for (tag in listOf(TAG_DIRECT, TAG_BYPASS)) config.outbounds.add(Outbound().apply {
        this.tag = tag
        type = "direct"
    })

    dnsConfig.addBootstrapServers(chainBuilder.bypassDNSBeans)
    dnsConfig.appendTo(config.dns, dnsRules, DataStore.enableDnsRouting)
    if (!forTest) {
        appendBuiltInTrafficRules(config.route, DataStore.bypassLanInCore)
        config._hack_custom_config = DataStore.globalCustomConfig
    }

    val configMap = config.asMap()
    Util.mergeJSON(configMap, NodeJson.legacyFull(source))
    NodeJson.restoreOutbounds(configMap, chainBuilder.jsonOutbounds.mapValues { it.value.asMap() })
    finalizeGeneratedConfig(configMap, persistFakeIp = vpn && fakeIp && running)
    return ConfigBuildResult(
        migrateAndSecureConfig(gson.toJson(configMap), activateClashApi),
        chainBuilder.externalIndex,
        proxy.id,
        chainBuilder.trafficMap,
        outboundTags,
        selectorGroupId ?: -1L,
        buildMap {
            for (chain in chainBuilder.trafficMap.values) {
                for (profile in chain) put(profile.id, NodeJson.state(profile.requireBean()))
            }
        },
        chainBuilder.dashboardRoutes,
    )
}
