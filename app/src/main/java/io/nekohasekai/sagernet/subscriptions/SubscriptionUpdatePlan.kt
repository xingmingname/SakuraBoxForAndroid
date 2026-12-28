package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.NodeJson
import io.nekohasekai.sagernet.fmt.ProtocolOptions
import io.nekohasekai.sagernet.fmt.nakis.NakisBean
import io.nekohasekai.sagernet.fmt.nakis.NakisOptions

internal data class SubscriptionUpdatePlan(
    val inserts: List<ProxyEntity>,
    val updates: List<ProxyEntity>,
    val deletes: List<ProxyEntity>,
    val changedCount: Int,
    val updatedNames: Map<String, String>,
) {
    val addedNames get() = inserts.map { it.displayName() }
    val deletedNames get() = deletes.map { it.displayName() }
}

// Plans against the rows read by the write transaction. The plan has no DAO or network side effects.
internal fun planSubscriptionUpdate(
    groupId: Long,
    existing: List<ProxyEntity>,
    profiles: List<AbstractBean>,
    checkCancellation: () -> Unit,
): SubscriptionUpdatePlan {
    val incomingByName = profiles.associateBy { it.displayName() }
    val existingByName = existing.associateBy { it.displayName() }
    val deletes = existing.filter { it.displayName() !in incomingByName }
    // A generation change can also look like a deletion plus an insertion
    // when a provider renames its nodes. Do not retire the old credentials.
    val removedNakisGenerations by lazy(LazyThreadSafetyMode.NONE) {
        deletes.mapNotNull { it.nakisBean?.isLegacyNakis() }.toSet()
    }
    val inserts = mutableListOf<ProxyEntity>()
    val updates = mutableListOf<ProxyEntity>()
    val updatedNames = linkedMapOf<String, String>()
    var changedCount = deletes.size

    for ((index, entry) in incomingByName.entries.withIndex()) {
        checkCancellation()
        val (name, bean) = entry
        val userOrder = index + 1L
        val existingNode = existingByName[name]
        if (bean is NakisBean) {
            val legacy = bean.isLegacyNakis()
            val previous = existingNode?.nakisBean
            val compatible = if (previous != null) previous.isLegacyNakis() == legacy
                else removedNakisGenerations.none { it != legacy }
            check(compatible) {
                "Incompatible Nakis generation. Import the new subscription into a separate group."
            }
        }
        if (existingNode == null) {
            changedCount++
            inserts.add(ProxyEntity(groupId = groupId, userOrder = userOrder).putBean(bean))
            continue
        }

        val previousBean = existingNode.requireBean()
        // Preserve existing JSON and drafts. Copying an empty state over a native Nakis
        // outbound would discard imported sing-box dial options such as detour.
        val importedNakisJson = bean is NakisBean && NodeJson.enabled(bean)
        if (!importedNakisJson || NodeJson.enabled(previousBean) ||
            !previousBean.customOutboundJson.isNullOrBlank() || !previousBean.customConfigJson.isNullOrBlank()
        ) {
            NodeJson.copyState(previousBean, bean)
        }
        val changed = previousBean != bean
        if (!changed && existingNode.userOrder == userOrder) continue
        val replacement = existingNode.copy(userOrder = userOrder).putBean(bean)
        updates.add(replacement)
        if (changed) {
            changedCount++
            updatedNames[replacement.displayName()] = name
        }
    }

    return SubscriptionUpdatePlan(inserts, updates, deletes, changedCount, updatedNames)
}

private fun NakisBean.isLegacyNakis() = NakisOptions.legacy(ProtocolOptions.parse(protocolOptionsJson))
