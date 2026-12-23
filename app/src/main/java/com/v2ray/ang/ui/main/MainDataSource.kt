package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServerAffiliationInfo
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import kotlinx.coroutines.flow.Flow
import java.io.Closeable

interface MainDataSource : Closeable {
    val mainServiceEvent: Flow<MainServiceEvent>

    fun getSelectedSubscriptionId(): String
    fun setSelectedSubscriptionId(id: String)

    fun getSelectServer(): String?
    fun setSelectServer(guid: String)
    fun saveAutoSelectCard(winner: String, card: String?) = Unit
    fun autoSelectCard(winner: String): String? = null

    fun getConfirmRemove(): Boolean
    fun hasSeenHomeCoach(): Boolean = true
    fun markHomeCoachSeen(): Boolean = false
    fun usesHomeSetup(): Boolean = false
    fun readHomeSetupRoutes(): List<String>? = null
    fun saveHomeSetupRoutes(routes: List<String>): Boolean = false
    fun getAetherRouteRefresh(): com.v2ray.ang.core.AetherRouteRefresh? = null
    fun getManagedRouteRefreshSchedule(group: String): com.v2ray.ang.core.ManagedRouteRefreshSchedule? = null
    fun saveAetherRouteRefresh(value: com.v2ray.ang.core.AetherRouteRefresh): Boolean = false
    fun saveGroupRouteRefresh(group: String, revision: String, value: com.v2ray.ang.core.AetherRouteRefresh): Boolean =
        saveAetherRouteRefresh(value)
    fun getDoubleColumnDisplay(): Boolean
    fun isGroupAllDisplayEnabled(): Boolean

    fun getString(resId: Int): String
    fun getString(resId: Int, vararg formatArgs: Any): String

    /** The items of the string array [resId], as the app's language has them. */
    fun getStringArray(resId: Int): List<String>

    fun getSubscriptions(): List<SubscriptionCache>
    fun getSubscriptionItem(id: String): SubscriptionItem?
    fun rollbackProImport(previousGuids: Set<String>, removeGroup: Boolean): Boolean = false

    fun ensureProSubscription(): String? = null
    fun ensureProSubscription(groupId: String): String? = ensureProSubscription()
    fun ensureProSubscription(groupId: String, remarks: String): String? = ensureProSubscription(groupId)
    fun rollbackProImport(groupId: String, previousGuids: Set<String>, removeGroup: Boolean): Boolean =
        rollbackProImport(previousGuids, removeGroup)
    fun commitProImport(groupId: String, previousGuids: Set<String>): Boolean = previousGuids.isEmpty()

    fun finalizeFreeImport(previous: Set<String>, commit: Boolean): Boolean = false

    fun ensureFreeSubscription(): String?
    suspend fun importFreeProfiles(content: String, subscriptionId: String): Int

    fun getServerGuidList(groupId: String): List<String>
    fun readServerGroup(groupId: String): List<ServersCache> = getServerGuidList(groupId).mapNotNull { guid ->
        val profile = decodeServerConfig(guid) ?: return@mapNotNull null
        ServersCache(guid, profile.copy(), decodeAffiliationInfo(guid)?.testDelayMillis ?: 0L)
    }
    fun decodeServerConfig(guid: String): ProfileItem?
    fun decodeAffiliationInfo(guid: String): ServerAffiliationInfo?

    /**
     * v2meda: moves the profile [fromGuid] names to where the one [toGuid] names stands in the stored list of [groupId];
     * false when the storage refused it, which leaves the list as it was.
     */
    fun moveServer(groupId: String, fromGuid: String, toGuid: String): Boolean

    /** v2meda: removes the profile [guid] names; false when the storage refused it, which leaves the profile as it was. */
    fun removeServer(guid: String): Boolean
    fun removeAllServer(): Int
    fun removeInvalidServerByGuid(guid: String): Int
    fun removeInvalidServersInGroup(groupId: String): Int

    fun clearAllTestDelayResults(guids: List<String>)
    fun sortByTestResultsForSub(subId: String)
    fun getSubsList(): List<String>

    suspend fun importBatchConfig(
        server: String?,
        subscriptionId: String,
        updateUI: Boolean
    ): Pair<Int, Int>

    fun updateConfigViaSubAll(): SubscriptionUpdateResult
    fun updateConfigViaSub(subscriptionCache: SubscriptionCache): SubscriptionUpdateResult
    fun updateConfigViaSubDirect(subscriptionCache: SubscriptionCache, network: android.net.Network): SubscriptionUpdateResult =
        updateConfigViaSub(subscriptionCache)

    fun shareNonCustomConfigsToClipboard(guids: List<String>): Int
    fun share2QRCode(guid: String): android.graphics.Bitmap?
    fun share2Clipboard(guid: String): Boolean

    fun sendMsg2Service(msgId: Int, content: String)

    /**
     * Asks the service for its state. A running service answers through [mainServiceEvent] itself;
     * when nothing acknowledges the question, [MainServiceEvent.StateNotRunning] is emitted instead.
     */
    fun queryServiceState()
    fun sendMsg2TestService(msg: TestServiceMessage, requestId: String? = null)
    fun cancelAllPing()
    fun testCurrentServerRealPing(requestId: String)

    fun syncSubscriptions()
    fun initAssets()
    fun saveDiagnosticProfiles(profiles: Map<String, ProfileItem>, ready: List<String>): Boolean = false
    fun saveConverterProfiles(target: String, profiles: Map<String, ProfileItem>): Boolean = false
    fun converterSubscriptionId(): String = "_andromeda_my_star"
    fun getDiagnosticOutRules(): List<DiagnosticOutRuleChoice> = emptyList()
    fun getDiagnosticOutRule(guid: String): ProfileItem? = decodeServerConfig(guid)?.takeUnless {
        it.configType == com.v2ray.ang.enums.EConfigType.AETHER
    }
}
