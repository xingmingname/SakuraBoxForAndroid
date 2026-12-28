package io.nekohasekai.sagernet.group

import androidx.room.withTransaction
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object RawUpdater {

    suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean,
        onCommitted: suspend (ProxyGroup) -> Unit,
    ) {
        val downloaded = loadSubscription(subscription, proxyGroup.usesDefaultSubscriptionName())
        val namedProfiles = normalizeSubscriptionNames(downloaded.profiles)

        if (subscription.forceResolve) {
            val progress = GroupUpdater.Progress(namedProfiles.size)
            GroupUpdater.progress[proxyGroup.id] = progress
            GroupManager.postReload(proxyGroup.id)
            resolveSubscriptionAddresses(namedProfiles) {
                progress.advance()
                GroupManager.postReload(proxyGroup.id)
            }
        }

        val (profiles, duplicateNames) = if (subscription.deduplication) {
            deduplicateSubscriptionProfiles(namedProfiles)
        } else {
            namedProfiles to emptyList()
        }

        val database = SagerDatabase.instance
        val (committedGroup, plan) = database.withTransaction {
            val context = currentCoroutineContext()
            context.ensureActive()
            val groupDao = database.groupDao()
            val proxyDao = database.proxyDao()
            val group = checkNotNull(groupDao.getById(proxyGroup.id)) { "Subscription group was removed" }
            val current = checkNotNull(group.subscription) { "Group is no longer a subscription" }
            check(group.type == GroupType.SUBSCRIPTION &&
                current.link == subscription.link &&
                current.forceResolve == subscription.forceResolve &&
                current.deduplication == subscription.deduplication &&
                current.updateWhenConnectedOnly == subscription.updateWhenConnectedOnly &&
                current.customUserAgent == subscription.customUserAgent
            ) { "Subscription settings changed during update" }

            val plan = planSubscriptionUpdate(group.id, proxyDao.getByGroup(group.id), profiles) { context.ensureActive() }
            // A previously imported node with an unsupported replacement was not removed
            // by the provider. Abort before writing rather than silently deleting its row.
            check(plan.deletes.none { it.displayName() in downloaded.unsupportedNames }) {
                "Subscription contains an unsupported replacement for an existing node"
            }
            for (node in plan.inserts) {
                context.ensureActive()
                proxyDao.addProxy(node)
            }
            context.ensureActive()
            check(proxyDao.updateProxy(plan.updates) == plan.updates.size) { "Subscription nodes changed during update" }
            context.ensureActive()
            check(proxyDao.deleteProxy(plan.deletes) == plan.deletes.size) { "Subscription nodes changed during update" }
            val storedCount = proxyDao.countByGroup(group.id)
            if (storedCount != profiles.size.toLong()) {
                Logs.e("Exist profiles: $storedCount, new profiles: ${profiles.size}")
            }

            if (group.usesDefaultSubscriptionName()) {
                downloaded.suggestedName?.let { group.name = it }
            }
            downloaded.userInfo?.let { current.subscriptionUserinfo = it }
            current.lastUpdated = (System.currentTimeMillis() / 1000).toInt()
            groupDao.updateGroup(group)
            context.ensureActive()
            group to plan
        }
        onCommitted(committedGroup)
        userInterface?.onUpdateSuccess(
            committedGroup, plan.changedCount, plan.addedNames, plan.updatedNames, plan.deletedNames, duplicateNames, byUser,
        )
    }
}

private fun ProxyGroup.usesDefaultSubscriptionName() = name?.startsWith("Subscription #") == true
