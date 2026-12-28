package io.nekohasekai.sagernet.fmt

/** DNS action preferences used to override inbound resolution preferences.
 * Represent that ordering with first-match, non-overlapping route.resolve
 * actions. Keep server unset so modern/custom DNS rules still select transport.
 */
internal fun resolveGeneratedInbounds(
    config: MutableMap<String, Any?>,
    dnsRules: List<*>,
    fakeIpServerTags: Set<String>,
) {
    val incoming = config["inbounds"] as? List<*> ?: return
    val prefix = mutableListOf<Map<String, Any?>>()
    val known = setOf("", "as_is", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
    val actionKeys = setOf("action", "server", "disable_cache", "rewrite_ttl", "timeout", "client_subnet",
        "remove_client_subnet", "disable_optimistic_cache", "speculative", "race", GENERATED_DNS_RULE_POLICY, "rcode", "answer", "ns", "extra")
    val routeKeys = setOf("inbound", "domain", "domain_suffix", "domain_keyword", "domain_regex", "user_id",
        "rule_set", "invert", "process_name", "process_path", "package_name", "source_ip_cidr", "source_port", "source_port_range")
    config["inbounds"] = incoming.mapIndexed { index, item ->
        @Suppress("UNCHECKED_CAST")
        val inbound = (item as? Map<String, Any?>)?.toMutableMap() ?: return@mapIndexed item
        val strategy = inbound["domain_strategy"] as? String ?: return@mapIndexed inbound
        if (strategy !in known) return@mapIndexed inbound // strict native diagnostic
        inbound.remove("domain_strategy")
        if (strategy == "" || strategy == "as_is") return@mapIndexed inbound
        val tag = (inbound["tag"] as? String)?.takeIf { it.isNotEmpty() } ?: index.toString()
        val previous = mutableListOf<Map<String, Any?>>()
        var terminal = false
        fun resolve(condition: Map<String, Any?>, preference: String) {
            val clauses = mutableListOf<Map<String, Any?>>(mapOf("inbound" to listOf(tag)))
            if (condition.isNotEmpty()) clauses += condition
            if (previous.isNotEmpty()) clauses += mapOf("type" to "logical", "mode" to "or", "rules" to previous.toList(), "invert" to true)
            prefix += mapOf("type" to "logical", "mode" to "and", "rules" to clauses,
                "action" to "resolve", "strategy" to preference)
        }
        for (value in dnsRules) {
            if (terminal) break
            @Suppress("UNCHECKED_CAST")
            val rule = value as? Map<String, Any?> ?: continue
            if (rule["server"] in fakeIpServerTags) continue // internal resolution must not use FakeIP
            val action = rule["action"] as? String
            if (action != null && action != "route") continue
            val condition = rule.filterKeys { it !in actionKeys }
            if (condition.keys.any { it !in routeKeys }) continue
            val policy = (rule[GENERATED_DNS_RULE_POLICY] as? String)?.takeIf { it.isNotEmpty() && it != "as_is" } ?: strategy
            resolve(condition, policy)
            if (condition.isEmpty()) terminal = true else previous += condition
        }
        if (!terminal) resolve(emptyMap(), strategy)
        inbound
    }
    if (prefix.isNotEmpty()) {
        @Suppress("UNCHECKED_CAST")
        val route = (config["route"] as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf()
        route["rules"] = prefix + (route["rules"] as? List<*> ?: emptyList<Any>())
        config["route"] = route
    }
}
