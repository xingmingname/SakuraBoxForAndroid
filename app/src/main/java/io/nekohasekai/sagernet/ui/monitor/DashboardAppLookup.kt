package io.nekohasekai.sagernet.ui.monitor

import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.LruCache

/** Resolves only verified Android owners and limits PackageManager work per snapshot. */
internal class DashboardAppLookup(private val packages: PackageManager) {
    private data class Key(val uid: Int, val packageName: String)
    private data class AppLabel(val text: String?, val checkedAt: Long)
    private val labels = LruCache<Key, AppLabel>(256)
    private var lookupBudget = 0

    fun beginBatch() {
        lookupBudget = 32
    }

    fun label(uid: Int, packageName: String): String? {
        val key = Key(uid, packageName)
        val now = SystemClock.elapsedRealtime()
        labels.get(key)?.takeIf { now - it.checkedAt < 30_000L }?.let { return it.text }
        if (lookupBudget == 0) return null
        lookupBudget--
        val result = verifiedDashboardLabel(packages, key.uid, key.packageName)
        labels.put(key, AppLabel(result, now))
        return result
    }
}

internal fun verifiedDashboardLabel(packages: PackageManager, uid: Int, packageName: String): String? =
    runCatching {
        if (uid <= 1000 || packages.getPackagesForUid(uid)?.singleOrNull() != packageName) return@runCatching null
        @Suppress("DEPRECATION")
        val info = packages.getApplicationInfo(packageName, 0)
        if (info.uid != uid) null else packages.getApplicationLabel(info).toString().ifBlank { packageName }
    }.getOrNull()
