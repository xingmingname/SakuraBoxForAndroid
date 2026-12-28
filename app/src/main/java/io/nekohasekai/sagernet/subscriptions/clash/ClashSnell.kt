package io.nekohasekai.sagernet.subscriptions.clash

import com.google.gson.JsonObject
import io.nekohasekai.sagernet.fmt.snell.SnellBean
import io.nekohasekai.sagernet.fmt.snell.SnellOptions

/** Mihomo defaults to v1 and treats v5 as v4. Neither is a native outbound version here. */
internal fun mapClashSnell(proxy: Map<String, Any?>): SnellBean? {
    val versionNumber = proxy["version"]?.toString()?.toIntOrNull() ?: return null
    if (versionNumber != SnellOptions.V4 && versionNumber != SnellOptions.V6) return null

    val fields = proxy.mapKeys { it.key.replace('_', '-') }
    require(fields.size == proxy.size) { "Duplicate Snell YAML fields" }
    require(fields["dialer-proxy"]?.toString().isNullOrEmpty()) { "Snell dialer-proxy requires a separate chain" }
    require(fields.text("interface-name").isEmpty() && fields.text("routing-mark") in setOf("", "0") &&
        fields.text("ip-version") in setOf("", "dual")) { "Snell YAML cannot preserve this routing policy" }
    require(!fields.options("smux").flag("enabled")) { "Snell smux cannot be mapped to reuse" }
    require(fields["network"] == null && fields["obfs-mode"] == null && fields["obfs-host"] == null) {
        "Snell YAML uses udp and obfs-opts"
    }
    val obfs = fields.options("obfs-opts")
    return SnellBean().apply {
        name = fields["name"]?.toString().orEmpty()
        serverAddress = fields["server"] as? String ?: error("Missing Snell server")
        serverPort = fields["port"]?.toString()?.toIntOrNull() ?: error("Invalid Snell port")
        version = versionNumber
        psk = fields.secret("psk")
        userkey = fields.secret("userkey")
        reuse = fields.flag("reuse")
        // Mihomo defaults to TCP only. Enabling UDP retains TCP as well.
        network = if (fields.flag("udp")) "" else "tcp"
        mode = fields.text("mode")
        obfsMode = obfs.text("mode")
        require(obfsMode in setOf("", "http", "tls")) { "Unsupported Snell obfs-opts.mode" }
        if (version == SnellOptions.V4) {
            require(mode.isEmpty() && userkey.isEmpty()) { "Mihomo Snell mode and userkey require v6" }
        } else {
            // This check belongs to Mihomo's YAML dialect, not native outbound JSON.
            require(psk.toByteArray(Charsets.UTF_8).size in 12..255) { "Mihomo Snell v6 requires a 12–255 byte PSK" }
            require(obfsMode.isEmpty()) { "Snell v6 does not support obfs-opts" }
        }
        if (obfsMode.isNotEmpty()) {
            // Mihomo uses bing.com for both modes. The native TLS obfuscator defaults to cloudfront.net.
            obfsHost = if (obfs["host"] == null) "bing.com" else obfs.text("host")
            require(obfsHost.isNotEmpty()) { "Empty Snell obfs-opts.host" }
        }
        val dial = JsonObject()
        if (fields["tfo"] != null) dial.addProperty("tcp_fast_open", fields.flag("tfo"))
        if (fields["mptcp"] != null) dial.addProperty("tcp_multi_path", fields.flag("mptcp"))
        if (dial.size() > 0) protocolOptionsJson = dial.toString()
        SnellOptions.validate(this)
    }
}

private fun Map<*, *>.options(key: String): Map<*, *> = when (val value = get(key)) {
    null -> emptyMap<String, Any?>()
    is Map<*, *> -> value
    else -> error("Invalid Snell $key mapping")
}

// SnakeYAML interprets unquoted scalars such as 0123 as octal. Do not change credentials.
private fun Map<*, *>.secret(key: String): String {
    if (!containsKey(key)) return ""
    return get(key) as? String ?: error("Quote the Snell $key value in YAML")
}

private fun Map<*, *>.text(key: String): String = when (val value = get(key)) {
    null -> ""
    is String, is Int, is Long -> value.toString()
    else -> error("Invalid Snell $key, quote the YAML value")
}

private fun Map<*, *>.flag(key: String): Boolean = when (val value = get(key)) {
    null -> false
    is Boolean -> value
    is Int -> value != 0
    is Long -> value != 0L
    else -> error("Invalid Snell $key, expected a boolean")
}
