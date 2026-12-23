package com.v2ray.ang.handler

import android.content.Context
import kotlinx.coroutines.sync.withLock
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.main.QuickAetherProfile
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException

/** Adds or refreshes the named feeds attached to one redeemed Pro code. */
internal object ProCustomSubscriptionSync {
    private val lock = kotlinx.coroutines.sync.Mutex()

    suspend fun apply(context: Context, parentId: String, token: String, feeds: List<ProCustomSubscription>, force: Boolean = false): Boolean = lock.withLock {
        if (!isProParentGroup(parentId)) return@withLock false
        var allSucceeded = true
        val appContext = context.applicationContext
        val expectedIds = feeds.mapTo(hashSetOf()) { proCustomGroupId(parentId, it.id) }
        for (feed in feeds) {
            val id = proCustomGroupId(parentId, feed.id)
            val previousSubscription = MmkvManager.decodeSubscription(id)
            val previousProfiles = MmkvManager.decodeServerList(id).toSet()
            var committed = false
            try {
                val subscription = (previousSubscription ?: SubscriptionItem()).copy(
                    remarks = feed.name,
                    url = "",
                    autoUpdate = true,
                    updateInterval = SubscriptionUpdater.UPDATE_INTERVAL_MINUTES,
                )
                if (MmkvManager.tryEncodeSubscription(id, subscription) == null) {
                    throw IllegalStateException("Could not create custom Pro subscription")
                }
                val digest = ManagedSubscriptionUpdate.contentDigest(feed.content)
                if (!force && ManagedSubscriptionUpdate.matchesStoredContent(id, digest)) {
                    ProSubscriptionStore.activateGroup(id, token)
                    MessageHelper.sendMsg2UI(appContext, AppConfig.MSG_SERVERS_CHANGED, id)
                    committed = true
                    continue
                }
                val (setup, ordinary) = AetherSetupLink.splitImport(feed.content)
                val ordinaryCount = if (ordinary.isBlank()) 0 else AngConfigManager.importProfilesOnly(ordinary, id)
                if (ordinary.isNotBlank() && ordinaryCount == 0) throw IllegalStateException("Could not import custom Pro profiles")
                if (setup.isNotEmpty()) {
                    val existing = previousProfiles.mapNotNull(MmkvManager::decodeServerConfig)
                    if (!QuickAetherProfile(appContext, allowVpnDisconnect = false)
                            .stageSubscriptionLinks(setup, id, existing)) {
                        throw IllegalStateException("Could not prepare custom Pro profiles")
                    }
                }
                val expected = feed.content.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().count()
                val imported = ordinaryCount + setup.size
                if (expected == 0 || imported != expected) throw IllegalStateException("Incomplete custom Pro subscription")
                if (!MmkvManager.finalizeManagedImport(id, previousProfiles, commit = true)) {
                    throw IllegalStateException("Could not commit custom Pro subscription")
                }
                ManagedSubscriptionUpdate.recordStoredContent(id, digest)
                ProSubscriptionStore.activateGroup(id, token)
                SubscriptionUpdater.updateLastUpdatedAndReschedule(appContext, id)
                MessageHelper.sendMsg2UI(appContext, AppConfig.MSG_SERVERS_CHANGED, id)
                committed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                allSucceeded = false
                LogUtil.w(AppConfig.TAG, "Could not sync custom Pro subscription, group=$id", error)
            } finally {
                if (!committed) {
                    if (previousSubscription == null) MmkvManager.tryRemoveSubscription(id)
                    else MmkvManager.finalizeManagedImport(id, previousProfiles, commit = false)
                }
            }
        }
        if (!allSucceeded) return@withLock false
        MmkvManager.decodeSubsList().filter { it.startsWith("$parentId~") && it !in expectedIds }.forEach { staleId ->
            if (MmkvManager.tryRemoveSubscription(staleId)) ProSubscriptionStore.removeGroup(staleId)
            else allSucceeded = false
        }
        allSucceeded
    }
}
