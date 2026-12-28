package io.nekohasekai.sagernet.fmt.snell

import moe.matsuri.nb4a.SingBoxOptions

/** Native outbound options only. The Android chain builder owns tag, detour and resolver defaults. */
internal object SnellOptions {
    const val V4 = 4
    const val V6 = 6
    private const val MAX_USER_KEY_BYTES = 255

    enum class Error { SERVER, PORT, VERSION, PSK, USERKEY, NETWORK, OBFS, MODE }

    fun validationError(bean: SnellBean): Error? = with(bean) {
        when {
            serverAddress.isNullOrBlank() -> Error.SERVER
            serverPort == null || serverPort !in 1..65535 -> Error.PORT
            version != V4 && version != V6 -> Error.VERSION
            psk.isNullOrEmpty() -> Error.PSK
            userkey.toByteArray(Charsets.UTF_8).size > MAX_USER_KEY_BYTES -> Error.USERKEY
            network !in setOf("", "tcp", "udp") -> Error.NETWORK
            version == V4 && obfsMode.lowercase() !in setOf("", "none", "http", "tls") -> Error.OBFS
            version == V6 && mode !in setOf("", "default", "unshaped", "unsafe-raw") -> Error.MODE
            else -> null
        }
    }

    fun validate(bean: SnellBean) {
        val error = validationError(bean)
        require(error == null) { "Invalid Snell field: $error" }
    }

    fun buildOutbound(bean: SnellBean) = SingBoxOptions.Outbound().apply {
        validate(bean)
        type = "snell"
        with(_hack_config_map) {
            put("server", bean.serverAddress)
            put("server_port", bean.serverPort)
            put("version", bean.version)
            put("psk", bean.psk)
            if (bean.userkey.isNotEmpty()) put("userkey", bean.userkey)
            if (bean.reuse) put("reuse", true)
            if (bean.network.isNotEmpty()) put("network", bean.network)
            when (bean.version) {
                V4 -> {
                    val obfs = bean.obfsMode.lowercase()
                    if (obfs.isNotEmpty()) put("obfs_mode", obfs)
                    if (obfs in setOf("http", "tls") && bean.obfsHost.isNotEmpty()) put("obfs_host", bean.obfsHost)
                }
                V6 -> if (bean.mode.isNotEmpty()) put("mode", bean.mode)
            }
        }
    }
}
