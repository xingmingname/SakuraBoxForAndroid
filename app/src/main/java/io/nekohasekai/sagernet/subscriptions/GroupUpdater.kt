package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

object GroupUpdater {

    class Progress(val max: Int) {
        private val completed = AtomicInteger()
        val progress get() = completed.get()
        internal fun advance() { completed.incrementAndGet() }
    }

    val updating = Collections.synchronizedSet<Long>(mutableSetOf())
    val progress = Collections.synchronizedMap<Long, Progress>(mutableMapOf())

    fun startUpdate(proxyGroup: ProxyGroup, byUser: Boolean) {
        runOnDefaultDispatcher {
            executeUpdate(proxyGroup, byUser)
        }
    }

    suspend fun executeUpdate(proxyGroup: ProxyGroup, byUser: Boolean): Boolean {
        return coroutineScope {
            if (!updating.add(proxyGroup.id)) return@coroutineScope false
            var ownsUpdate = true
            suspend fun finish(group: ProxyGroup) {
                if (!ownsUpdate) return
                ownsUpdate = false
                progress.remove(group.id)
                updating.remove(group.id)
                GroupManager.postUpdate(group)
            }

            val userInterface = GroupManager.userInterface
            try {
                GroupManager.postReload(proxyGroup.id)
                val subscription = checkNotNull(proxyGroup.subscription)
                val connected = DataStore.serviceState.connected
                if (byUser && (subscription.link?.startsWith("http://") == true ||
                        subscription.updateWhenConnectedOnly) && !connected &&
                    userInterface?.confirm(app.getString(R.string.update_subscription_warning)) != true) {
                    cancel()
                    return@coroutineScope true
                }

                RawUpdater.doUpdate(proxyGroup, subscription, userInterface, byUser, ::finish)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!ownsUpdate) {
                    Logs.w("Subscription update notification failed")
                    true
                } else {
                    Logs.w("Subscription update failed for group ${proxyGroup.id} (${e.javaClass.simpleName})")
                    finish(proxyGroup)
                    userInterface?.onUpdateFailure(proxyGroup, e.readableMessage)
                    false
                }
            } finally {
                if (ownsUpdate) withContext(NonCancellable) { finish(proxyGroup) }
            }
        }
    }
}
