package com.v2ray.ang.ui.main

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.AetherRouteDiagnostics
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServerAffiliationInfo
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.extension.serializable
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionUpdater
import com.v2ray.ang.handler.publicGlobalIdForGroup
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.Serializable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

internal fun orderMainSubscriptions(subscriptions: List<SubscriptionCache>, star: String?): List<SubscriptionCache> =
    subscriptions.sortedBy { item ->
        val publicId = com.v2ray.ang.handler.publicGlobalIdForGroup(item.guid)
        when {
            item.guid == AppConfig.DEFAULT_SUBSCRIPTION_ID -> 0
            item.guid.isEmpty() -> 1
            item.guid == AppConfig.ANDROMEDA_SUBSCRIPTION_ID -> 2
            publicId == "shared-decoy222" -> 3
            publicId != null -> 4
            item.guid == star || item.subscription.remarks == "my star" -> 6
            else -> 5
        }
    }

class MainRepository(
    private val app: AngApplication
) : MainDataSource {
    override fun getDiagnosticOutRules(): List<DiagnosticOutRuleChoice> =
        MmkvManager.decodeAllServerList().mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (getDiagnosticOutRule(guid) != null) DiagnosticOutRuleChoice(guid, profile.remarks) else null
        }

    override fun getDiagnosticOutRule(guid: String): ProfileItem? {
        val profile = MmkvManager.decodeServerConfig(guid) ?: return null
        val outbound = diagnosticOutRule(
            com.v2ray.ang.dto.entities.ProfileEntry(guid, profile),
            SettingsManager::findProfileEntryViaRemarks,
        ) ?: return null
        if (!com.v2ray.ang.core.AetherExit.takesAsNode(outbound) || outbound.aetherEmbeddedOutrole != null ||
            outbound.server.isNullOrBlank() || outbound.remarks.isBlank()) return null
        val valid = runCatching {
                com.v2ray.ang.core.CoreOutboundBuilder.outroleOutboundOf(
                    com.v2ray.ang.core.CoreOutboundBuilder.convert(outbound)
                ) is com.v2ray.ang.core.ExitNodeOutbound.Built
            }.getOrDefault(false)
        return outbound.takeIf { valid }
    }

    override fun saveDiagnosticProfiles(profiles: Map<String, ProfileItem>, ready: List<String>): Boolean {
        val previous = MmkvManager.decodeSubscription(AETHER_DIAGNOSTIC_GROUP)
        val group = SubscriptionItem(remarks = getString(R.string.aether_build_configs), autoUpdate = false)
        if (MmkvManager.tryEncodeSubscription(AETHER_DIAGNOSTIC_GROUP, group) == null) return false
        return try {
            MmkvManager.saveServerProfiles(profiles, emptyMap(), AETHER_DIAGNOSTIC_GROUP, append = false)
            profiles.keys.forEach { MmkvManager.encodeServerTestDelayMillis(it, if (it in ready) 0L else -1L) }
            true
        } catch (error: Exception) {
            if (previous == null) MmkvManager.tryRemoveSubscription(AETHER_DIAGNOSTIC_GROUP)
            else MmkvManager.tryEncodeSubscription(AETHER_DIAGNOSTIC_GROUP, previous)
            LogUtil.e(AppConfig.TAG, "Failed to save diagnostic profiles", error)
            false
        }
    }

    override fun converterSubscriptionId(): String {
        val fixedId = super.converterSubscriptionId()
        if (MmkvManager.decodeSubscription(fixedId) != null) return fixedId
        val legacy = MmkvManager.decodeSubscriptions().filter { candidate ->
            val subscription = candidate.subscription
            if (subscription.remarks != "my star" || subscription.url.isNotBlank() || subscription.autoUpdate) {
                return@filter false
            }
            val profiles = MmkvManager.decodeServerList(candidate.guid)
            profiles.isNotEmpty() && profiles.all {
                MmkvManager.decodeServerConfig(it)?.aetherEmbeddedOutrole != null
            }
        }
        return legacy.singleOrNull()?.guid ?: fixedId
    }

    override fun saveConverterProfiles(target: String, profiles: Map<String, ProfileItem>): Boolean {
        if (profiles.isEmpty()) return false
        val previous = MmkvManager.decodeSubscription(target)
        val group = SubscriptionItem(remarks = "my star", autoUpdate = false)
        if (MmkvManager.tryEncodeSubscription(target, group) == null) return false
        return try {
            // The profile index prepends each input, so feed it in reverse to preserve source order.
            val ordered = profiles.entries.toList().asReversed().associate { it.key to it.value }
            MmkvManager.saveServerProfiles(ordered, emptyMap(), target, append = false)
            true
        } catch (error: Exception) {
            if (previous == null) MmkvManager.tryRemoveSubscription(target)
            else MmkvManager.tryEncodeSubscription(target, previous)
            LogUtil.e(AppConfig.TAG, "Failed to save converted subscription", error)
            false
        }
    }

    private val localizedContext: Context
        get() = AppLocaleManager.localizedContext(app)

    private val closed = AtomicBoolean(false)

    // Probe results are finite and must remain lossless until the ViewModel coalesces them.
    private val mainServiceEventChannel = Channel<MainServiceEvent>(Channel.UNLIMITED)

    override val mainServiceEvent: Flow<MainServiceEvent> = mainServiceEventChannel.receiveAsFlow()

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val safeIntent = intent ?: return
            val requestId = safeIntent.getStringExtra(MessageHelper.EXTRA_REQUEST_ID).orEmpty()
            val event = when (safeIntent.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING -> MainServiceEvent.StateRunning(safeIntent.serializable("content"))
                AppConfig.MSG_STATE_NOT_RUNNING -> MainServiceEvent.StateNotRunning
                AppConfig.MSG_STATE_START_SUCCESS -> MainServiceEvent.StateStartSuccess(safeIntent.serializable("content"))
                AppConfig.MSG_STATE_START_FAILURE -> MainServiceEvent.StateStartFailure(
                    safeIntent.getStringExtra("content")
                )
                AppConfig.MSG_STATE_CONNECTING -> MainServiceEvent.StateConnecting(safeIntent.getStringExtra("content").orEmpty())

                AppConfig.MSG_STATE_STOP_SUCCESS -> MainServiceEvent.StateStopSuccess
                AppConfig.MSG_AETHER_CARD_REFRESH_RESULT ->
                    MainServiceEvent.CardRefreshResult(safeIntent.serializable<Boolean>("content") == true)
                AppConfig.MSG_AETHER_ROUTE_DIAGNOSTICS -> when (val payload = safeIntent.serializable<Serializable>("content")) {
                    is AetherRouteDiagnostics -> MainServiceEvent.RouteDiagnostics(payload)
                    "" -> MainServiceEvent.RouteDiagnostics(null)
                    else -> null
                }
                AppConfig.MSG_MEASURE_DELAY_STARTED -> MainServiceEvent.MeasureDelayStarted(requestId)
                AppConfig.MSG_MEASURE_DELAY_RESULT -> safeIntent
                    .serializable<ConnectionTestResult>("content")
                    ?.let { MainServiceEvent.MeasureDelayResult(it, requestId) }
                AppConfig.MSG_MEASURE_DELAY_CANCEL -> MainServiceEvent.MeasureDelayCancelled(requestId)

                AppConfig.MSG_MEASURE_CONFIG_SUCCESS -> safeIntent
                    .serializable<RealPingResult>("content")
                    ?.let { MainServiceEvent.MeasureConfigSuccess(it, requestId) }
                AppConfig.MSG_MEASURE_CONFIG_NOTIFY -> MainServiceEvent.MeasureConfigNotify(
                    safeIntent.getStringExtra("content").orEmpty(), requestId
                )

                AppConfig.MSG_MEASURE_CONFIG_FINISH -> MainServiceEvent.MeasureConfigFinish(
                    requestId
                )
                AppConfig.MSG_MEASURE_CONFIG_CANCEL -> MainServiceEvent.MeasureConfigCancelled(requestId)
                AppConfig.MSG_SERVERS_CHANGED -> MainServiceEvent.ServersChanged
                AppConfig.MSG_MANAGED_RADAR_RESULT -> safeIntent.getStringExtra("content")
                    ?.lineSequence()?.filter(String::isNotBlank)?.toList()?.let { MainServiceEvent.ManagedRadarResult(it, requestId) }

                else -> null
            }
            event?.let { mainServiceEventChannel.trySend(it) }
        }
    }

    init {
        ContextCompat.registerReceiver(
            app,
            serviceReceiver,
            IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            Utils.receiverFlags()
        )
        MessageHelper.sendMsg2Service(app, AppConfig.MSG_REGISTER_CLIENT, "")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            MessageHelper.sendMsg2Service(app, AppConfig.MSG_UNREGISTER_CLIENT, "")
        }.onFailure {
            LogUtil.e(AppConfig.TAG, "Failed to unregister service client", it)
        }
        runCatching {
            app.unregisterReceiver(serviceReceiver)
        }.onFailure {
            LogUtil.e(AppConfig.TAG, "Failed to unregister main service receiver", it)
        }
        mainServiceEventChannel.close()
    }

    override fun getSelectedSubscriptionId(): String =
        MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()

    override fun setSelectedSubscriptionId(id: String) {
        MmkvManager.encodeSettings(AppConfig.CACHE_SUBSCRIPTION_ID, id)
    }

    override fun getSelectServer(): String? = MmkvManager.getSelectServer()

    override fun setSelectServer(guid: String) {
        saveAutoSelectCard(guid, null)
        MmkvManager.setSelectServer(guid)
    }

    override fun saveAutoSelectCard(winner: String, card: String?) {
        MmkvManager.encodeSettings("active_auto_select_card", card?.let { "$winner|$it" })
    }

    override fun autoSelectCard(winner: String): String? =
        MmkvManager.decodeSettingsString("active_auto_select_card")
            ?.takeIf { it.substringBefore('|') == winner }
            ?.substringAfter('|')
            ?.takeIf { it.startsWith("_andro_all_preview:") }

    override fun getAetherRouteRefresh(): com.v2ray.ang.core.AetherRouteRefresh =
        com.v2ray.ang.core.AetherRouteRefresh.read()

    override fun getManagedRouteRefreshSchedule(group: String): com.v2ray.ang.core.ManagedRouteRefreshSchedule? =
        com.v2ray.ang.core.AetherRouteRefresh.groupSchedule(group)

    override fun saveGroupRouteRefresh(group: String, revision: String, value: com.v2ray.ang.core.AetherRouteRefresh): Boolean =
        com.v2ray.ang.core.AetherRouteRefresh.writeChoice(group, revision, value)

    override fun saveAetherRouteRefresh(value: com.v2ray.ang.core.AetherRouteRefresh): Boolean =
        com.v2ray.ang.core.AetherRouteRefresh.write(value)

    override fun getConfirmRemove(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_CONFIRM_REMOVE, false)

    private val homeCoachMarker: File
        get() = File(app.noBackupFilesDir, "home_connection_coach_seen_v2")

    private val homeSetupRoutes: android.util.AtomicFile
        get() = android.util.AtomicFile(File(app.noBackupFilesDir, "home_aether_setup_v1"))

    override fun usesHomeSetup(): Boolean = true

    override fun readHomeSetupRoutes(): List<String>? = try {
        homeSetupRoutes.readFully().toString(Charsets.UTF_8).lineSequence().filter(String::isNotBlank).toList()
    } catch (_: java.io.FileNotFoundException) {
        null
    } catch (error: IOException) {
        LogUtil.w(AppConfig.TAG, "Failed to read first-run preparation", error)
        null
    }

    override fun saveHomeSetupRoutes(routes: List<String>): Boolean {
        val file = homeSetupRoutes
        val stream = try {
            file.startWrite()
        } catch (error: IOException) {
            LogUtil.w(AppConfig.TAG, "Failed to open first-run preparation file", error)
            return false
        }
        return try {
            stream.write(routes.joinToString("\n").toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
            true
        } catch (error: IOException) {
            file.failWrite(stream)
            LogUtil.w(AppConfig.TAG, "Failed to save first-run preparation", error)
            false
        }
    }

    override fun hasSeenHomeCoach(): Boolean = homeCoachMarker.isFile

    override fun markHomeCoachSeen(): Boolean = try {
        val marker = homeCoachMarker
        marker.createNewFile() || marker.isFile
    } catch (error: IOException) {
        LogUtil.w(AppConfig.TAG, "Failed to write home guide marker", error)
        false
    }

    override fun getDoubleColumnDisplay(): Boolean = false

    override fun isGroupAllDisplayEnabled(): Boolean = false

    override fun getString(resId: Int): String = localizedContext.getString(resId)

    override fun getString(resId: Int, vararg formatArgs: Any): String =
        localizedContext.getString(resId, *formatArgs)

    override fun getStringArray(resId: Int): List<String> = localizedContext.resources.getStringArray(resId).toList()

    override fun getSubscriptions(): List<SubscriptionCache> {
        val result = mutableListOf<SubscriptionCache>()
        if (isGroupAllDisplayEnabled()) {
            result += SubscriptionCache(
                guid = "",
                subscription = SubscriptionItem().apply {
                    remarks = localizedContext.getString(R.string.filter_config_all)
                }
            )
        }
        val subscriptions = MmkvManager.decodeSubscriptions()
        val hasFreeParent = subscriptions.any { it.guid == AppConfig.ANDROMEDA_SUBSCRIPTION_ID }
        result += subscriptions.filter {
            (hasFreeParent || publicGlobalIdForGroup(it.guid) == null) &&
                !MmkvManager.decodeSettingsBool(pendingProEndpointsKey(it.guid))
        }
        return orderMainSubscriptions(result, converterSubscriptionId())
    }

    override fun getSubscriptionItem(id: String): SubscriptionItem? =
        MmkvManager.decodeSubscription(id)

    override fun getServerGuidList(groupId: String): List<String> =
        if (groupId.isEmpty()) {
            MmkvManager.decodeAllServerList()
        } else {
            MmkvManager.decodeServerList(groupId)
        }

    override fun decodeServerConfig(guid: String): ProfileItem? =
        MmkvManager.decodeServerConfig(guid)

    override fun readServerGroup(groupId: String) = MmkvManager.readServerGroup(groupId).filter {
        !MmkvManager.decodeSettingsBool(pendingProEndpointsKey(it.profile.subscriptionId))
    }

    override fun decodeAffiliationInfo(guid: String): ServerAffiliationInfo? =
        MmkvManager.decodeServerAffiliationInfo(guid)

    override fun moveServer(groupId: String, fromGuid: String, toGuid: String) =
        MmkvManager.tryMoveServer(groupId, fromGuid, toGuid)

    override fun removeServer(guid: String) = MmkvManager.tryRemoveServer(guid)

    override fun removeAllServer(): Int = MmkvManager.removeAllServer()

    override fun removeInvalidServerByGuid(guid: String): Int =
        MmkvManager.removeInvalidServer(guid)

    override fun removeInvalidServersInGroup(groupId: String): Int =
        if (groupId.isEmpty()) {
            MmkvManager.removeInvalidServer("")
        } else {
            getServerGuidList(groupId).sumOf(::removeInvalidServerByGuid)
        }

    override fun clearAllTestDelayResults(guids: List<String>) =
        MmkvManager.clearAllTestDelayResults(guids)

    override fun sortByTestResultsForSub(subId: String) {
        AngConfigManager.sortByTestResultsForSub(subId)
    }

    override fun getSubsList(): List<String> = MmkvManager.decodeSubsList()

    override suspend fun importBatchConfig(
        server: String?,
        subscriptionId: String,
        updateUI: Boolean
    ): Pair<Int, Int> = AngConfigManager.importBatchConfig(server, subscriptionId, updateUI)

    override fun rollbackProImport(previousGuids: Set<String>, removeGroup: Boolean): Boolean {
        if (removeGroup) return MmkvManager.tryRemoveSubscription(AppConfig.PRO_SUBSCRIPTION_ID)
        return MmkvManager.decodeServerList(AppConfig.PRO_SUBSCRIPTION_ID).filterNot(previousGuids::contains)
            .map(MmkvManager::tryRemoveServer).all { it }
    }

    override fun ensureProSubscription(): String? = ensureProSubscription(AppConfig.PRO_SUBSCRIPTION_ID)

    override fun ensureProSubscription(groupId: String): String? = MmkvManager.tryEncodeSubscription(
        groupId,
        (MmkvManager.decodeSubscription(groupId) ?: SubscriptionItem()).copy(
            remarks = "Andromeda ${com.v2ray.ang.handler.proGroupNumber(groupId)}",
            url = "",
            autoUpdate = true,
            updateInterval = com.v2ray.ang.handler.SubscriptionUpdater.UPDATE_INTERVAL_MINUTES,
        ),
    )

    override fun ensureProSubscription(groupId: String, remarks: String): String? = MmkvManager.tryEncodeSubscription(
        groupId,
        (MmkvManager.decodeSubscription(groupId) ?: SubscriptionItem()).copy(
            remarks = remarks.trim().ifBlank { "Andromeda ${com.v2ray.ang.handler.proGroupNumber(groupId)}" },
            url = "",
            autoUpdate = true,
            updateInterval = com.v2ray.ang.handler.SubscriptionUpdater.UPDATE_INTERVAL_MINUTES,
        ),
    )

    override fun rollbackProImport(groupId: String, previousGuids: Set<String>, removeGroup: Boolean): Boolean =
        if (removeGroup) MmkvManager.tryRemoveSubscription(groupId)
        else MmkvManager.finalizeManagedImport(groupId, previousGuids, commit = false)

    override fun commitProImport(groupId: String, previousGuids: Set<String>): Boolean =
        MmkvManager.finalizeManagedImport(groupId, previousGuids, commit = true)

    override fun finalizeFreeImport(previous: Set<String>, commit: Boolean): Boolean =
        MmkvManager.finalizeFreeImport(previous, commit)

    override fun ensureFreeSubscription(): String? = MmkvManager.tryEncodeSubscription(
        AppConfig.ANDROMEDA_SUBSCRIPTION_ID,
        SubscriptionItem(remarks = "free", url = "", autoUpdate = true,
            updateInterval = com.v2ray.ang.handler.SubscriptionUpdater.UPDATE_INTERVAL_MINUTES),
    )

    override suspend fun importFreeProfiles(content: String, subscriptionId: String): Int =
        AngConfigManager.importProfilesOnly(content, subscriptionId)

    override fun updateConfigViaSubAll(): SubscriptionUpdateResult =
        AngConfigManager.updateConfigViaSubAll()

    override fun updateConfigViaSub(subscriptionCache: SubscriptionCache): SubscriptionUpdateResult =
        AngConfigManager.updateConfigViaSub(subscriptionCache)

    override fun updateConfigViaSubDirect(subscriptionCache: SubscriptionCache, network: android.net.Network): SubscriptionUpdateResult =
        AngConfigManager.updateConfigViaSub(subscriptionCache, network)

    override fun shareNonCustomConfigsToClipboard(guids: List<String>): Int =
        AngConfigManager.shareNonCustomConfigsToClipboard(app, guids)

    override fun share2QRCode(guid: String): android.graphics.Bitmap? =
        AngConfigManager.share2QRCode(guid)

    override fun share2Clipboard(guid: String): Boolean =
        AngConfigManager.share2Clipboard(app, guid) == 0

    override fun sendMsg2Service(msgId: Int, content: String) =
        MessageHelper.sendMsg2Service(app, msgId, content)

    override fun sendMsg2TestService(msg: TestServiceMessage, requestId: String?) =
        MessageHelper.sendMsg2TestService(app, msg, requestId)

    override fun cancelAllPing() {
        sendMsg2TestService(
            TestServiceMessage(key = AppConfig.MSG_MEASURE_CONFIG_CANCEL)
        )
    }

    override fun queryServiceState() {
        // The daemon cannot report its own death, so what the screen shows is only as good as the last
        // message. Only the daemon's receiver takes this broadcast: no acknowledgement means no service.
        MessageHelper.sendMsg2ServiceForResult(app, AppConfig.MSG_REGISTER_CLIENT, "") { acknowledged ->
            MainServiceEvent.forStateQuery(acknowledged)?.let { mainServiceEventChannel.trySend(it) }
        }
    }

    override fun testCurrentServerRealPing(requestId: String) {
        MessageHelper.sendMsg2ServiceForResult(app, AppConfig.MSG_MEASURE_DELAY, requestId) { handled ->
            if (!handled) mainServiceEventChannel.trySend(MainServiceEvent.MeasureDelayCancelled(requestId))
            // Only the daemon takes this message as well, so a test nobody took found no service either.
            MainServiceEvent.forStateQuery(handled)?.let { mainServiceEventChannel.trySend(it) }
        }
    }

    override fun syncSubscriptions() {
        SubscriptionUpdater.sync(app)
    }

    override fun initAssets() {
        SettingsManager.initAssets(app, app.assets)
    }
}
