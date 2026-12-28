package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1Json
import io.nekohasekai.sagernet.fmt.nakis.NakisImportException
import io.nekohasekai.sagernet.fmt.nakis.NakisOptions
import io.nekohasekai.sagernet.fmt.nakis.NakisShareLink
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.snell.SnellImportException
import io.nekohasekai.sagernet.fmt.snell.importSnellOutbound
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardSubscription
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.subscriptions.clash.parseClashSubscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.ImportLimits
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InterruptedIOException

internal object SubscriptionParser {
    private val clashHeader = Regex("""(?m)^[ \t]*\{?[ \t]*proxies:""")
    private val wireGuardHeader = Regex("""(?m)^[ \t]*\[Interface\]""")

    suspend fun parseRaw(
        text: String,
        fileName: String = "",
        rejectInvalidNakis: Boolean = false,
        onUnsupported: (String) -> Unit = {},
    ): List<AbstractBean>? {
        currentCoroutineContext().ensureActive()
        ImportLimits.checkText(text)
        if (text.removePrefix("\uFEFF").trimStart().startsWith(NakisShareLink.PREFIX, ignoreCase = true)) {
            return parseProxies(text, rejectInvalidNakis).takeIf { it.isNotEmpty() }
        }

        // A password in a JSON string can itself contain a YAML or WireGuard marker.
        if (text.contains("proxies:") && clashHeader.containsMatchIn(text)) {
            parseClashSubscription(text, onUnsupported)?.let { return it }
        } else if (text.contains("[Interface]") && wireGuardHeader.containsMatchIn(text)) {
            // wireguard
            try {
                val peers = runInterruptible(Dispatchers.Default) { parseWireGuardSubscription(text) } ?: return null
                val proxies = mutableListOf<AbstractBean>()
                proxies.addAll(peers.map {
                    if (fileName.isNotBlank()) it.name = fileName.removeSuffix(".conf")
                    it
                })
                return proxies
            } catch (e: Exception) {
                if (e is ImportLimits.InputLimitException || e is InterruptedIOException || e is CancellationException) throw e
                Logs.d("WireGuard subscription parsing failed (${e.javaClass.simpleName})")
            }
        }

        try {
            val json = runInterruptible(Dispatchers.Default) { JSONTokener(text).nextValue() }
            runInterruptible(Dispatchers.Default) { parseJSON(json) }?.let { return it }
        } catch (e: NakisImportException) {
            throw e
        } catch (e: SnellImportException) {
            // Already identified as native JSON. Do not reinterpret bad versions as links.
            throw e
        } catch (ignored: Exception) {
            if (ignored is ImportLimits.InputLimitException || ignored is InterruptedIOException || ignored is CancellationException) throw ignored
        }

        try {
            return parseProxies(text.removePrefix("\uFEFF").decodeBase64UrlSafe(), rejectInvalidNakis).takeIf { it.isNotEmpty() }
                ?: error("Not found")
        } catch (e: Exception) {
            if (e is ImportLimits.InputLimitException || e is InterruptedIOException || e is CancellationException) throw e
            if (e is NakisImportException) throw e
            Logs.d("Base64 subscription parsing failed (${e.javaClass.simpleName})")
        }

        try {
            return parseProxies(text, rejectInvalidNakis).takeIf { it.isNotEmpty() } ?: error("Not found")
        } catch (e: NakisImportException) {
            throw e
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (ignored: Exception) {
            if (ignored is ImportLimits.InputLimitException || ignored is InterruptedIOException || ignored is CancellationException) throw ignored
        }

        return null
    }

    private fun importNakis(json: JSONObject) = try {
        requireNotNull(NakisOptions.importOutbound(json.toString()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalArgumentException) {
        // Do not fall back to generic outbound parsing or show credentials in diagnostics.
        throw NakisImportException()
    }

    private fun parseJSON(json: Any): List<AbstractBean>? {
        ImportLimits.checkCancelled()
        val proxies = ArrayList<AbstractBean>()

        if (json is JSONObject) {
            when {
                json.optString("type") == "snell" -> return listOf(importSnellOutbound(json.toString()))
                json.optString("type") == "nakis" -> return listOf(importNakis(json))
                json.optString("type") == "sudoku" -> {
                    io.nekohasekai.sagernet.fmt.sudoku.SudokuOptions.importOutbound(json.toString())?.let { return listOf(it) }
                }
                json.optString("type") == "anytls" -> {
                    moe.matsuri.nb4a.proxy.anytls.importAnyTLSOutbound(json.toString())?.let { return listOf(it) }
                    return listOf(ConfigBean().applyDefaultValues().apply { type = 1; config = json.toStringPretty() })
                }
                json.has("type") && json.has("server") && json.has("server_port") -> {
                    // A typed sing-box outbound must not enter the legacy Hysteria/SS JSON heuristics:
                    // they cannot represent modern QUIC, multiplex or other advanced options losslessly.
                    return listOf(ConfigBean().applyDefaultValues().apply {
                        type = 1; config = json.toStringPretty(); name = json.getStr("tag")
                    })
                }
                json.has("server") && (json.has("up") || json.has("up_mbps")) -> {
                    return listOf(json.parseHysteria1Json())
                }

                json.has("method") -> {
                    return listOf(json.parseShadowsocks())
                }

                json.has("remote_addr") -> {
                    return listOf(json.parseTrojanGo())
                }

                json.has("endpoints") && json.getJSONArray("endpoints").length() > 0 -> {
                    return listOfNotNull(io.nekohasekai.sagernet.fmt.importEndpointConfig(json.toStringPretty()))
                }

                json.has("outbounds") -> {
                    ImportLimits.checkNodeCount(json.getJSONArray("outbounds").length().toLong())
                    return json.getJSONArray("outbounds")
                        .filterIsInstance<JSONObject>()
                        .mapNotNull {
                            ImportLimits.checkCancelled()
                            val ty = it.getStr("type")
                            if (ty == null || ty == "" ||
                                ty == "dns" || ty == "block" || ty == "direct" || ty == "selector" || ty == "urltest"
                            ) {
                                null
                            } else {
                                it
                            }
                        }.map {
                            ImportLimits.checkCancelled()
                            if (it.optString("type") == "snell") return@map importSnellOutbound(it.toString())
                            if (it.optString("type") == "nakis") return@map importNakis(it)
                            (if (it.optString("type") == "sudoku") io.nekohasekai.sagernet.fmt.sudoku.SudokuOptions.importOutbound(it.toString()) else null)
                                ?: moe.matsuri.nb4a.proxy.anytls.importAnyTLSOutbound(it.toString()) ?: ConfigBean().apply {
                                applyDefaultValues()
                                type = 1
                                config = it.toStringPretty()
                                name = it.getStr("tag")
                            }
                        }
                }

                // Standalone client.json has no type or separate port. Match after
                // other formats so an unrelated "key" cannot mask a typed profile.
                !json.has("type") && !json.has("server_port") && json.has("server") && json.has("key") &&
                    (json.has("security") || json.has("sni") || json.has("tls_pins")) ->
                    return listOf(importNakis(json))

                json.has("server") && json.has("server_port") -> {
                    return listOf(ConfigBean().applyDefaultValues().apply {
                        type = 1
                        config = json.toStringPretty()
                    })
                }
            }
            return null
        } else {
            val array = json as? JSONArray ?: return null
            ImportLimits.checkNodeCount(array.length().toLong())
            var recognized = array.length() == 0
            array.forEach { _, it ->
                ImportLimits.checkCancelled()
                if (isJsonObjectValid(it)) {
                    val parsed = parseJSON(it) ?: return@forEach
                    recognized = true
                    ImportLimits.checkNodeCount(proxies.size.toLong() + parsed.size)
                    proxies.addAll(parsed)
                }
            }
            if (!recognized) return null
        }

        proxies.forEach { it.initializeDefaultValues() }
        return proxies
    }

}
