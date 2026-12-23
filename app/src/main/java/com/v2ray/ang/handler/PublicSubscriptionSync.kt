package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.main.QuickAetherProfile
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/** Keeps the panel's public named feeds available as independent, auto-updating groups. */
internal object PublicSubscriptionSync {
    private const val CONTENT_KEY = "public_subscriptions_digest_v4"
    private val lock = Mutex()

    suspend fun apply(context: Context, feeds: List<ProCustomSubscription>, force: Boolean = false): Boolean = lock.withLock {
        if (MmkvManager.decodeSubscription(AppConfig.ANDROMEDA_SUBSCRIPTION_ID) == null) return@withLock true
        val digest = MessageDigest.getInstance("SHA-256").digest(
            feeds.sortedBy { it.id }.joinToString("\n") {
                "${it.id}\u0000${it.name}\u0000${AetherSetupLink.contentForComparison(it.content)}"
            }.toByteArray()
        ).joinToString("") { "%02x".format(it) }
        if (!force && MmkvManager.decodeSettingsString(CONTENT_KEY) == digest) return@withLock true
        val appContext = context.applicationContext
        val expectedIds = feeds.mapTo(hashSetOf()) { publicGlobalGroupId(it.id) }
        var allSucceeded = true
        for (feed in feeds) {
            val id = publicGlobalGroupId(feed.id)
            val previousSubscription = MmkvManager.decodeSubscription(id)
            val previousProfiles = MmkvManager.decodeServerList(id).toSet()
            var committed = false
            try {
                val subscription = (previousSubscription ?: SubscriptionItem()).copy(
                    remarks = if (feed.id == "shared-decoy222") "free | all" else "free | ${feed.name}",
                    url = "",
                    autoUpdate = true,
                    updateInterval = SubscriptionUpdater.UPDATE_INTERVAL_MINUTES,
                )
                if (MmkvManager.tryEncodeSubscription(id, subscription) == null) {
                    throw IllegalStateException("Could not create public subscription")
                }
                val feedDigest = ManagedSubscriptionUpdate.contentDigest(feed.content)
                if (!force && ManagedSubscriptionUpdate.matchesStoredContent(id, feedDigest)) {
                    MessageHelper.sendMsg2UI(appContext, AppConfig.MSG_SERVERS_CHANGED, id)
                    committed = true
                    continue
                }
                val (setup, ordinary) = AetherSetupLink.splitImport(feed.content)
                val ordinaryCount = if (ordinary.isBlank()) 0 else AngConfigManager.importProfilesOnly(ordinary, id)
                if (ordinary.isNotBlank() && ordinaryCount == 0) throw IllegalStateException("Could not import public profiles")
                if (setup.isNotEmpty()) {
                    val existing = previousProfiles.mapNotNull(MmkvManager::decodeServerConfig)
                    if (!QuickAetherProfile(appContext, allowVpnDisconnect = false)
                            .stageSubscriptionLinks(setup, id, existing)) {
                        throw IllegalStateException("Could not prepare public Aether profiles")
                    }
                }
                val expected = feed.content.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().count()
                if (expected == 0 || ordinaryCount + setup.size != expected) {
                    throw IllegalStateException("Incomplete public subscription")
                }
                if (!MmkvManager.finalizeManagedImport(id, previousProfiles, commit = true)) {
                    throw IllegalStateException("Could not commit public subscription")
                }
                ManagedSubscriptionUpdate.recordStoredContent(id, feedDigest)
                SubscriptionUpdater.updateLastUpdatedAndReschedule(appContext, id)
                MessageHelper.sendMsg2UI(appContext, AppConfig.MSG_SERVERS_CHANGED, id)
                committed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                allSucceeded = false
                LogUtil.w(AppConfig.TAG, "Could not sync public subscription, group=$id", error)
            } finally {
                if (!committed) {
                    if (previousSubscription == null) MmkvManager.tryRemoveSubscription(id)
                    else MmkvManager.finalizeManagedImport(id, previousProfiles, commit = false)
                }
            }
        }
        if (allSucceeded) {
            MmkvManager.decodeSubsList().filter {
                publicGlobalIdForGroup(it) != null && it !in expectedIds
            }.forEach { staleId -> if (!MmkvManager.tryRemoveSubscription(staleId)) allSucceeded = false }
            if (allSucceeded) MmkvManager.encodeSettings(CONTENT_KEY, digest)
        }
        allSucceeded
    }
}
