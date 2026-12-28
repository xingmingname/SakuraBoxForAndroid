package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.ImportLimits

internal suspend fun normalizeSubscriptionNames(proxies: List<AbstractBean>): List<AbstractBean> {
    currentCoroutineContext().ensureActive()
    ImportLimits.checkNodeCount(proxies.size.toLong())
    val names = ImportLimits.Names()
    for (proxy in proxies) {
        currentCoroutineContext().ensureActive()
        val original = proxy.displayName()
        val name = names.allocate(original)
        if (name != original) proxy.name = name
    }
    return proxies
}

internal suspend fun deduplicateSubscriptionProfiles(
    proxies: List<AbstractBean>,
): Pair<List<AbstractBean>, List<String>> {
    val duplicate = ArrayList<String>()
    Logs.d("Before deduplication: ${proxies.size}")
    val unique = ArrayList<AbstractBean>()
    val firstIndex = HashMap<Protocols.Deduplication, Int>()
    val reported = HashSet<Int>()
    for (bean in proxies) {
        currentCoroutineContext().ensureActive()
        val key = Protocols.Deduplication(bean, bean.javaClass.toString())
        val index = firstIndex.getOrPut(key) { unique.size }
        if (index == unique.size) {
            unique.add(bean)
            continue
        }
        if (reported.add(index)) {
            val name = unique[index].displayName().replace(" ($index)", "")
            if (name.isNotBlank()) duplicate.add("$name ($index)")
        }
        duplicate.add("${bean.displayName()} ($index)")
    }
    return unique to duplicate
}
