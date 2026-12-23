package com.v2ray.ang.ui.main

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.GroupMapItem

internal fun pendingProEndpointsKey(group: String) =
    "pro_pending_endpoints:${subscriptionTabParent(group) ?: group}"

internal fun subscriptionTabParent(id: String): String? = when {
    com.v2ray.ang.handler.publicGlobalIdForGroup(id) != null -> com.v2ray.ang.AppConfig.ANDROMEDA_SUBSCRIPTION_ID
    com.v2ray.ang.handler.proCustomIdForGroup(id) != null && com.v2ray.ang.handler.proGroupNumber(id) > 0 ->
        com.v2ray.ang.handler.proParentGroupId(id)
    else -> null
}

internal data class SubscriptionLayout(
    val parents: List<GroupMapItem>,
    val children: Map<String, List<GroupMapItem>>,
    val owner: Map<String, String>,
) {
    val pages = parents.flatMap { listOf(it) + children[it.id].orEmpty() }

    fun updateTargets(id: String): List<String> = buildList {
        val visited = hashSetOf<String>()
        fun addTree(groupId: String) {
            if (!visited.add(groupId)) return
            add(groupId)
            children[groupId].orEmpty().forEach { addTree(it.id) }
        }
        addTree(id)
    }
}

internal fun subscriptionLayout(groups: List<GroupMapItem>): SubscriptionLayout {
    val ids = groups.map { it.id }.toSet()
    // Imported subscriptions may have only a display name such as "Free | Hamrah".
    // Never infer an owner when two parents have the same name.
    val names = groups.filter {
        it.id.isNotBlank() && subscriptionTabParent(it.id) == null && '|' !in it.remarks
    }.groupBy { if (it.id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) "free" else it.remarks.trim().lowercase() }
    val owner = mutableMapOf<String, String>()
    for (group in groups) {
        val known = subscriptionTabParent(group.id)
        if (known != null) {
            if (known in ids) owner[group.id] = known
        } else if (group.id.isNotBlank() && group.id != AppConfig.ANDROMEDA_SUBSCRIPTION_ID &&
            !com.v2ray.ang.handler.isProParentGroup(group.id) && group.remarks.substringAfter('|', "").isNotBlank()) {
            val prefix = group.remarks.substringBefore('|').trim().lowercase()
            if (prefix.isNotEmpty()) names[prefix]?.singleOrNull()?.let { owner[group.id] = it.id }
        }
    }
    val parents = groups.filterNot { it.id in owner }
    return SubscriptionLayout(parents, groups.filter { it.id in owner }.groupBy { owner.getValue(it.id) }, owner)
}

internal fun orderedSubscriptionTabs(groups: List<GroupMapItem>) = subscriptionLayout(groups).pages
