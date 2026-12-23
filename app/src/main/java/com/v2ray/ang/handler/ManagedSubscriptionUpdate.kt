package com.v2ray.ang.handler

import android.content.Context
import android.net.Network
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.main.QuickAetherProfile
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object ManagedSubscriptionUpdate {
    val lock = Mutex()

    internal fun contentDigest(content: String): String = MessageDigest.getInstance("SHA-256")
        .digest(AetherSetupLink.contentForComparison(content).toByteArray())
        .joinToString("") { "%02x".format(it) }

    internal fun matchesStoredContent(groupId: String, digest: String): Boolean =
        MmkvManager.decodeSettingsString("managed_feed_digest:$groupId") == digest &&
            MmkvManager.decodeServerList(groupId).isNotEmpty()

    internal fun recordStoredContent(groupId: String, digest: String) {
        MmkvManager.encodeSettings("managed_feed_digest:$groupId", digest)
    }

    /** Older subscription links decoded an omitted fragment flag as false. */
    internal fun applyAetherDefaults(storedProfile: ProfileItem): ProfileItem {
        if (storedProfile.configType != EConfigType.AETHER) return storedProfile
        val mask = AppConfig.migrateAetherFinalMask(storedProfile.finalMask)
        val profile = if (mask == storedProfile.finalMask) storedProfile else storedProfile.copy(finalMask = mask)
        if (!handles(profile.subscriptionId) ||
            profile.aetherSubscriptionDefaultsApplied == true || !profile.aetherCommand.isNullOrBlank()
        ) return profile
        val legacyMissingFragment = profile.aetherSubscriptionDefaultsApplied == null &&
            profile.aetherFragment == false && profile.aetherFragmentSize.isNullOrBlank() &&
            profile.aetherFragmentDelay.isNullOrBlank()
        return profile.copy(
            aetherSubscriptionDefaultsApplied = true,
            finalMask = profile.finalMask ?: AppConfig.AETHER_DEFAULT_FINAL_MASK,
            aetherFragment = if (legacyMissingFragment) true else profile.aetherFragment ?: true,
            aetherFragmentSize = profile.aetherFragmentSize ?: AppConfig.AETHER_DEFAULT_FRAGMENT_SIZE,
            aetherFragmentDelay = profile.aetherFragmentDelay ?: AppConfig.AETHER_DEFAULT_FRAGMENT_DELAY,
        )
    }

    fun handles(id: String): Boolean = id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID ||
        publicGlobalIdForGroup(id) != null || proGroupNumber(id) > 0

    suspend fun refresh(context: Context, id: String, network: Network): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            val sub = MmkvManager.decodeSubscription(id) ?: return@withContext true
            if (!sub.enabled) return@withContext true
            try {
                val repository = ControlPanelRepository(context.applicationContext, network)
                val publicId = publicGlobalIdForGroup(id)
                if (publicId != null && MmkvManager.decodeSubscription(AppConfig.ANDROMEDA_SUBSCRIPTION_ID) == null) {
                    return@withContext true
                }
                val token = if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID || publicId != null) null
                    else ProSubscriptionStore.tokenFor(id) ?: return@withContext true
                val pro = token?.let { repository.loadPro(token = it) }
                val customId = proCustomIdForGroup(id)
                if (customId == "shared-decoy222" && pro != null &&
                    pro.customSubscriptions.none { it.id == customId } && ProSubscriptionStore.tokenFor(id) == token
                ) {
                    if (!MmkvManager.tryRemoveSubscription(id)) return@withContext false
                    ProSubscriptionStore.removeGroup(id)
                    MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, id)
                    return@withContext true
                }
                val publicFeeds = if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) repository.loadGlobalSubscriptions() else null
                val freeContent = if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) repository.loadFreeConfigurationCancellable() else null
                if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID && freeContent.isNullOrBlank()) {
                    PublicSubscriptionSync.apply(context, publicFeeds.orEmpty())
                    return@withContext true
                }
                val publicFeed = publicId?.let { key -> repository.loadGlobalSubscriptions().firstOrNull { it.id == key } }
                if (publicId != null && publicFeed == null) {
                    if (!MmkvManager.tryRemoveSubscription(id)) return@withContext false
                    MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, id)
                    return@withContext true
                }
                val content = (if (publicId != null) {
                    publicFeed?.content
                } else if (token == null) freeContent else if (customId == null) {
                    pro?.content
                } else {
                    pro?.customSubscriptions?.firstOrNull { it.id == customId }?.content
                })
                    ?: return@withContext false
                val digest = contentDigest(content)
                suspend fun finishRefresh() {
                    ManagedConnectionPolicy.saveFromSubscription(id, pro?.connectionPolicy)
                    MmkvManager.trySetSubscriptionUpdated(id, System.currentTimeMillis())
                    MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, id)
                    if (token != null && customId == null) {
                        pro?.let { ProCustomSubscriptionSync.apply(context, id, token, it.customSubscriptions) }
                    }
                    if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) {
                        publicFeeds?.let { PublicSubscriptionSync.apply(context, it) }
                    }
                }
                if (matchesStoredContent(id, digest)) {
                    finishRefresh()
                    return@withContext true
                }
                val (setup, ordinary) = AetherSetupLink.splitImport(content)
                val previous = MmkvManager.decodeServerList(id).toSet()
                var committed = false
                try {
                    if (setup.isNotEmpty()) {
                        val existing = previous.mapNotNull(MmkvManager::decodeServerConfig)
                        if (!QuickAetherProfile(context, allowVpnDisconnect = false).stageSubscriptionLinks(setup, id, existing)) {
                            return@withContext false
                        }
                    }
                    val regular = if (ordinary.isBlank()) 0 else AngConfigManager.importProfilesOnly(ordinary, id)
                    if (ordinary.isNotBlank() && regular == 0) return@withContext false
                    if (MmkvManager.decodeSubscription(id)?.enabled != true ||
                        token != null && ProSubscriptionStore.tokenFor(id) != token
                    ) return@withContext true
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    committed = MmkvManager.finalizeManagedImport(id, previous, commit = true)
                    if (committed) {
                        recordStoredContent(id, digest)
                        finishRefresh()
                    }
                    committed
                } finally {
                    if (!committed) withContext(NonCancellable + Dispatchers.IO) {
                        MmkvManager.finalizeManagedImport(id, previous, commit = false)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Managed subscription background refresh failed, group=$id", HttpUtil.privateDownloadError(error))
                false
            }
        }
    }
}
