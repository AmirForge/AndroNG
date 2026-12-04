package com.v2ray.ang.handler

import android.content.Context
import android.net.Network
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.main.QuickAetherProfile
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object ManagedSubscriptionUpdate {
    val lock = Mutex()

    /** Older subscription links decoded an omitted fragment flag as false. */
    internal fun applyAetherDefaults(profile: ProfileItem): ProfileItem {
        if (!handles(profile.subscriptionId) || profile.configType != EConfigType.AETHER ||
            profile.aetherSubscriptionDefaultsApplied == true || !profile.aetherCommand.isNullOrBlank()
        ) return profile
        val legacyMissingFragment = profile.aetherSubscriptionDefaultsApplied == null &&
            profile.aetherFragment == false && profile.aetherFragmentSize.isNullOrBlank() &&
            profile.aetherFragmentDelay.isNullOrBlank()
        return profile.copy(
            aetherSubscriptionDefaultsApplied = true,
            finalMask = profile.finalMask ?: AppConfig.AETHER_DEFAULT_FINAL_MASK,
            aetherFragment = if (legacyMissingFragment) true else profile.aetherFragment ?: true,
            aetherFragmentSize = profile.aetherFragmentSize ?: "96-128",
            aetherFragmentDelay = profile.aetherFragmentDelay ?: "1-3",
        )
    }

    fun handles(id: String): Boolean = id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID || proGroupNumber(id) > 0

    suspend fun refresh(context: Context, id: String, network: Network): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            val sub = MmkvManager.decodeSubscription(id) ?: return@withContext true
            if (!sub.enabled) return@withContext true
            try {
                val repository = ControlPanelRepository(context.applicationContext, network)
                val content = if (id == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) {
                    repository.loadFreeConfigurationCancellable()
                } else {
                    val token = ProSubscriptionStore.tokenFor(id) ?: return@withContext true
                    repository.loadPro(token = token).content
                } ?: return@withContext false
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
                    if (MmkvManager.decodeSubscription(id)?.enabled != true) return@withContext true
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    committed = MmkvManager.finalizeManagedImport(id, previous, commit = true)
                    if (committed) {
                        MmkvManager.trySetSubscriptionUpdated(id, System.currentTimeMillis())
                        MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, id)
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
