package io.nekohasekai.sagernet.group

import android.annotation.SuppressLint
import androidx.core.net.toUri
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.USER_AGENT
import io.nekohasekai.sagernet.ktx.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import libcore.Libcore
import moe.matsuri.nb4a.utils.ImportLimits
import moe.matsuri.nb4a.utils.Util

internal data class SubscriptionContent(
    val profiles: List<AbstractBean>,
    val suggestedName: String? = null,
    val userInfo: String? = null,
    val unsupportedNames: Set<String> = emptySet(),
)

@SuppressLint("Recycle")
internal suspend fun loadSubscription(
    subscription: SubscriptionBean,
    acceptSuggestedName: Boolean,
): SubscriptionContent {
    val unsupportedNames = mutableSetOf<String>()
    val link = subscription.link
    if (link.startsWith("content://")) {
        val text = runInterruptible(Dispatchers.IO) {
            app.contentResolver.openInputStream(link.toUri())?.use { ImportLimits.readUtf8(it) }
        }
        val profiles = text?.let {
            SubscriptionParser.parseRaw(it, rejectInvalidNakis = true) { name -> unsupportedNames.add(name) }
        } ?: error(app.getString(R.string.no_proxies_found_in_subscription))
        return SubscriptionContent(profiles, unsupportedNames = unsupportedNames)
    }

    // The gomobile HTTP request is synchronous. Keep network waits and closure off the caller's dispatcher.
    return withContext(Dispatchers.IO) {
        val proxyPort = DataStore.mixedPort
        val client = if (subscription.updateWhenConnectedOnly) {
            Libcore.newSocks5OnlyHttpClient(proxyPort)
        } else {
            Libcore.newHttpClient().apply {
                trySocks5(proxyPort)
                tryH3Direct()
            }
        }
        try {
            val response = client.apply {
                if (DataStore.appTLSVersion == "1.3") restrictedTLS()
            }.newRequest().apply {
                if (DataStore.allowInsecureOnRequest) allowInsecure()
                setURL(link)
                setUserAgent(subscription.customUserAgent.takeIf { it.isNotBlank() } ?: USER_AGENT)
            }.execute()
            val profiles = SubscriptionParser.parseRaw(
                Util.getStringBox(response.contentString), rejectInvalidNakis = true,
            ) { unsupportedNames.add(it) } ?: error(app.getString(R.string.no_proxies_found))
            val userInfo = Util.getStringBox(response.getHeader("Subscription-Userinfo"))
            val suggestedName = if (acceptSuggestedName) {
                Util.getStringBox(response.getHeader("content-disposition"))
                    .takeIf { it.isNotBlank() }
                    ?.let { Util.decodeFilename(it) }
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            SubscriptionContent(profiles, suggestedName, userInfo, unsupportedNames)
        } finally {
            client.close()
        }
    }
}
