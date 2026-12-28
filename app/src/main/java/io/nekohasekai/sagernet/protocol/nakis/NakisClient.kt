package io.nekohasekai.sagernet.fmt.nakis

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.net.MalformedURLException
import java.net.URL
import java.net.URLDecoder

/** Key-based client only. Keep the old UUID editor and its defaults separate. */
internal object NakisClient {
    // config.CozyClient, for hints and cross-field validation. Never emit omitted values.
    val numericDefaults = mapOf(
        "max_carriers" to 32, "max_streams" to 128,
        "window" to 262144, "max_window" to 8388608,
        "send_pack" to 20480, "send_tail" to 512,
    )

    class Invalid(val field: String) : IllegalArgumentException("Invalid Nakis field: $field")

    private inline fun <T> checked(field: String, block: () -> T): T = try {
        block()
    } catch (_: IllegalArgumentException) {
        // Never include the key, URLs or input data in an exception shown by importers.
        throw Invalid(field)
    }

    private fun string(value: JsonElement): String {
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun JsonObject.text(field: String): String = checked(field) {
        get(field)?.takeUnless { it.isJsonNull }?.let(::string).orEmpty()
    }

    private fun JsonObject.strings(field: String): List<String> = checked(field) {
        val value = get(field)?.takeUnless { it.isJsonNull } ?: return@checked emptyList()
        require(value.isJsonArray)
        value.asJsonArray.map(::string)
    }

    private fun number(value: JsonElement): Int {
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return requireNotNull(value.asString.toIntOrNull())
    }

    private fun JsonObject.setting(field: String, allowed: IntRange): Int = checked(field) {
        val n = get(field)?.takeUnless { it.isJsonNull }?.let(::number) ?: numericDefaults.getValue(field)
        require(n in allowed)
        n
    }

    /** Standalone Nakis uses a comma-separated server string. sing-box keeps the primary port separate. */
    fun readServer(root: JsonObject, options: JsonObject): Pair<String, Int> {
        val servers = checked("server") {
            val server = root.text("server")
            val port = root.get("server_port")?.takeUnless { it.isJsonNull }
            if (port == null) {
                server.split(',').map { NakisShareLink.parseServer(it.trim()) }
            } else {
                listOf(primary(server, number(port)))
            }
        }
        val extra = checked("server_alternates") {
            options.strings("server_alternates").map { NakisShareLink.parseServer(it.trim()) }
        }
        val alternates = (servers + extra).distinct().drop(1)
        if (alternates.isNotEmpty()) {
            options.add("server_alternates", JsonArray().apply {
                alternates.forEach { (host, port) -> add(NakisShareLink.formatServer(host, port)) }
            })
        } else {
            options.remove("server_alternates")
        }
        return servers.first()
    }

    fun primary(address: String, port: Int) = checked("server") {
        NakisShareLink.parseServer(NakisShareLink.formatServer(address.trim().removeSurrounding("[", "]"), port))
    }

    fun security(options: JsonObject): String? {
        val value = options.get("security")?.takeUnless { it.isJsonNull } ?: return ""
        return value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()?.lowercase()
    }

    // Parse only, never resolve a hostname or open a connection from the editor.
    private fun validateResolver(text: String) {
        require(text == text.trim() && text.startsWith("https://", ignoreCase = true))
        val url = try {
            URL(text)
        } catch (_: MalformedURLException) {
            throw Invalid("doh")
        }
        require(url.userInfo == null && url.ref.isNullOrEmpty())
        require(url.port == -1 || url.port in 1..65535)
        NakisShareLink.normalizeServerName(url.host.orEmpty().removeSurrounding("[", "]"))
        // Go's net/url rejects malformed escapes and unescaped semicolons in query parameters.
        require(';' !in url.query.orEmpty())
        URLDecoder.decode(url.query.orEmpty(), "UTF-8")
        URLDecoder.decode(url.path.orEmpty(), "UTF-8")
    }

    /** Validate official JSON before populating the editor. The core still performs config.Client.Tidy. */
    fun validate(options: JsonObject) = with(options) {
        checked("key") { NakisShareLink.normalizeKey(text("key")) }
        val sni = text("sni")
        val pins = strings("tls_pins")
        val ech = text("ech_config")
        when (security(this)) {
            "", "tls" -> {
                if (sni.isEmpty() && pins.isEmpty()) throw Invalid("sni / tls_pins")
                if (sni.isNotEmpty()) checked("sni") { NakisShareLink.normalizeServerName(sni) }
                checked("tls_pins") { pins.forEach { NakisShareLink.normalizePin(it) } }
                if (ech.isNotEmpty()) checked("ech_config") {
                    require(sni.isNotEmpty())
                    NakisShareLink.normalizeEch(ech)
                }
            }
            "enc" -> if (sni.isNotEmpty() || pins.isNotEmpty() || ech.isNotEmpty()) throw Invalid("security")
            else -> throw Invalid("security")
        }
        checked("server_alternates") {
            strings("server_alternates").forEach { NakisShareLink.parseServer(it.trim()) }
        }
        checked("doh") { strings("doh").forEach(::validateResolver) }
        setting("max_carriers", 1..256)
        setting("max_streams", 1..8192)
        val window = setting("window", 16384..268435456)
        setting("max_window", window..268435456)
        val pack = setting("send_pack", 1024..65535)
        setting("send_tail", 0 until pack)
        get("shape_up")?.takeUnless { it.isJsonNull }?.let { shape ->
            checked("shape_up") {
                require(shape.isJsonArray && shape.asJsonArray.size() <= 8)
                for (range in shape.asJsonArray) {
                    require(range.isJsonArray && range.asJsonArray.size() == 2)
                    val lo = number(range.asJsonArray[0])
                    val hi = number(range.asJsonArray[1])
                    require(lo in 1..16382 && hi in lo..16382)
                }
            }
        }
    }
}
