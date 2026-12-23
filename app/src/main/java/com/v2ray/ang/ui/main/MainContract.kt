package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.AetherRouteDiagnostics
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.handler.ControlPanelContent
import androidx.annotation.StringRes
import kotlin.time.TimeMark

/** Locale-neutral state formatted only when it reaches the main UI. */
sealed interface MainStatus {
    data object Disconnected : MainStatus
    data object Connected : MainStatus

    /** Running, but the profile is still bringing its tunnel up; the daemon supplies the text. */
    data class Connecting(val message: String) : MainStatus
    data object Testing : MainStatus
    data class TestProgress(val progress: String) : MainStatus
    data class ConnectionTest(val result: ConnectionTestResult, val aetherDisplayDelay: Long? = null) : MainStatus
}

enum class HomeSetup { CHECKING, CHOOSE_CONFIG, GUIDE, READY }

/**
 * Main UI state
 */
data class MainUiState(
    val groups: List<GroupMapItem> = emptyList(),
    val searchQuery: String = "",
    val selectedGroupId: String = "",
    val selectedGuid: String? = null,
    val isRunning: Boolean = false,
    val connectedProfile: com.v2ray.ang.dto.ConnectedProfile? = null,
    val routeRefresh: com.v2ray.ang.core.AetherRouteRefresh = com.v2ray.ang.core.AetherRouteRefresh(),
    val managedRouteRefreshSchedules: Map<String, com.v2ray.ang.core.ManagedRouteRefreshSchedule> = emptyMap(),
    val decoyUnsupported: Boolean = false,
    val dnsBridgeEnabled: Boolean = false,
    val dnsBridgeLoading: Boolean = false,
    val dnsBridgeEngines: List<com.v2ray.ang.core.soar.DnsTunnelEngine> = emptyList(),
    val dnsBridgeEngine: com.v2ray.ang.core.soar.DnsTunnelEngine? = null,
    val dnsBridgeResolverCount: Int = 0,
    val dnsConnectionPhase: String = "idle",
    val dnsConnectionAttempt: Int = 0,
    val dnsConnectionTotal: Int = 0,
    val isTesting: Boolean = false,
    val status: MainStatus = MainStatus.Disconnected,
    val locateTarget: LocateTarget? = null,
    val confirmRemove: Boolean = false,
    val doubleColumnDisplay: Boolean = false,
    val shareQRCodeBitmap: android.graphics.Bitmap? = null,
    /**
     * v2meda: a move of a profile the storage refused, still to be told, by a number of its own, so that a refusal set
     * again right after the last one was told is told too; null when none, see [MainAction.MoveRefusalShown].
     */
    val moveRefusal: Int? = null,
    val andromedaOpen: Boolean = false,
    val pendingExternalImport: String? = null,
    val isPro: Boolean = false,
    val proDialog: Boolean = false,
    val proBusy: Boolean = false,
    val proError: Int? = null,
    val proBlockedUntil: Long = 0,
    val usageOpen: Boolean = false,
    val proInfoGroup: String? = null,
    val decoyDailyUsage: Map<String, com.v2ray.ang.handler.DecoyDailyUsage> = emptyMap(),
    val usageGroup: String? = null,
    val usageLoading: Boolean = false,
    val diagnosticDialog: Boolean = false,
    val converter: ConverterState? = null,
    val headerUpdateUrl: String? = null,
    val liveSubscriptionStatus: Map<String, com.v2ray.ang.dto.entities.SubscriptionUsageInfo> = emptyMap(),
    val diagnosticLoading: Boolean = false,
    val diagnosticOutRules: List<DiagnosticOutRuleChoice> = emptyList(),
    val usageReport: com.v2ray.ang.handler.SubscriptionUsageReport? = null,
    val testProgress: AetherProgress? = null,
    val aetherProgress: AetherProgress? = null,
    val refreshingAllEndpoints: Boolean = false,
    val refreshingAetherGuid: String? = null,
    val rebuildingAether: Boolean = false,
    val startingAutoSelectGuid: String? = null,
    val connectedCardGuid: String? = null,
    val aetherConnectionRequest: String? = null,
    val controlPanel: ControlPanelContent = ControlPanelContent(),
    val endpointRefreshResults: Map<String, Boolean> = emptyMap(),
    val starredTestGuids: Map<String, Set<String>> = emptyMap(),
    val aetherRouteDiagnostics: AetherRouteDiagnostics? = null,
    val directNetworkDiagnostics: AetherRouteDiagnostics? = null,
    val showHomeCoach: Boolean = false,
    val homeSetup: HomeSetup = HomeSetup.CHECKING,
    val homeFreeImportError: Int? = null,
) {
    val isCreatingAether: Boolean get() = aetherProgress != null
    val canStartConnection: Boolean get() = homeSetup == HomeSetup.READY
    val isDnsConnectionActive: Boolean get() = when (dnsConnectionPhase) {
        "starting", "checking", "discovery", "connected" -> true
        else -> false
    }
    val dnsPingBlocked: Boolean get() = dnsBridgeEnabled || isDnsConnectionActive
    val routeRefreshGroup: String get() = connectedProfile?.groupId ?: selectedGroupId
    fun effectiveRouteRefresh(group: String = routeRefreshGroup): com.v2ray.ang.core.AetherRouteRefresh =
        managedRouteRefreshSchedules[group]?.applyTo(routeRefresh) ?: routeRefresh
}

