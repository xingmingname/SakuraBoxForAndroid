package io.nekohasekai.sagernet.fmt

import moe.matsuri.nb4a.SingBoxOptions.DNSRule_DefaultOptions

// Transient generator policy. Consumed after every JSON override, before JNI/export.
internal const val GENERATED_DNS_RULE_POLICY = "_neko_dns_policy"

internal fun routeDnsRule(rule: DNSRule_DefaultOptions, server: String, strategy: String?) {
    rule.server = server
    rule._hack_config_map[GENERATED_DNS_RULE_POLICY] = strategy ?: "as_is"
}

internal fun fakeDnsStrategy(ipv6Only: Boolean) = if (ipv6Only) "ipv6_only" else "ipv4_only"

internal fun dnsLookupPreference(strategy: String?) = when (strategy) {
    "ipv4_only" -> "prefer_ipv4"
    "ipv6_only" -> "prefer_ipv6"
    else -> strategy
}

/** Final production boundary: expand address-family policy without legacy DNS actions.
 * Preferences order internal lookup results (dns.strategy/domain_resolver.strategy).
 * On-wire A/AAAA have no address ordering; only-mode must answer the other family
 * with empty NOERROR, rather than falling through to another DNS server.
 */
internal fun finalizeGeneratedConfig(
    config: MutableMap<String, Any?>,
    persistFakeIp: Boolean = false,
): MutableMap<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    val dns = config["dns"] as? MutableMap<String, Any?> ?: return config
    val finalPolicy = dns.remove(GENERATED_DNS_FINAL_POLICY)
    val rules = dns["rules"] as? List<*> ?: emptyList<Any>()
    val fakeIpServerTags = (dns["servers"] as? List<*>).orEmpty().mapNotNull { value ->
        val server = value as? Map<*, *> ?: return@mapNotNull null
        (server["tag"] as? String)?.takeIf { server["type"] == "fakeip" }
    }.toSet()
    resolveGeneratedInbounds(config, rules, fakeIpServerTags)
    val expanded = mutableListOf<Map<String, Any?>>()
    rules.forEachIndexed { index, value ->
        @Suppress("UNCHECKED_CAST")
        val rule = (value as? Map<String, Any?>)?.toMutableMap()
            ?: error("dns.rules[$index]: expected object")
        val policy = rule.remove(GENERATED_DNS_RULE_POLICY) as? String
        if (policy != null && (rule["action"] == null || rule["action"] == "route")) {
            require(!rule.containsKey("strategy")) {
                "dns.rules[$index].strategy: replace the legacy action with query_type/ip_version rules"
            }
            require(policy in setOf("as_is", "", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")) {
                "dns.rules[$index]: unsupported address-family policy"
            }
            val excluded = when (policy) { "ipv4_only" -> "AAAA"; "ipv6_only" -> "A"; else -> null }
            if (excluded != null) {
                val conditions = rule.filterKeys { it !in setOf("action", "server", "disable_cache", "rewrite_ttl",
                    "timeout", "client_subnet", "remove_client_subnet", "disable_optimistic_cache", "speculative", "race") }
                val guard = if (conditions.isEmpty()) {
                    mutableMapOf<String, Any?>("query_type" to listOf(excluded))
                } else {
                    mutableMapOf<String, Any?>("type" to "logical", "mode" to "and", "rules" to listOf(conditions, mapOf("query_type" to listOf(excluded))))
                }
                guard["action"] = "predefined"
                guard["rcode"] = "NOERROR"
                expanded += guard
            }
            if (rule["server"] == "dns-fake" && "dns-fake" in fakeIpServerTags && "query_type" !in rule) {
                // FakeIP can answer address records only. Other records must continue
                // through the remaining DNS rules, including the configured remote DNS.
                rule["query_type"] = when (excluded) {
                    "AAAA" -> listOf("A")
                    "A" -> listOf("AAAA")
                    else -> listOf("A", "AAAA")
                }
            }
        }
        expanded += rule
    }
    val denied = when (finalPolicy) { "ipv4_only" -> "AAAA"; "ipv6_only" -> "A"; else -> null }
    if (denied != null) expanded += mapOf("query_type" to listOf(denied), "action" to "predefined", "rcode" to "NOERROR")
    dns["rules"] = expanded
    if (persistFakeIp) addGeneratedFakeIpCache(config, dns)
    return config
}
