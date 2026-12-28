package io.nekohasekai.sagernet.fmt

internal fun addGeneratedFakeIpCache(config: MutableMap<String, Any?>, dns: Map<String, Any?>) {
    val hasGeneratedFakeIp = (dns["servers"] as? List<*>)?.any {
        val server = it as? Map<*, *>
        server?.get("type") == "fakeip" && server["tag"] == "dns-fake" &&
            server["inet4_range"] == GENERATED_FAKE_IP_V4_RANGE &&
            server["inet6_range"] == GENERATED_FAKE_IP_V6_RANGE
    } == true
    if (!hasGeneratedFakeIp) return

    @Suppress("UNCHECKED_CAST")
    val custom = config["experimental"] as? Map<String, Any?>
    if (("experimental" in config && custom == null) || custom?.containsKey("cache_file") == true) return

    // The native cache also restores selector choices and Clash mode across core starts.
    val hasSelector = (config["outbounds"] as? List<*>)?.any { (it as? Map<*, *>)?.get("type") == "selector" } == true
    val hasApi = (config["services"] as? List<*>)?.any { (it as? Map<*, *>)?.get("type") == "api" } == true
    val route = config["route"] as? Map<*, *>
    if (hasSelector || hasApi || custom?.get("clash_api") != null ||
        usesClashMode(route?.get("rules")) || usesClashMode(dns["rules"])) return
    config["experimental"] = custom.orEmpty() + ("cache_file" to mapOf(
        "enabled" to true, "store_fakeip" to true, "path" to "sakurabox-fakeip.db",
    ))
}

private fun usesClashMode(rules: Any?): Boolean = (rules as? List<*>)?.any {
    val rule = it as? Map<*, *> ?: return@any false
    (rule["clash_mode"] as? String)?.isNotBlank() == true || usesClashMode(rule["rules"])
} == true