data class AetherProgress(
    @StringRes val message: Int,
    val startedAt: TimeMark,
)

/**
 * All possible user interaction intents
 */
sealed interface MainAction {
    data object GalaxyTapped : MainAction
    data object DismissAndromeda : MainAction
    data class StageExternalImport(val text: String) : MainAction
    data object ConfirmExternalImport : MainAction
    data object DismissExternalImport : MainAction
    data object Initialize : MainAction

    /** The screen became visible: what it shows of the service may be out of date. */
    data object RefreshServiceState : MainAction
    data object RefreshControlPanel : MainAction
    data object DismissHomeCoach : MainAction
    data object BuyProCode : MainAction
    data object OpenProSubscription : MainAction
    data object OpenUsageReport : MainAction
    data class OpenUsageReportForGroup(val id: String) : MainAction
    data class OpenProInfo(val id: String) : MainAction
    data object CloseProInfo : MainAction
    data object CloseUsageReport : MainAction
    data class SelectUsageGroup(val id: String) : MainAction
    data object DismissProSubscription : MainAction
    data class SubmitProCode(val code: String) : MainAction
    data object CancelPreparation : MainAction
    data object ImportFreeConfiguration : MainAction
    data object BuildDiagnosticConfigs : MainAction
    data object StartConverter : MainAction
    data object CloseConverter : MainAction
    data class ConvertWith(val variantKey: String, val source: String, val subscription: Boolean) : MainAction
    data object DismissDiagnosticConfigs : MainAction
    data class BuildDiagnosticConfigsWithOutRule(val guid: String) : MainAction
    data class DismissControlPanelUpdate(val versionCode: Int) : MainAction
    data object RefreshGroups : MainAction
    data object ToggleService : MainAction
    data object TestCurrentServer : MainAction
    data object TestAllServers : MainAction
    data object TestRealAllServers : MainAction
    data object TestRealDelaysWithStars : MainAction
    data object CancelTesting : MainAction
    data object RemoveAllServers : MainAction
    data object RemoveDuplicateServers : MainAction
    data object RemoveInvalidServers : MainAction
    data object SortByTestResults : MainAction
    data object UpdateSubscriptions : MainAction
    data class UpdateGroupSubscription(val groupId: String) : MainAction
    data object ExportAll : MainAction

    data object ImportQRcode : MainAction
    data object ImportClipboard : MainAction
    data object ImportConfigLocal : MainAction
    data class ImportManually(val type: Int) : MainAction
    data object RestartService : MainAction
    data object LocateSelectedServer : MainAction

    data class SelectGroup(val groupId: String) : MainAction
    data class SelectServer(val guid: String) : MainAction
    data class StartAutomaticConnection(val guid: String) : MainAction
    data class RemoveServer(val guid: String) : MainAction

    /** v2meda: a drag moved the profile [fromGuid] names to where the one [toGuid] names stands in [groupId]. */
    data class MoveServer(val groupId: String, val fromGuid: String, val toGuid: String) : MainAction

    data class EditServer(val guid: String, val profile: com.v2ray.ang.dto.entities.ProfileItem) : MainAction
    data class Search(val query: String) : MainAction
    data class ShareQRCode(val guid: String) : MainAction
    data class ShareClipboard(val guid: String) : MainAction
    data class ShareFullContent(val guid: String) : MainAction
    data object DismissQRCodeDialog : MainAction
    data class OpenSubscriptionLink(val url: String) : MainAction
    data class OpenContact(val username: String) : MainAction

    data object RefreshAllAetherEndpoints : MainAction
    data class ScanAllAetherEndpoints(val mode: com.v2ray.ang.enums.AetherScanMode, val ipv6Only: Boolean = false) : MainAction
    data object RunHighestUpload : MainAction
    data object SwitchAetherRoute : MainAction
    data class EnableRouteRefresh(val enabled: Boolean) : MainAction
    data class SetDebugRouteRefreshTime(val hour: Int, val minute: Int) : MainAction
    data class ChangeRouteRefreshInterval(val steps: Int) : MainAction
    data class SetRadarIpv6Only(val enabled: Boolean) : MainAction
    data class SetDnsBridgeEnabled(val enabled: Boolean) : MainAction
    data class SelectDnsBridgeEngine(val engine: com.v2ray.ang.core.soar.DnsTunnelEngine) : MainAction
    data object CreateAetherProfile : MainAction
    data class RefreshAetherProfile(val guid: String, val rebuild: Boolean = false) : MainAction
    data class ConnectPreparedAether(val guid: String) : MainAction
    data object CancelPreparedAetherConnection : MainAction

    data class ImportBatchConfig(val configText: String) : MainAction

    data object LocateHandled : MainAction

    /** v2meda: the refusal of a move numbered [refusal], see [MainUiState.moveRefusal], was told. */
    data class MoveRefusalShown(val refusal: Int) : MainAction
}
