package io.nekohasekai.sagernet.ktx

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.Serializable
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.nakis.NakisImportException
import io.nekohasekai.sagernet.fmt.nakis.NakisShareLink
import io.nekohasekai.sagernet.fmt.parseUniversal
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.sudoku.SudokuShareLink
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.ImportLimits
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import java.io.InterruptedIOException
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// JSON & Base64

fun JSONObject.toStringPretty(): String {
    return gson.toJson(JsonParser.parseString(this.toString()))
}

inline fun <reified T : Any> JSONArray.filterIsInstance(): List<T> {
    val list = mutableListOf<T>()
    for (i in 0 until this.length()) {
        if (this[i] is T) list.add(this[i] as T)
    }
    return list
}

inline fun JSONArray.forEach(action: (Int, Any) -> Unit) {
    for (i in 0 until this.length()) {
        action(i, this[i])
    }
}

inline fun JSONObject.forEach(action: (String, Any) -> Unit) {
    for (k in this.keys()) {
        action(k, this.get(k))
    }
}

fun isJsonObjectValid(j: Any): Boolean {
    if (j is JSONObject) return true
    if (j is JSONArray) return true
    try {
        JSONObject(j as String)
    } catch (ex: JSONException) {
        try {
            JSONArray(j)
        } catch (ex1: JSONException) {
            return false
        }
    }
    return true
}

fun JSONObject.getStr(name: String): String? {
    return (opt(name) as? String)?.takeIf { it.isNotBlank() }
}

fun JSONObject.getBool(name: String): Boolean? {
    return try {
        getBoolean(name)
    } catch (ignored: Exception) {
        null
    }
}


fun JSONObject.getIntNya(name: String): Int? {
    return try {
        getInt(name)
    } catch (ignored: Exception) {
        null
    }
}


fun String.decodeBase64UrlSafe(): String {
    return String(Util.b64Decode(this))
}

// Sub

class SubscriptionFoundException(val link: String) : RuntimeException()

private val httpShareLink = Regex("(http|https)://.*")

// Keep secrets out of diagnostics, but let cancellation and input limits reach the caller.
private inline fun decodeLink(label: String, decode: () -> AbstractBean): AbstractBean? = try {
    decode()
} catch (error: Exception) {
    if (error is ImportLimits.InputLimitException || error is InterruptedIOException ||
        error is CancellationException
    ) throw error
    Logs.w("Invalid or unsupported $label share link")
    null
}

private fun String.parseShareLink(): AbstractBean? = when {
    startsWith("clash://install-config?") || startsWith("sn://subscription?") ->
        throw SubscriptionFoundException(this)
    startsWith("sn://") -> decodeLink("universal") { parseUniversal(this) }
    startsWith(NakisShareLink.PREFIX, ignoreCase = true) -> decodeLink("Nakis") { NakisShareLink.parse(this) }
    startsWith("sudoku://", ignoreCase = true) -> decodeLink("Sudoku") { SudokuShareLink.parse(this) }
    startsWith("socks://") || startsWith("socks4://") || startsWith("socks4a://") ||
        startsWith("socks5://") -> decodeLink("SOCKS") { parseSOCKS(this) }
    matches(httpShareLink) -> decodeLink("HTTP") { parseHttp(this) } ?: run {
        val clashUrl = HttpUrl.Builder()
            .scheme("https")
            .host("install-config")
            .addQueryParameter("url", this)
            .build()
            .toString()
            .replaceFirst("https://", "clash://")
        throw SubscriptionFoundException(clashUrl)
    }
    startsWith("vmess://") || startsWith("vless://") -> decodeLink("V2Ray") { parseV2Ray(this) }
    startsWith("trojan://") -> decodeLink("Trojan") { parseTrojan(this) }
    startsWith("trojan-go://") -> decodeLink("Trojan-Go") { parseTrojanGo(this) }
    startsWith("ss://") -> decodeLink("Shadowsocks") { parseShadowsocks(this) }
    startsWith("naive+") -> decodeLink("Naive") { parseNaive(this) }
    startsWith("hysteria://") -> decodeLink("Hysteria") { parseHysteria1(this) }
    startsWith("hysteria2://") || startsWith("hy2://") -> decodeLink("Hysteria2") { parseHysteria2(this) }
    startsWith("tuic://") -> decodeLink("TUIC") { parseTuic(this) }
    startsWith("anytls://") -> decodeLink("AnyTLS") { parseAnytls(this) }
    else -> null
}

suspend fun parseProxies(text: String, rejectInvalidNakis: Boolean = false): List<AbstractBean> {
    ImportLimits.checkText(text)
    val lines = text.removePrefix("\uFEFF").lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith('#') }
    val context = currentCoroutineContext()
    var candidates = 0
    fun parse(links: Sequence<String>): Pair<List<AbstractBean>, Boolean> {
        val nodes = ArrayList<AbstractBean>()
        var invalidNakis = false
        for (link in links) {
            context.ensureActive()
            if (++candidates > ImportLimits.MAX_CANDIDATES) {
                throw ImportLimits.InputLimitException("Configuration exceeds candidate count limit")
            }
            val bean = link.parseShareLink()
            if (bean != null) nodes.add(bean)
            else if (link.startsWith(NakisShareLink.PREFIX, ignoreCase = true)) invalidNakis = true
            ImportLimits.checkNodeCount(nodes.size.toLong())
        }
        return nodes to invalidNakis
    }

    // Spaces can separate URLs or belong to a display name. Prefer whole lines on a tie.
    var splitNeeded = false
    val tokens = parse(lines.flatMap { line ->
        if (' ' in line || '\t' in line) {
            splitNeeded = true
            line.splitToSequence(' ', '\t').filter { it.isNotEmpty() }
        } else sequenceOf(line)
    })
    // Keep the same two-pass candidate budget even if both tokenizations are identical.
    if (!splitNeeded && candidates > ImportLimits.MAX_CANDIDATES / 2) {
        throw ImportLimits.InputLimitException("Configuration exceeds candidate count limit")
    }
    val byLine = if (splitNeeded) parse(lines) else tokens
    val (nodes, invalidNakis) = if (tokens.first.size > byLine.first.size) tokens else byLine
    // A partial subscription would turn a rejected replacement into a database deletion.
    if (rejectInvalidNakis && invalidNakis) throw NakisImportException()
    return nodes.onEach { it.initializeDefaultValues() }
}

fun <T : Serializable> T.applyDefaultValues(): T {
    initializeDefaultValues()
    return this
}
