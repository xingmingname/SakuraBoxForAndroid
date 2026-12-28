package io.nekohasekai.sagernet.subscriptions.clash

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.isIpAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import moe.matsuri.nb4a.utils.ImportLimits
import moe.matsuri.nb4a.utils.SafeYaml
import org.yaml.snakeyaml.error.YAMLException

@Suppress("UNCHECKED_CAST")
internal suspend fun parseClashSubscription(
    text: String,
    onUnsupported: (String) -> Unit = {},
): List<AbstractBean>? {
    val yaml = try {
        runInterruptible(Dispatchers.Default) { SafeYaml.loadMap(text) }
    } catch (e: YAMLException) {
        Logs.w("Clash YAML parsing failed (${e.javaClass.simpleName})")
        return null
    }

    val globalClientFingerprint = yaml["global-client-fingerprint"]?.toString() ?: ""

    val yamlProxies = yaml["proxies"] as? List<Map<String, Any?>>
        ?: error(app.getString(R.string.no_proxies_found_in_file))
    ImportLimits.checkNodeCount(yamlProxies.size.toLong())
    val proxies = mutableListOf<AbstractBean>()
    var skippedSnell = 0
    for (proxy in yamlProxies) {
        currentCoroutineContext().ensureActive()
        val mapped = mapClashProxy(proxy)
        if (mapped != null) proxies.add(mapped)
        else if (proxy["type"] == "snell") {
            skippedSnell++
            onUnsupported(proxy["name"]?.toString().orEmpty())
        }
    }
    if (skippedSnell > 0) {
        // Keep mixed feeds usable, but never apply an empty replacement for unsupported versions.
        require(proxies.isNotEmpty()) { "Snell YAML requires version 4 or 6" }
        Logs.w("Skipped $skippedSnell Snell entries without a supported version (4 or 6)")
    }

    // Fill Bean defaults before deriving Clash TLS defaults from the imported fields.
    proxies.forEach {
        it.initializeDefaultValues()
        if (it is StandardV2RayBean) {
            // 1. SNI
            if (it.isTLS() && it.sni.isNullOrBlank() && !it.host.isNullOrBlank() && !it.host.isIpAddress()) {
                it.sni = it.host
            }
            // 2. globalClientFingerprint
            if (!it.realityPubKey.isNullOrBlank() && it.utlsFingerprint.isNullOrBlank()) {
                it.utlsFingerprint = globalClientFingerprint
                if (it.utlsFingerprint.isNullOrBlank()) it.utlsFingerprint = "chrome"
            }
        }
    }
    return proxies
}
