package io.nekohasekai.sagernet.config.chain

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.DashboardRoute
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.IndexEntity
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.NodeJson
import io.nekohasekai.sagernet.fmt.TAG_BLOCK
import io.nekohasekai.sagernet.fmt.TAG_BYPASS
import io.nekohasekai.sagernet.fmt.TAG_DIRECT
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.fmt.buildNativeProfileOptions
import io.nekohasekai.sagernet.fmt.applyProfileDialOptions
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.setChainDetour
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.mkPort
import moe.matsuri.nb4a.SingBoxOptions.CustomSingBoxOption
import moe.matsuri.nb4a.SingBoxOptions.Inbound_DirectOptions
import moe.matsuri.nb4a.SingBoxOptions.MyOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_SocksOptions
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions
import moe.matsuri.nb4a.SingBoxOptions.SingBoxOption
import moe.matsuri.nb4a.SingBoxOptions.WireGuardEndpointOptions
import moe.matsuri.nb4a.plugin.Plugins

/** Assembles the outbounds, plugin mapping and profile metadata for one config build. */
internal class OutboundChainBuilder(
    private val config: MyOptions,
    private val primaryProfile: ProxyEntity,
    private val buildSelector: Boolean,
    private val forTest: Boolean,
    private val collectDashboardRoutes: Boolean,
    private val directDnsDomains: MutableList<String>,
    private val resolveProfiles: (ProxyEntity) -> List<ProxyEntity>,
    private val serverDomainStrategy: () -> String,
) {
    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val externalIndex = ArrayList<IndexEntity>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val dashboardRoutes = mutableMapOf<String, DashboardRoute>()
    val jsonOutbounds = mutableMapOf<String, SingBoxOption>()

    private val globalOutbounds = HashMap<Long, String>()
    // Entries are only added, so suffixes already tried for a name never become free.
    private val usedTags = hashSetOf(TAG_PROXY, TAG_DIRECT, TAG_BYPASS, TAG_BLOCK)
    private val nextSuffix = HashMap<String, Int>()

    private fun allocateTag(base: String): String {
        if (usedTags.add(base)) return base
        var suffix = nextSuffix[base] ?: 1
        while (!usedTags.add("$base-$suffix")) suffix++
        nextSuffix[base] = suffix + 1
        return "$base-$suffix"
    }

    fun build(chainId: Long, entity: ProxyEntity): String {
        val profileList = resolveProfiles(entity)
        val chainTrafficSet = HashSet<ProxyEntity>().apply {
            plusAssign(profileList)
            add(entity)
        }

        var currentOutbound: SingBoxOption
        lateinit var pastOutbound: SingBoxOption
        lateinit var pastInboundTag: String
        var pastEntity: ProxyEntity? = null
        val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
        externalIndex.add(IndexEntity(externalChainMap))

        // Tag referenced by the selector or routing rules for this chain.
        var chainTagOut = ""
        val chainTag = "c-$chainId"
        var muxApplied = false

        val defaultServerDomainStrategy = serverDomainStrategy()

        profileList.forEachIndexed { index, proxyEntity ->
            val source = proxyEntity.requireBean()
            val jsonOutbound = source.jsonMode == NodeJson.OUTBOUND
            val bean = if (jsonOutbound) source.clone() else source
            val raw = if (jsonOutbound) NodeJson.parse(bean.customOutboundJson) else null
            if (raw != null) {
                NodeJson.string(raw, "server")?.let { bean.serverAddress = it }
                raw.get("server_port")?.let { bean.serverPort = it.asInt }
            }

            // A shared first hop may already have a selector name or the primary tag.
            // Resolve that actual tag before attaching the previous hop's detour.
            val global = index == profileList.lastIndex
            if (global) bypassDNSBeans += bean
            val existingTag = if (global) globalOutbounds[proxyEntity.id] else null
            val tagOut = existingTag ?: when {
                buildSelector && index == 0 -> allocateTag(bean.displayName())
                chainId == 0L && index == 0 -> TAG_PROXY
                global -> allocateTag("g-${proxyEntity.id}")
                else -> allocateTag("$chainTag-${proxyEntity.id}")
            }

            // chain rules
            if (index > 0) {
                // chain route/proxy rules
                if (pastEntity!!.needExternal()) {
                    config.route.rules.add(Rule_DefaultOptions().apply {
                        inbound = listOf(pastInboundTag)
                        outbound = tagOut
                    })
                } else {
                    setChainDetour(pastOutbound, tagOut, pastEntity!!.requireBean())
                }
            } else {
                // index == 0 means last profile in chain / not chain
                chainTagOut = tagOut
            }

            if (existingTag != null) return@forEachIndexed
            if (global) globalOutbounds[proxyEntity.id] = tagOut

            if (raw != null) {
                currentOutbound = CustomSingBoxOption(NodeJson.outbound(raw, tagOut).toString())
                jsonOutbounds[tagOut] = currentOutbound
            } else if (proxyEntity.needExternal()) {
                val localPort = mkPort()
                externalChainMap[localPort] = proxyEntity
                currentOutbound = Outbound_SocksOptions().apply {
                    type = "socks"
                    server = LOCALHOST
                    server_port = localPort
                }
            } else {
                // internal outbound

                currentOutbound = buildNativeProfileOptions(bean, tagOut)

                // internal mux
                if (!muxApplied) {
                    val muxObj = proxyEntity.singMux()
                    if (muxObj != null && muxObj.enabled) {
                        muxApplied = true
                        currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                    }
                }
            }

            // internal & external
            currentOutbound.apply {
                if (!jsonOutbound) {
                    // udp over tcp
                    try {
                        val sUoT = bean.javaClass.getField("sUoT").get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    // domain_strategy
                    pastEntity?.requireBean()?.apply {
                        // don't loopback
                        if (defaultServerDomainStrategy != "" && !serverAddress.isIpAddress()) {
                            directDnsDomains.add("full:$serverAddress")
                        }
                    }
                    applyProfileDialOptions(
                        this, bean, proxyEntity.needExternal(), defaultServerDomainStrategy,
                        forTest, chained = index != profileList.lastIndex,
                    )
                    _hack_custom_config = NodeJson.legacyOutbound(bean)
                }
                _hack_config_map["tag"] = tagOut
            }

            // External proxy need a dokodemo-door inbound to forward the traffic
            // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
            bean.finalAddress = bean.serverAddress
            bean.finalPort = bean.serverPort
            if (bean.canMapping() && proxyEntity.needExternal()) {
                // With ss protect, don't use mapping
                var needExternal = true
                if (index == profileList.lastIndex) {
                    val pluginId = when (bean) {
                        is HysteriaBean -> if (bean.protocolVersion == 1) "hysteria-plugin" else "hysteria2-plugin"
                        else -> ""
                    }
                    if (Plugins.isUsingMatsuriExe(pluginId)) {
                        needExternal = false
                    } else if (Plugins.getPluginExternal(pluginId) != null) {
                        throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
                    }
                }
                if (needExternal) {
                    val mappingPort = mkPort()
                    bean.finalAddress = LOCALHOST
                    bean.finalPort = mappingPort

                    config.inbounds.add(Inbound_DirectOptions().apply {
                        type = "direct"
                        listen = LOCALHOST
                        listen_port = mappingPort
                        tag = "$chainTag-mapping-${proxyEntity.id}"

                        override_address = bean.serverAddress
                        override_port = bean.serverPort

                        pastInboundTag = tag

                        // no chain rule and not outbound, so need to set to direct
                        if (index == profileList.lastIndex) {
                            config.route.rules.add(Rule_DefaultOptions().apply {
                                inbound = listOf(tag)
                                outbound = TAG_DIRECT
                            })
                        }
                    })
                }
            }

            if (currentOutbound is WireGuardEndpointOptions || raw != null && NodeJson.string(raw, "type") == "wireguard") {
                config.endpoints.add(currentOutbound)
            } else {
                config.outbounds.add(currentOutbound)
            }
            pastOutbound = currentOutbound
            pastEntity = proxyEntity
        }

        trafficMap[chainTagOut] = chainTrafficSet.toList()
        if (collectDashboardRoutes) {
            val knownPath = NodeJson.legacyFull(primaryProfile.requireBean()).isBlank() && profileList.all {
                val bean = it.requireBean()
                bean.jsonMode != NodeJson.OUTBOUND && NodeJson.legacyOutbound(bean).isBlank()
            }
            val hops = if (knownPath) profileList.asReversed().take(32).map {
                "${it.displayName().take(120)} · ${runCatching { it.displayType() }.getOrDefault("")}"
            } else emptyList()
            dashboardRoutes[chainTagOut] = DashboardRoute(
                entity.displayName().orEmpty().take(120), runCatching { entity.displayType() }.getOrDefault(""), hops,
                if (knownPath) profileList.size else 0,
            )
        }
        return chainTagOut
    }
}
