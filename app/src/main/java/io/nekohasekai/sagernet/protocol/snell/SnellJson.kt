package io.nekohasekai.sagernet.fmt.snell

import com.google.gson.JsonObject
import io.nekohasekai.sagernet.fmt.NodeJson

// Keep native dial options separate from user-edited OUTBOUND/FULL documents. A subscription
// refresh replaces the former, while the explicit JSON overrides continue to belong to the user.
private val profileKeys = setOf(
    "type", "tag", "server", "server_port", "version", "psk", "userkey",
    "network", "reuse", "obfs_mode", "obfs_host", "mode",
)

// Mirrors option.AbstractDialerOptions + detour in the pinned core. The advanced layer
// must never shadow native fields such as version/psk when a node is re-edited.
private val dialFlags = setOf(
    "bind_address_no_port", "reuse_addr", "tcp_fast_open", "tcp_multi_path",
    "disable_tcp_keep_alive", "udp_fragment",
)
private val dialFields = dialFlags + setOf(
    "detour", "bind_interface", "inet4_bind_address", "inet6_bind_address", "protect_path",
    "routing_mark", "netns", "connect_timeout", "tcp_keep_alive", "tcp_keep_alive_interval",
    "domain_resolver", "network_strategy", "network_type", "fallback_network_type",
    "fallback_delay", "domain_strategy",
)

internal fun validateSnellDialFields(dial: JsonObject) {
    for ((key, value) in dial.entrySet()) {
        if (key !in dialFields) throw SnellImportException("Unsupported Snell outbound field")
        if (key in dialFlags && !(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean)) {
            throw SnellImportException("Invalid Snell boolean: $key")
        }
    }
}

internal class SnellImportException(message: String) : IllegalArgumentException(message)

internal fun importSnellOutbound(text: String): SnellBean {
    val root = NodeJson.parse(text)
    fun invalid(field: String): Nothing = throw SnellImportException("Invalid Snell field: $field")
    fun string(field: String): String {
        val value = root.get(field) ?: return ""
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) invalid(field)
        return value.asString
    }
    fun integer(field: String): Int {
        val value = root.get(field) ?: invalid(field)
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) invalid(field)
        return value.asString.toIntOrNull() ?: invalid(field)
    }

    if (string("type") != "snell") invalid("type")
    return SnellBean().apply {
        version = integer("version")
        when (version) {
            SnellOptions.V4 -> {
                if (root.has("mode")) invalid("mode (v6 only)")
                obfsMode = string("obfs_mode").lowercase()
                obfsHost = string("obfs_host")
            }
            SnellOptions.V6 -> {
                if (root.has("obfs_mode") || root.has("obfs_host")) invalid("obfs_mode/obfs_host (v4 only)")
                mode = string("mode")
            }
            else -> invalid("version (4 or 6 required)")
        }
        name = string("tag")
        serverAddress = string("server")
        serverPort = integer("server_port")
        psk = string("psk")
        userkey = string("userkey")
        root.get("reuse")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) invalid("reuse")
            reuse = it.asBoolean
        }
        // NetworkList accepts a string or a list. Omitted, [] and both transports are equivalent.
        val networks = try {
            NodeJson.strings(root, "network").distinct()
        } catch (_: NodeJson.Invalid) {
            invalid("network")
        }
        if (networks.any { it != "tcp" && it != "udp" }) invalid("network")
        network = networks.singleOrNull().orEmpty()
        SnellOptions.validationError(this)?.let { invalid(it.name.lowercase()) }

        val dial = JsonObject()
        for ((key, value) in root.entrySet()) {
            if (key !in profileKeys) dial.add(key, value)
        }
        validateSnellDialFields(dial)
        if (dial.size() > 0) protocolOptionsJson = dial.toString()
        initializeDefaultValues()
    }
}
