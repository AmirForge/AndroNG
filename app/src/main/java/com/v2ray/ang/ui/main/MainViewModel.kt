package com.v2ray.ang.ui.main

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherCardRefreshGuard
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.soar.bridgeProfile
import com.v2ray.ang.dto.AetherRouteDiagnostics
import com.v2ray.ang.dto.ConnectedProfile
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.core.ManagedRadarCommand
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.matchesPattern
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.handler.ProPayload
import com.v2ray.ang.handler.ProSubscriptionState
import com.v2ray.ang.handler.DecoyDailyQuota
import com.v2ray.ang.handler.ProSubscriptionStore
import com.v2ray.ang.handler.ProCustomSubscriptionSync
import com.v2ray.ang.handler.PublicSubscriptionSync
import com.v2ray.ang.handler.ManagedSubscriptionUpdate
import com.v2ray.ang.handler.SubscriptionUpdater
import com.v2ray.ang.handler.isProParentGroup
import com.v2ray.ang.handler.proGroupNumber
import com.v2ray.ang.handler.proParentGroupId
import com.v2ray.ang.handler.proCustomIdForGroup
import com.v2ray.ang.handler.publicGlobalIdForGroup
import com.v2ray.ang.handler.withSubscriptionNetwork
import com.v2ray.ang.handler.ProRequestException
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.ControlPanelRepository
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SubscriptionInfoParser
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.PatternSyntaxException
import kotlin.time.TimeSource

private fun applyTestDelayResults(
    servers: List<ServersCache>,
    updates: Map<String, Long>,
): List<ServersCache> = servers.map { server ->
    val delayMillis = updates[server.guid]
    if (delayMillis == null || delayMillis == server.testDelayMillis) {
        server
    } else {
        server.copy(testDelayMillis = delayMillis)
    }
}

private fun applyTestDelayResultsToRows(
    rows: List<ServerRowUiModel>,
    updates: Map<String, Long>,
): List<ServerRowUiModel> = rows.map { row ->
    val delayMillis = updates[row.guid]
    if (delayMillis == null || delayMillis == row.testDelayMillis) {
        row
    } else {
        row.copy(testDelayMillis = delayMillis)
    }
}

class MainViewModel(
    application: Application,
    private val dataSource: MainDataSource,
    private val quickAether: QuickAetherProfile = QuickAetherProfile(application),
    private val loadFreeConfig: suspend () -> String? = { ControlPanelRepository(application).loadFreeConfigurationCancellable() },
    private val aetherConnectTimeoutMillis: Long = 120_000L,
) : BaseViewModel(application) {

    /** One prepared profile awaiting foreground permission/start and the daemon's real readiness result. */
    private class PreparedAetherConnection(val guid: String) {
        var claimed = false
        var started = false
        val start = CompletableDeferred<Boolean>()
        val result = CompletableDeferred<Boolean>()
    }

    private var preparedAetherConnection: PreparedAetherConnection? = null
    private var aetherRefreshJob: Job? = null
    private var radarReply: Pair<String, CompletableDeferred<List<String>>>? = null
    private var homeSetupRoutes = emptyList<AetherScanResult>()
    private var importJob: Job? = null
    private var usageJob: Job? = null
    private val galaxyTapSequence = GalaxyTapSequence()

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
    private val preloadDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val controlPanelRepository = ControlPanelRepository(application)
    private val converterContext = application
    internal var proStore: ProSubscriptionState = ProSubscriptionStore
    internal var loadProConfigs: suspend (String?, String?) -> ProPayload = { code, token -> controlPanelRepository.loadPro(code, token) }
    private var controlPanelJob: Job? = null
    private var dismissedControlPanelVersion = 0
    private val routeRefreshChanges = Mutex()

    // ---------- UI state ----------
    private val _uiState = MutableStateFlow(
        MainUiState(
            selectedGroupId = dataSource.getSelectedSubscriptionId(),
            selectedGuid = dataSource.getSelectServer(),
            routeRefresh = dataSource.getAetherRouteRefresh() ?: com.v2ray.ang.core.AetherRouteRefresh(),
            confirmRemove = dataSource.getConfirmRemove(),
            doubleColumnDisplay = dataSource.getDoubleColumnDisplay()
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // ---------- Keyword filtering ----------
    private val keywordFilter: String get() = _uiState.value.searchQuery
    private var filterJob: Job? = null

    // ---------- Groups & cache ----------
    private val cacheMutex = Mutex()
    private val groupDataCache = mutableMapOf<String, List<ServersCache>>()
    private val groupUiFlows = ConcurrentHashMap<String, MutableStateFlow<ServerGroupUiState>>()
    private val groupServerFlows = ConcurrentHashMap<String, StateFlow<List<ServersCache>>>()
    private val groupLoadMutexes = ConcurrentHashMap<String, Mutex>()
    private val serverOrderPersistenceJobs = mutableMapOf<String, Job>()

    /**
     * v2meda: per group, the moves asked for and not stored yet, and the groups one of whose moves the storage refused,
     * see [moveServer]. Concurrent, as a move's job may end on the thread its store ended on, as under an unconfined
     * dispatcher.
     */
    private val unstoredMoves = ConcurrentHashMap<String, Int>()
    private val refusedMoveGroups: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** v2meda: the number the last refusal of a move to be told got, see [MainUiState.moveRefusal]. */
    private val moveRefusals = AtomicInteger()

    /**
     * v2meda: per group, the moves shown, and those settled, stored or refused, see [storeMove]. A reading of a group
     * taken before every move shown was settled is held back, see [updateGroupUi], and the group is shown anew once its
     * moves are, see [moveServer]; [groupsReadEarly] names the groups waiting for that. A move is shown, and a reading
     * shown or held back, under [groupShowLock], one at a time.
     */
    private val shownMoves = ConcurrentHashMap<String, Int>()
    private val settledMoves = ConcurrentHashMap<String, Int>()
    private val groupsReadEarly: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val groupShowLock = Any()

    /**
     * v2meda: per group, the number the last reading got, in the order the readings were taken, which the cached list,
     * written with it, is too, and the number of the reading shown last: a reading older than the one shown is not
     * shown over it, see [updateGroupUi].
     */
    private val readingNumbers = ConcurrentHashMap<String, Int>()
    private val shownReadings = ConcurrentHashMap<String, Int>()

    private var dnsBridgeCheckJob: Job? = null
    private var setupGroupJob: Job? = null
    private var preloadJob: Job? = null
    private var selectedGroupLoadJob: Job? = null
    private var connectionPolicySyncJob: Job? = null
    private var reloadJob: Job? = null
    private var testResultFlushJob: Job? = null
    private val pendingTestResults = linkedMapOf<String, Long>()

    private val testRequests = MainTestRequests()
    private var bulkTestJob: Job? = null

    private val initialPageReady = CompletableDeferred<Unit>()
    internal suspend fun awaitInitialPage() = initialPageReady.await()

    /**
     * v2meda: the names the Aether editor gives the WARP protocols, which the rows of Aether profiles show. Declared
     * before init, whose work off the main thread reads it: a delegate declared after it may not be there yet.
     */
    private val aetherProtocolLabel by lazy {
        aetherProtocolLabels(
            dataSource.getStringArray(R.array.aether_protocol_entries),
            dataSource.getStringArray(R.array.aether_protocol_values),
        )
    }

    private val dnsConnectionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val phase = intent.getStringExtra("phase") ?: return
            if (phase !in setOf("idle", "starting", "checking", "discovery", "connected", "failed")) return
            val wasActive = uiState.value.isDnsConnectionActive
            _uiState.update { state ->
                state.copy(dnsConnectionPhase = phase,
                    dnsConnectionAttempt = intent.getIntExtra("attempt", 0).coerceAtLeast(0),
                    dnsConnectionTotal = intent.getIntExtra("total", 0).coerceAtLeast(0))
            }
            if (!wasActive && uiState.value.isDnsConnectionActive) {
                cancelAllPing()
                aetherRefreshJob?.cancel()
                cancelPreparedAetherConnection()
            }
        }
    }

    // ---------- Service events ----------
    init {
        androidx.core.content.ContextCompat.registerReceiver(application, dnsConnectionReceiver,
            android.content.IntentFilter(com.v2ray.ang.helper.MessageHelper.SOAR_STATE),
            com.v2ray.ang.util.Utils.receiverFlags())
        com.v2ray.ang.helper.MessageHelper.sendSoarCommand(application, "query")
        viewModelScope.launch {
            uiState.map { (it.proInfoGroup ?: it.selectedGroupId) to (it.proInfoGroup != null) }
                .distinctUntilChanged().collectLatest { (group, infoOpen) ->
                    val scope = withContext(ioDispatcher) { DecoyDailyQuota.scope(group) } ?: return@collectLatest
                    while (true) {
                        val status = withContext(ioDispatcher) {
                            withTimeoutOrNull(8_000L) {
                                DecoyDailyQuota.refresh(getApplication<Application>(), scope)
                            } ?: DecoyDailyQuota.cached(scope)
                        }
                        _uiState.update {
                            it.copy(decoyDailyUsage = if (status == null) it.decoyDailyUsage - scope
                                else it.decoyDailyUsage + (scope to status))
                        }
                        kotlinx.coroutines.delay(if (infoOpen) 10_000L else 60_000L)
                    }
                }
        }
        viewModelScope.launch {
            val result = com.v2ray.ang.core.DecoyCompatibility.check(getApplication<Application>())
            _uiState.update { it.copy(decoyUnsupported = result == com.v2ray.ang.core.DecoyCompatibility.Result.Unsupported) }
        }
        viewModelScope.launch {
            val seen = withContext(ioDispatcher) { dataSource.hasSeenHomeCoach() }
            if (seen || !dataSource.usesHomeSetup()) {
                _uiState.update { it.copy(showHomeCoach = !seen, homeSetup = HomeSetup.READY) }
            } else {
                initialPageReady.await()
                val existing = withContext(ioDispatcher) { homeSetupConfig() }
                if (existing == null) {
                    _uiState.update { it.copy(homeSetup = HomeSetup.CHOOSE_CONFIG) }
                } else {
                    showHomeSetupGuide(existing.first, existing.second)
                }
            }
        }
        viewModelScope.launch {
            val active = withContext(ioDispatcher) { runCatching { dataSource.getSubscriptions().any { proGroupNumber(it.guid) > 0 && proStore.tokenFor(it.guid) != null } }.getOrDefault(false) }
            _uiState.update { it.copy(isPro = it.isPro || active) }
        }
        viewModelScope.launch(ioDispatcher) {
            if (dataSource.getSubscriptionItem(AppConfig.ANDROMEDA_SUBSCRIPTION_ID) == null) return@launch
            runCatching { controlPanelRepository.loadGlobalSubscriptions() }
                .onSuccess { feeds -> PublicSubscriptionSync.apply(getApplication<Application>(), feeds) }
                .onFailure { error -> LogUtil.w(AppConfig.TAG, "Could not load public configuration subscriptions", error) }
        }
        collectServiceEvents()
        val initialGroups = setupGroupTab()
        viewModelScope.launch {
            initialGroups.join()
            syncSelectedConnectionPolicy(uiState.value.selectedGroupId)
            val pending = withContext(ioDispatcher) {
                MmkvManager.decodeSubsList().filter {
                    (isProParentGroup(it) || it == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) &&
                        MmkvManager.decodeSettingsBool(pendingProEndpointsKey(it))
                }
            }
            for (group in pending) {
                refreshActivatedProInBackground(group, proActivationGuids(group),
                    uiState.value.effectiveRouteRefresh(group).ipv6Only)
            }
        }
    }

    private suspend fun homeSetupRoutesForImport(): List<AetherScanResult> {
        if (homeSetupRoutes.isNotEmpty()) return homeSetupRoutes
        val saved = dataSource.readHomeSetupRoutes().orEmpty().mapNotNull(AetherScanner::decode)
        if (saved.isNotEmpty()) {
            homeSetupRoutes = saved
            return saved
        }
        try {
            homeSetupRoutes = withTimeoutOrNull(60_000L) { quickAether.prepareHomeSetup() }
                .orEmpty().mapNotNull(AetherScanner::decode)
            if (homeSetupRoutes.isNotEmpty()) {
                dataSource.saveHomeSetupRoutes(homeSetupRoutes.map(AetherScanner::encode))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Aether preparation during import failed", HttpUtil.privateDownloadError(error))
        }
        return homeSetupRoutes
    }

    private fun homeSetupConfig(onlyGroup: String? = null): Pair<String, String>? {
        val groups = dataSource.getSubscriptions().map { it.guid }.filter {
            if (onlyGroup != null) it == onlyGroup
            else it == AppConfig.ANDROMEDA_SUBSCRIPTION_ID || publicGlobalIdForGroup(it) != null ||
                (proGroupNumber(it) > 0 && proStore.tokenFor(it) != null)
        }.sortedBy { it != uiState.value.selectedGroupId }
        return groups.firstNotNullOfOrNull { group ->
            val guids = dataSource.getServerGuidList(group)
            val selected = dataSource.getSelectServer()?.takeIf { it in guids }
            val eligible = (listOfNotNull(selected) + guids).distinct().mapNotNull { guid ->
                val profile = dataSource.decodeServerConfig(guid)?.takeIf { QuickAetherProfile.canRefresh(it) }
                profile?.let { guid to it.aetherSetupPending }
            }
            val choice = if (onlyGroup != null) eligible.firstOrNull { it.second != true } ?: eligible.firstOrNull()
                else eligible.firstOrNull()
            choice?.let { group to it.first }
        }
    }

    private fun showHomeSetupGuide(group: String, guid: String) {
        subscriptionIdChanged(group)
        if (!uiState.value.isRunning) updateSelectedGuid(guid)
        _uiState.update { it.copy(homeSetup = HomeSetup.GUIDE, showHomeCoach = true, locateTarget = LocateTarget(group, guid)) }
    }

    private suspend fun finishHomeConfigImport(group: String) {
        if (uiState.value.homeSetup != HomeSetup.CHOOSE_CONFIG) return
        val config = withContext(ioDispatcher) { homeSetupConfig(group) }
        if (config != null) showHomeSetupGuide(config.first, config.second)
        else _uiState.update { it.copy(homeSetup = HomeSetup.READY, showHomeCoach = true) }
    }

    private fun syncSelectedConnectionPolicy(group: String) {
        connectionPolicySyncJob?.cancel()
        connectionPolicySyncJob = viewModelScope.launch(ioDispatcher) {
            val state = uiState.value
            refreshManagedSchedules(listOfNotNull(group, state.routeRefreshGroup, state.proInfoGroup))
            if (!controlPanelRepository.configured || state.isRunning ||
                group.isBlank() && dataSource.getServerGuidList("").isEmpty()
            ) return@launch
            try {
                val token = proStore.tokenFor(group)
                val data = kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                    controlPanelRepository.syncConnectionPolicy(token, receipt = null)
                } ?: return@launch
                if (uiState.value.isRunning || proStore.tokenFor(group) != token) return@launch
                val previous = ManagedConnectionPolicy.read(group)
                val updated = ManagedConnectionPolicy.receive(data, previous, System.currentTimeMillis())
                if (updated != null && updated != previous && updated.save(group)) {
                    refreshManagedSchedules(listOf(group))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Could not sync selected connection policy", com.v2ray.ang.util.HttpUtil.privateDownloadError(error))
            }
        }
    }

    private suspend fun pollSubscriptionRefresh() {
        val key = "managed_subscription_refresh_generation"
        val context = getApplication<Application>()
        try {
            withSubscriptionNetwork(context) { network ->
                val repository = ControlPanelRepository(context, network)
                val generation = repository.subscriptionRefreshGeneration()
                if (generation <= (MmkvManager.decodeSettingsString(key)?.toLongOrNull() ?: 0L)) return@withSubscriptionNetwork
                PublicSubscriptionSync.apply(context, repository.loadGlobalSubscriptions())
                val groups = MmkvManager.decodeSubsList().filter {
                    it == AppConfig.ANDROMEDA_SUBSCRIPTION_ID ||
                        (proGroupNumber(it) > 0 && proCustomIdForGroup(it) == null)
                }
                var refreshed = true
                for (id in groups) {
                    if (!ManagedSubscriptionUpdate.refresh(context, id, network)) refreshed = false
                }
                if (refreshed) MmkvManager.encodeSettings(key, generation.toString())
                setupGroupTab(forceRefresh = true).join()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Could not apply subscription refresh command", HttpUtil.privateDownloadError(error))
        }
    }

    internal suspend fun pollManagedRadarCommands() = withContext(ioDispatcher) {
        if (controlPanelRepository.configured && !isLoading.value) pollSubscriptionRefresh()
        if (!controlPanelRepository.configured || isLoading.value ||
            dataSource.getServerGuidList("").isEmpty()
        ) return@withContext
        val groups = listOf("") + dataSource.getSubscriptions().map { it.guid }.filter { proGroupNumber(it) > 0 }
        for (group in groups) {
            try {
                val token = proStore.tokenFor(group)
                if (group.isNotEmpty() && token == null) continue
                val data = withTimeoutOrNull(4_000L) { controlPanelRepository.syncConnectionPolicy(token, receipt = null) }
                    ?: continue
                if (proStore.tokenFor(group) != token) continue
                val policyGroups = if (group.isEmpty() && dataSource.getServerGuidList(AppConfig.ANDROMEDA_SUBSCRIPTION_ID).isNotEmpty()) {
                    listOf(group, AppConfig.ANDROMEDA_SUBSCRIPTION_ID)
                } else listOf(group)
                policyGroups.forEach { policyGroup ->
                    val previous = ManagedConnectionPolicy.read(policyGroup)
                    val policy = ManagedConnectionPolicy.receive(data, previous, System.currentTimeMillis())
                    if (policy != null && policy != previous) policy.save(policyGroup)
                }
                val state = uiState.value
                refreshManagedSchedules(policyGroups + listOfNotNull(state.routeRefreshGroup, state.proInfoGroup))
                // An active Aether service owns scanning and persistence in the daemon.
                val runningGuid = uiState.value.connectedProfile?.guid
                if (runningGuid != null && dataSource.decodeServerConfig(runningGuid)?.let(QuickAetherProfile::canRefresh) == true) continue
                val command = ManagedRadarCommand.decode(data) ?: continue
                if (uiState.value.isDnsConnectionActive) continue
                val targets = dataSource.getServerGuidList(if (command.global) "" else group)
                if (targets.isEmpty()) continue
                command.runPending(group) {
                    val active = uiState.value.connectedProfile?.guid
                    val before = active?.let(dataSource::decodeServerConfig)
                    val result = quickAether.refreshManagedRadar(
                        targets.sortedBy { it != active }, command.mode, uiState.value.effectiveRouteRefresh(group).ipv6Only,
                    )
                    showManagedRadarResult(result.guids)
                    if (active != null && active in result.guids && before != dataSource.decodeServerConfig(active)) {
                        dataSource.sendMsg2Service(AppConfig.MSG_MANAGED_RADAR_APPLY, active)
                    }
                    result.error == null && result.guids.isNotEmpty()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Background panel scan failed", java.io.IOException(error.javaClass.simpleName))
            }
        }
    }

    private fun refreshManagedSchedules(groups: Collection<String>) {
        val requested = groups.toSet()
        val schedules = requested.mapNotNull { group ->
            dataSource.getManagedRouteRefreshSchedule(group)?.let { group to it }
        }.toMap()
        _uiState.update { it.copy(managedRouteRefreshSchedules = it.managedRouteRefreshSchedules - requested + schedules) }
    }

    private fun showManagedRadarResult(guids: List<String>) {
        if (guids.isEmpty()) return
        _uiState.update { it.copy(endpointRefreshResults = it.endpointRefreshResults + guids.associateWith { true }) }
        setupGroupTab(forceRefresh = true)
    }

    private fun collectServiceEvents() {
        viewModelScope.launch {
            dataSource.mainServiceEvent.collect { event ->
                handleServiceEvent(event)
            }
        }
    }

    private fun handleServiceEvent(event: MainServiceEvent) {
        when (event) {
            is MainServiceEvent.StateRunning -> updateRunningState(true, clearTestingText = false, profile = event.profile)
            MainServiceEvent.StateNotRunning -> updateRunningState(false, clearTestingText = false)
            is MainServiceEvent.StateStartSuccess -> {
                preparedAetherConnection?.takeIf { it.started && uiState.value.selectedGuid == it.guid }?.result?.complete(true)
                toastSuccess(R.string.toast_services_success)
                updateRunningState(true, profile = event.profile)
            }

            is MainServiceEvent.StateStartFailure -> {
                preparedAetherConnection?.takeIf { it.started }?.result?.complete(false)
                // The daemon attaches a reason only when it is a localized resource string, e.g.
                // the Aether core stopping or missing on this ABI; the generic text is the fallback.
                if (!event.message.isNullOrBlank()) {
                    toastError(event.message)
                } else {
                    toastError(R.string.toast_services_failure)
                }
                updateRunningState(false)
            }

            is MainServiceEvent.StateConnecting -> {
                if (uiState.value.isRunning) {
                    _uiState.update { it.copy(status = MainStatus.Connecting(event.message)) }
                }
            }

            MainServiceEvent.StateStopSuccess -> updateRunningState(false)
            is MainServiceEvent.CardRefreshResult -> toast(
                if (event.switched) R.string.aether_card_route_switched else R.string.aether_card_route_kept,
            )
            is MainServiceEvent.RouteDiagnostics -> _uiState.update { it.copy(aetherRouteDiagnostics = event.value) }
            is MainServiceEvent.MeasureDelayStarted -> {
                if (!uiState.value.isRunning || testRequests.isTesting || event.requestId.isBlank()) return
                testRequests.beginCurrent(event.requestId)
                _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
            }
            is MainServiceEvent.MeasureDelayResult -> {
                if (!uiState.value.isRunning || !testRequests.answerCurrent(event.requestId, event.result.delayPending)) return
                val displayDelay = connectionDisplayDelay(event.result, uiState.value.connectedProfile, event.requestId)
                _uiState.update {
                    it.copy(isTesting = testRequests.isTesting, status = MainStatus.ConnectionTest(event.result, displayDelay))
                }
            }

            is MainServiceEvent.MeasureConfigSuccess -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                queueTestResult(event.result, request)
            }

            is MainServiceEvent.MeasureConfigNotify -> {
                if (event.requestId == testRequests.bulk?.id) {
                    _uiState.update { it.copy(status = MainStatus.TestProgress(event.progress)) }
                }
            }

            is MainServiceEvent.MeasureConfigFinish -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                val scheduledFlush = testResultFlushJob
                testResultFlushJob = viewModelScope.launch {
                    scheduledFlush?.cancelAndJoin()
                    if (testRequests.bulk?.id != request.id) return@launch
                    flushPendingTestResults(request)
                    onTestsFinished(request.id)
                }
            }

            is MainServiceEvent.MeasureDelayCancelled -> {
                // v2meda: a test cancelled before its delay came in ends; a cancelled IP lookup leaves the delay shown.
                if (testRequests.completeCurrent(event.requestId)) resetTestStatus()
            }

            is MainServiceEvent.MeasureConfigCancelled -> {
                if (testRequests.completeBulk(event.requestId) != null) {
                    cancelPendingTestResults()
                    resetTestStatus()
                }
            }

            is MainServiceEvent.ManagedRadarResult -> {
                val waiting = radarReply
                if (waiting != null && waiting.first == event.requestId) waiting.second.complete(event.guids)
                else showManagedRadarResult(event.guids)
            }
            MainServiceEvent.ServersChanged -> {
                refreshSelectedGuid()
                setupGroupTab(forceRefresh = true)
            }
        }
    }

    private fun queueTestResult(result: RealPingResult, request: MainTestRequests.Bulk) {
        pendingTestResults[result.guid] = result.delayMillis
        if (testResultFlushJob?.isActive == true) return

        testResultFlushJob = viewModelScope.launch {
            while (pendingTestResults.isNotEmpty()) {
                if (!request.healthOnly) delay(TEST_RESULT_FLUSH_INTERVAL_MS)
                flushPendingTestResults(request)
            }
        }
    }

    private suspend fun flushPendingTestResults(request: MainTestRequests.Bulk) {
        if (pendingTestResults.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return

        val updates = cacheMutex.withLock {
            val drained = pendingTestResults.toMap()
            pendingTestResults.clear()
            groupDataCache[request.groupId]?.let { cached ->
                groupDataCache[request.groupId] = applyTestDelayResults(cached, drained)
            }
            drained
        }
        if (updates.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return
        mutableServerGroupState(request.groupId).update { current ->
            current.copy(
                servers = applyTestDelayResults(current.servers, updates),
                rows = applyTestDelayResultsToRows(current.rows, updates),
            )
        }
    }

    internal fun formatStatus(status: MainStatus): String = when (status) {
        MainStatus.Disconnected -> dataSource.getString(R.string.connection_not_connected)
        MainStatus.Connected -> dataSource.getString(R.string.connection_connected)
        is MainStatus.Connecting -> status.message
        MainStatus.Testing -> dataSource.getString(R.string.connection_test_testing)
        is MainStatus.TestProgress -> dataSource.getString(
            R.string.connection_running_task_left,
            status.progress
        )

        is MainStatus.ConnectionTest -> formatConnectionTestResult(status.result, status.aetherDisplayDelay)
    }

    private fun formatConnectionTestResult(result: ConnectionTestResult, aetherDisplayDelay: Long?): String {
        val status = if (result.delayPending) {
            dataSource.getString(R.string.connection_test_testing)
        } else if (result.delayMillis >= 0) {
            // The measured value remains the source of truth for testing and route selection.
            val displayedMillis = (aetherDisplayDelay ?: kotlin.math.round(result.delayMillis * 0.40).toLong()).coerceAtLeast(56L)
            val delay = dataSource.getString(R.string.server_test_delay_value, displayedMillis)
            dataSource.getString(R.string.connection_test_available, delay)
        } else if (result.country != null || result.ipAddress != null) {
            dataSource.getString(R.string.connection_test_ping_unavailable)
        } else {
            val detail = result.errorMessage.trim().takeUnless { it.isBlank() || it.equals("na", true) || it.equals("n/a", true) }
            if (detail == null) dataSource.getString(R.string.connection_test_empty_message)
            else dataSource.getString(R.string.connection_test_error, detail)
        }

        val address = result.ipAddress?.takeIf { it.isNotBlank() } ?: return status
        val country = result.country?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        return if (country == null) "$status\n$address" else "$status\n($country) $address"
    }

    // ---------- Public state accessors ----------
    internal fun updateDirectNetwork(identity: com.v2ray.ang.core.AetherNetworkIdentity?) {
        _uiState.update { state ->
            state.copy(directNetworkDiagnostics = identity?.let {
                AetherRouteDiagnostics(operatorName = it.isp, asn = it.asn)
            })
        }
    }

    fun serversForGroup(groupId: String): StateFlow<List<ServersCache>> =
        groupServerFlows.computeIfAbsent(groupId) {
            val groupState = mutableServerGroupState(groupId)
            groupState
                .map { it.servers }
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                    initialValue = groupState.value.servers,
                )
        }

    internal fun serverGroupState(groupId: String): StateFlow<ServerGroupUiState> =
        mutableServerGroupState(groupId).asStateFlow()

    private fun mutableServerGroupState(groupId: String): MutableStateFlow<ServerGroupUiState> =
        groupUiFlows.computeIfAbsent(groupId) { MutableStateFlow(ServerGroupUiState()) }

    private fun currentServers(): List<ServersCache> =
        mutableServerGroupState(uiState.value.selectedGroupId).value.servers

    // ---------- Action handler ----------
    private fun setDnsBridgeEnabled(enabled: Boolean) {
        dnsBridgeCheckJob?.cancel()
        _uiState.update {
            it.copy(dnsBridgeEnabled = false, dnsBridgeLoading = enabled,
                dnsBridgeEngines = emptyList(), dnsBridgeEngine = null, dnsBridgeResolverCount = 0,
                dnsConnectionPhase = if (!enabled && it.dnsConnectionPhase == "failed") "idle" else it.dnsConnectionPhase)
        }
        if (!enabled) return
        dnsBridgeCheckJob = viewModelScope.launch {
            try {
                val published = withContext(ioDispatcher) { controlPanelRepository.loadPublishedDns() }
                val engines = withContext(ioDispatcher) {
                    published.links.mapNotNull { link ->
                        runCatching { com.v2ray.ang.core.soar.SoarImport.profile(link).first.engine }.getOrNull()
                    }.distinct().let { publishedEngines ->
                        val sidebar = com.v2ray.ang.handler.SoarRepository.load()
                        publishedEngines.filter { sidebar.bridgeProfile(it) != null }
                            .sortedByDescending { engine -> sidebar.bridgeProfile(engine)?.id == sidebar.selectedId }
                    }
                }
                if (engines.isEmpty()) {
                    toast(R.string.dns_bridge_no_config)
                } else {
                    cancelAllPing()
                }
                _uiState.update {
                    it.copy(dnsBridgeEnabled = engines.isNotEmpty(), dnsBridgeLoading = false,
                        dnsBridgeEngines = engines, dnsBridgeEngine = engines.firstOrNull(),
                        dnsBridgeResolverCount = published.resolvers.size)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val causes = generateSequence<Throwable>(error) { it.cause }
                    .take(5).joinToString(" / ") { it.javaClass.simpleName }
                LogUtil.w(AppConfig.TAG, "DNS Bridge configuration check failed: " + causes)
                _uiState.update { it.copy(dnsBridgeLoading = false) }
                toastError(R.string.dns_bridge_load_failed)
            }
        }
    }

    fun onAction(action: MainAction) {
        when (action) {
            MainAction.GalaxyTapped -> {
                if (!uiState.value.andromedaOpen && galaxyTapSequence.tap(System.nanoTime())) {
                    _uiState.update { it.copy(andromedaOpen = true) }
                }
            }
            MainAction.DismissAndromeda -> {
                galaxyTapSequence.reset()
                _uiState.update { it.copy(andromedaOpen = false) }
            }
            is MainAction.StageExternalImport -> {
                if (action.text.isNotBlank() && action.text.length <= com.v2ray.ang.ui.UrlSchemeActivity.MAX_EXTERNAL_IMPORT_CHARS &&
                    !isLoading.value && !uiState.value.isCreatingAether && uiState.value.pendingExternalImport == null) {
                    _uiState.update { it.copy(pendingExternalImport = action.text) }
                }
            }
            MainAction.DismissExternalImport -> _uiState.update { it.copy(pendingExternalImport = null) }
            MainAction.ConfirmExternalImport -> {
                val text = uiState.value.pendingExternalImport
                _uiState.update { it.copy(pendingExternalImport = null) }
                if (text != null) importBatchConfig(text)
            }
            MainAction.Initialize -> initialize()
            MainAction.RefreshServiceState -> {
                dataSource.queryServiceState()
                com.v2ray.ang.helper.MessageHelper.sendSoarCommand(getApplication<Application>(), "query")
            }
            MainAction.RefreshControlPanel -> refreshControlPanel()
            MainAction.DismissHomeCoach -> if (_uiState.value.showHomeCoach) {
                _uiState.update { it.copy(showHomeCoach = false,
                    homeSetup = if (it.homeSetup == HomeSetup.GUIDE) HomeSetup.READY else it.homeSetup) }
                viewModelScope.launch(ioDispatcher) {
                    if (!dataSource.markHomeCoachSeen()) {
                        LogUtil.w(AppConfig.TAG, "Could not save home guide completion")
                    }
                }
            }
            MainAction.OpenProSubscription -> openProSubscription()
            MainAction.OpenUsageReport -> {
                _uiState.update { it.copy(usageOpen = true) }
                uiState.value.groups.firstOrNull { it.id == uiState.value.selectedGroupId && proGroupNumber(it.id) > 0 }
                    ?.let { loadUsageReport(it.id) }
            }
            is MainAction.OpenUsageReportForGroup -> {
                if (proGroupNumber(action.id) > 0 && uiState.value.groups.any { it.id == action.id }) {
                    _uiState.update { it.copy(proInfoGroup = null, usageOpen = true) }
                    loadUsageReport(action.id)
                }
            }
            is MainAction.OpenProInfo -> {
                if (proGroupNumber(action.id) > 0 && uiState.value.groups.any { it.id == action.id }) {
                    _uiState.update { it.copy(proInfoGroup = action.id) }
                    viewModelScope.launch(ioDispatcher) { refreshManagedSchedules(listOf(action.id)) }
                    viewModelScope.launch { refreshHeaderSubscriptionStatus(action.id) }
                }
            }
            MainAction.CloseProInfo -> _uiState.update { it.copy(proInfoGroup = null) }
            MainAction.CloseUsageReport -> {
                usageJob?.cancel()
                _uiState.update { it.copy(usageOpen = false, usageGroup = null, usageLoading = false, usageReport = null) }
            }
            is MainAction.SelectUsageGroup -> loadUsageReport(action.id)
            MainAction.DismissProSubscription -> _uiState.update { it.copy(proDialog = false) }
            is MainAction.SubmitProCode -> importProSubscription(action.code)
            MainAction.CancelPreparation -> cancelPreparation()
            MainAction.ImportFreeConfiguration -> importFreeConfiguration()
            MainAction.BuildDiagnosticConfigs -> openConverter()
            MainAction.StartConverter -> startConverter()
            MainAction.CloseConverter -> {
                converterJob?.cancel()
                _uiState.update { it.copy(converter = null) }
            }
            is MainAction.ConvertWith -> convertWith(action)
            MainAction.DismissDiagnosticConfigs -> {
                diagnosticChoiceJob?.cancel()
                _uiState.update { it.copy(diagnosticDialog = false, diagnosticLoading = false) }
            }
            is MainAction.BuildDiagnosticConfigsWithOutRule -> buildDiagnosticConfigs(action.guid)
            is MainAction.DismissControlPanelUpdate -> dismissControlPanelUpdate(action.versionCode)
            MainAction.RefreshGroups -> setupGroupTab(forceRefresh = true)
            MainAction.TestAllServers -> testAllRealPing(true)
            MainAction.TestRealAllServers -> testAllRealPing(showStars = true)
            MainAction.TestRealDelaysWithStars -> testAllRealPing(showStars = true)
            MainAction.CancelTesting -> cancelAllPing()
            MainAction.RemoveAllServers -> removeAllServerAsync()
            MainAction.RemoveDuplicateServers -> removeDuplicateServerAsync()
            MainAction.RemoveInvalidServers -> removeInvalidServerAsync()
            MainAction.SortByTestResults -> sortByTestResultsAsync()
            MainAction.UpdateSubscriptions -> importConfigViaSub(uiState.value.selectedGroupId)
            is MainAction.UpdateGroupSubscription -> importConfigViaSub(action.groupId)
            MainAction.ExportAll -> exportAllAsync()
            MainAction.RefreshAllAetherEndpoints -> refreshAllAetherEndpoints()
            is MainAction.ScanAllAetherEndpoints -> refreshAllAetherEndpoints(action.mode, action.ipv6Only)
            MainAction.RunHighestUpload -> if (BuildConfig.DEBUG && !uiState.value.isDnsConnectionActive) {
                val group = uiState.value.selectedGroupId
                viewModelScope.launch {
                    val count = try {
                        com.v2ray.ang.core.UploadPolicy.current?.queuePanelTest(getApplication<Application>(), group) ?: 0
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        LogUtil.w(AppConfig.TAG, "Unable to queue Highest Upload", error)
                        0
                    }
                    if (count > 0) toast(R.string.debug_highest_upload_queued)
                    else toastError(R.string.debug_highest_upload_unavailable)
                }
            }
            MainAction.SwitchAetherRoute -> if (BuildConfig.DEBUG && uiState.value.connectedProfile?.supportsRouteRefresh == true) {
                dataSource.sendMsg2Service(AppConfig.MSG_AETHER_LIVE_SWITCH, "")
            }
            is MainAction.EnableRouteRefresh -> updateRouteRefresh {
                it.copy(anchorMs = if (action.enabled) System.currentTimeMillis() else 0L, debugDueMs = 0L)
            }
            is MainAction.SetDebugRouteRefreshTime -> if (BuildConfig.DEBUG) {
                val now = System.currentTimeMillis()
                val due = com.v2ray.ang.core.AetherRouteRefresh.nextDebugTime(action.hour, action.minute, now)
                if (due != null) {
                    updateRouteRefresh { it.copy(debugDueMs = due) }
                } else {
                    toast(R.string.aether_radar_debug_time_too_soon)
                }
            }
            is MainAction.ChangeRouteRefreshInterval -> updateRouteRefresh {
                val minutes = (it.intervalMinutes + action.steps * 15).coerceIn(15, 1440)
                if (minutes == it.intervalMinutes) it else it.copy(
                    intervalMinutes = minutes, anchorMs = if (it.enabled) System.currentTimeMillis() else 0L,
                )
            }
            is MainAction.SetRadarIpv6Only -> updateRouteRefresh(global = true) { it.copy(ipv6Only = action.enabled) }
            is MainAction.SetDnsBridgeEnabled -> setDnsBridgeEnabled(action.enabled)
            is MainAction.SelectDnsBridgeEngine -> _uiState.update { state ->
                if (state.dnsBridgeEnabled && action.engine in state.dnsBridgeEngines) {
                    state.copy(dnsBridgeEngine = action.engine)
                } else state
            }
            MainAction.CreateAetherProfile -> createAetherProfile()
            is MainAction.RefreshAetherProfile -> refreshAetherProfile(action.guid, action.rebuild)
            MainAction.CancelPreparedAetherConnection -> cancelPreparedAetherConnection()
            is MainAction.SelectGroup -> if (uiState.value.homeSetup != HomeSetup.GUIDE) subscriptionIdChanged(action.groupId)
            is MainAction.SelectServer -> updateSelectedGuid(action.guid)
            is MainAction.RemoveServer -> removeServerAndRefresh(action.guid)
            is MainAction.MoveServer -> moveServer(action.groupId, action.fromGuid, action.toGuid)
            is MainAction.Search -> filterConfig(action.query)
            is MainAction.ImportBatchConfig -> importBatchConfig(action.configText)
            MainAction.LocateHandled -> consumeLocateTarget()
            is MainAction.MoveRefusalShown -> _uiState.update {
                if (it.moveRefusal == action.refusal) it.copy(moveRefusal = null) else it
            }
            is MainAction.ShareQRCode -> {
                val bitmap = dataSource.share2QRCode(action.guid)
                _uiState.update { it.copy(shareQRCodeBitmap = bitmap) }
            }

            MainAction.DismissQRCodeDialog -> {
                _uiState.update { it.copy(shareQRCodeBitmap = null) }
            }

            MainAction.BuyProCode,
            MainAction.ToggleService,
            is MainAction.StartAutomaticConnection,
            MainAction.TestCurrentServer,
            MainAction.ImportQRcode,
            MainAction.ImportClipboard,
            MainAction.ImportConfigLocal,
            is MainAction.ImportManually,
            MainAction.RestartService,
            MainAction.LocateSelectedServer,
            is MainAction.EditServer,
            is MainAction.ShareClipboard,
            is MainAction.ShareFullContent,
            is MainAction.OpenSubscriptionLink,
            is MainAction.ConnectPreparedAether,
            is MainAction.OpenContact -> {
                // Handled by Activity via its onAction lambda
            }
        }
    }

    private fun refreshControlPanel() {
        if (connectionPolicySyncJob?.isActive != true) syncSelectedConnectionPolicy(uiState.value.selectedGroupId)
        if (!controlPanelRepository.configured || controlPanelJob?.isActive == true) return
        controlPanelJob = viewModelScope.launch {
            val (content, savedVersion) = withContext(ioDispatcher) {
                runControlPanelRequest {
                    val content = controlPanelRepository.loadContent() ?: return@runControlPanelRequest null
                    content to MmkvManager.decodeSettingsInt("control_panel_dismissed_version", 0)
                }
            } ?: return@launch
            val dismissed = maxOf(savedVersion, dismissedControlPanelVersion)
            _uiState.update { state ->
                val update = content.update?.takeIf { it.versionCode > dismissed }
                state.copy(controlPanel = content.copy(update = update), headerUpdateUrl = content.update?.url)
            }
        }
    }

    private fun dismissControlPanelUpdate(versionCode: Int) {
        if (uiState.value.controlPanel.update?.versionCode != versionCode) return
        dismissedControlPanelVersion = versionCode
        _uiState.update { it.copy(controlPanel = it.controlPanel.copy(update = null)) }
        viewModelScope.launch(ioDispatcher) {
            runControlPanelRequest { MmkvManager.encodeSettings("control_panel_dismissed_version", versionCode) }
        }
    }

    private inline fun <T> runControlPanelRequest(block: () -> T): T? {
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Control panel request failed", error)
            null
        }
    }

    // ---------- Initialization ----------
    fun initialize() {
        viewModelScope.launch(preloadDispatcher) {
            try {
                initialPageReady.await()
                delay(32)
                dataSource.initAssets()
                dataSource.syncSubscriptions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Main background initialization failed", error)
            }
        }
    }

    fun refreshUiSettings() {
        _uiState.update {
            it.copy(
                confirmRemove = dataSource.getConfirmRemove(),
                doubleColumnDisplay = dataSource.getDoubleColumnDisplay()
            )
        }
    }

    // ---------- Group & server loading ----------
    /**
     * v2meda: the servers of a group as read, with how many of its moves were settled then, and the number of the reading,
     * see [updateGroupUi].
     */
    private class GroupReading(val servers: List<ServersCache>, val settledMoves: Int, val number: Int)

    private suspend fun loadGroup(
        groupId: String,
        forceRefresh: Boolean = false
    ): GroupReading {
        val loadMutex = groupLoadMutexes.computeIfAbsent(groupId) { Mutex() }
        return loadMutex.withLock {
            if (!forceRefresh) {
                cacheMutex.withLock { groupDataCache[groupId]?.let { return@withLock it } }
            }
            val stored = dataSource.readServerGroup(groupId)
            val picker = com.v2ray.ang.core.UploadPolicy.current
            val servers = if (picker != null && groupId == AppConfig.DEFAULT_SUBSCRIPTION_ID) {
                val winners = dataSource.getSubscriptions().filter { it.subscription.enabled && picker.supports(it.guid) }
                    .mapNotNull { picker.preview(it.guid, dataSource.readServerGroup(it.guid)) }
                if (winners.isEmpty()) stored else {
                    val remaining = stored.toMutableList()
                    winners.forEach { winner ->
                        val index = remaining.indexOfFirst { item ->
                            item.profile.isSpoofTlsProfile() && item.profile.password == winner.profile.password &&
                                item.profile.subscriptionId != winner.profile.subscriptionId
                        }
                        if (index >= 0) remaining.removeAt(index)
                    }
                    (winners + remaining).distinctBy { it.guid }
                }
            } else stored
            val previews = when {
                groupId == AppConfig.ANDROMEDA_SUBSCRIPTION_ID || isProParentGroup(groupId) ->
                    dataSource.getSubscriptions().mapNotNull { subscription ->
                        val id = subscription.guid
                        if (!isSubscriptionPreview(groupId, id)) return@mapNotNull null
                        val entries = dataSource.readServerGroup(id)
                        com.v2ray.ang.core.UploadPolicy.current?.preview(id, entries) ?: entries.firstOrNull()
                    }
                else -> emptyList()
            }
            val all = if (previews.isNotEmpty()) listOf(ServersCache(
                allPreviewGuid(groupId),
                ProfileItem(
                    configType = EConfigType.PROXYCHAIN,
                    subscriptionId = groupId,
                    remarks = "انتخاب خودکار",
                    proxyChainProfileList = previews.map { it.profile.remarks },
                ),
            )) else emptyList()
            val spoofPolicy = if ((publicGlobalIdForGroup(groupId) != null || proCustomIdForGroup(groupId) != null) &&
                servers.any { it.profile.isSpoofTlsProfile() }
            ) listOf(ServersCache(MmkvManager.SPOOF_POLICY_PREFIX + groupId, MmkvManager.spoofPolicyProfile(groupId)))
            else emptyList()
            val displayedServers = if (previews.isEmpty())
                (spoofPolicy + servers).distinctBy { it.guid } else (all + previews).distinctBy { it.guid }
            currentCoroutineContext().ensureActive()
            // v2meda: under the group's load lock, which a move is stored under too, see [storeMove], and numbered in turn.
            cacheMutex.withLock {
                groupDataCache[groupId] = displayedServers
                val number = readingNumbers.merge(groupId, 1, Int::plus)!!
                GroupReading(displayedServers, settledMoves.getOrDefault(groupId, 0), number)
            }
        }
    }

    private fun applyKeywordFilter(servers: List<ServersCache>, filter: String): List<ServersCache> {
        val keyword = filter.trim()
        if (keyword.isEmpty()) return servers
        val regex = try {
            Regex(keyword, RegexOption.IGNORE_CASE)
        } catch (_: PatternSyntaxException) {
            return servers
        }
        return servers.filter { cache ->
            val profile = cache.profile
            profile.remarks.matchesPattern(regex, keyword) ||
                    profile.description.orEmpty().matchesPattern(regex, keyword) ||
                    profile.server.orEmpty().matchesPattern(regex, keyword) ||
                    profile.configType.name.matchesPattern(regex, keyword)
        }
    }

    /**
     * Shows [reading] of the group [groupId]. v2meda: as [readingFate] decides: not over a newer reading shown, and not
     * when a move of the group was shown that was not settled when the group was read, which the reading would undo on
     * the screen; the group is then shown anew once its moves are settled, see [moveServer], or at once when they are
     * by now. Nor when the search changed while it was filtered: the group is then read and filtered anew.
     */
    private fun updateGroupUi(groupId: String, reading: GroupReading) {
        val filter = keywordFilter
        val filteredServers = applyKeywordFilter(reading.servers, filter)
            .sortedBy { it.profile.configType == EConfigType.AETHER }
        val state = ServerGroupUiState(
            servers = filteredServers,
            rows = buildServerRows(groupId, filteredServers)
        )
        val readAgain = synchronized(groupShowLock) {
            val fate = readingFate(
                number = reading.number,
                lastShown = shownReadings.getOrDefault(groupId, 0),
                settledWhenRead = reading.settledMoves,
                shownMoves = shownMoves.getOrDefault(groupId, 0),
                unsettledMoves = unstoredMoves.getOrDefault(groupId, 0),
                filteredAsSearched = filter == keywordFilter,
            )
            when (fate) {
                ReadingFate.SHOW -> {
                    shownReadings[groupId] = reading.number
                    mutableServerGroupState(groupId).value = state
                }
                ReadingFate.HOLD_UNTIL_SETTLED -> groupsReadEarly += groupId
                ReadingFate.OVERTAKEN, ReadingFate.READ_AGAIN -> Unit
            }
            fate == ReadingFate.READ_AGAIN
        }
        if (readAgain) viewModelScope.launch { showGroupAnew(groupId) }
    }

    /** v2meda: reads the group [groupId] anew and shows it, see [updateGroupUi]. */
    private suspend fun showGroupAnew(groupId: String) {
        val reading = withContext(ioDispatcher) { loadGroup(groupId) }
        withContext(defaultDispatcher) { updateGroupUi(groupId, reading) }
    }

    internal fun showAutoSelectProgress(guid: String, active: Boolean) {
        _uiState.update { state ->
            if (active) state.copy(refreshingAetherGuid = guid, rebuildingAether = true, aetherProgress = newAetherProgress())
            else if (state.refreshingAetherGuid == guid) state.copy(
                refreshingAetherGuid = null, rebuildingAether = false, aetherProgress = null,
            ) else state
        }
    }

    internal fun useAutoSelectWinner(selection: String, winner: String) {
        dataSource.setSelectServer(winner)
        dataSource.saveAutoSelectCard(winner, selection)
        _uiState.update { it.copy(startingAutoSelectGuid = selection) }
    }

    internal fun clearAutoSelectStartup() {
        _uiState.update { it.copy(startingAutoSelectGuid = null) }
    }

    private fun displayedSelection(): String? =
        uiState.value.selectedGuid?.takeIf { it.startsWith("_andro_all_preview:") } ?: dataSource.getSelectServer()

    internal fun allPreviewGuid(groupId: String): String = "_andro_all_preview:$groupId"

    internal fun allPreviewMembers(guid: String): List<String> {
        val groupId = guid.removePrefix("_andro_all_preview:")
        if (guid != allPreviewGuid(groupId)) return emptyList()
        return mutableServerGroupState(groupId).value.servers.filter {
            isSubscriptionPreview(groupId, it.profile.subscriptionId)
        }.map { it.guid }
    }

    private fun isSubscriptionPreview(groupId: String, subscriptionId: String): Boolean = when {
        groupId == AppConfig.ANDROMEDA_SUBSCRIPTION_ID -> publicGlobalIdForGroup(subscriptionId) != null
        isProParentGroup(groupId) -> proParentGroupId(subscriptionId) == groupId && proCustomIdForGroup(subscriptionId) != null
        else -> false
    }

    private fun buildServerRows(groupId: String, servers: List<ServersCache>): List<ServerRowUiModel> {
        val subscriptionRemarks = if (groupId.isEmpty() || groupId == AppConfig.ANDROMEDA_SUBSCRIPTION_ID || isProParentGroup(groupId)) {
            servers.asSequence()
                .map { it.profile.subscriptionId }
                .filter { it.isNotEmpty() }
                .distinct()
                .associateWith { subscriptionId ->
                    dataSource.getSubscriptionItem(subscriptionId)?.remarks.orEmpty()
                }
        } else {
            emptyMap()
        }
        return servers.map { server ->
            buildServerRowUiModel(
                server = server,
                subscriptionRemarks = subscriptionRemarks[server.profile.subscriptionId].orEmpty().takeIf { groupId.isEmpty() }.orEmpty(),
                aetherProtocolLabel = aetherProtocolLabel,
                previewSubscriptionName = subscriptionRemarks[server.profile.subscriptionId].orEmpty().takeIf {
                    isSubscriptionPreview(groupId, server.profile.subscriptionId)
                }.orEmpty(),
            )
        }
    }

    fun getSubscriptions(): List<SubscriptionCache> = dataSource.getSubscriptions()

    private fun resolveSelectedGroup(groups: List<GroupMapItem>): String {
        val current = uiState.value.selectedGroupId
        val resolved = when {
            groups.isEmpty() -> ""
            groups.any { it.id == current } -> current
            else -> groups.first().id
        }
        if (resolved != current) {
            dataSource.setSelectedSubscriptionId(resolved)
        }
        return resolved
    }

    private fun radialPreloadOrder(groups: List<GroupMapItem>, selectedIndex: Int): List<String> {
        if (groups.isEmpty()) return emptyList()
        val result = ArrayList<String>((groups.size - 1).coerceAtLeast(0))
        for (distance in 1 until groups.size) {
            val right = selectedIndex + distance
            val left = selectedIndex - distance
            if (right in groups.indices) result += groups[right].id
            if (left in groups.indices) result += groups[left].id
        }
        return result
    }

    fun setupGroupTab(forceRefresh: Boolean = false): Job {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()

        return viewModelScope.launch(ioDispatcher) {
            try {
                if (forceRefresh) {
                    cacheMutex.withLock { groupDataCache.clear() }
                }
                val groups = dataSource.getSubscriptions().map {
                    GroupMapItem(
                        id = it.guid,
                        remarks = it.subscription.remarks,
                        usageInfo = it.subscription.usageInfo?.let { info ->
                            SubscriptionInfoParser.withWebPageFallback(info, it.subscription.url)
                        },
                        nextSubscriptionUpdateAt = if (it.subscription.enabled) {
                            SubscriptionUpdater.nextUpdateAt(it.subscription.lastUpdated)
                        } else null,
                    )
                }
                try {
                    com.v2ray.ang.core.UploadPolicy.current?.reconcileAutomaticUploads(getApplication<Application>())
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "Unable to update Highest Upload schedule", error)
                }
                val selectedGroup = resolveSelectedGroup(groups)
                val validIds = groups.mapTo(HashSet()) { it.id }
                groupUiFlows.keys.removeAll { it !in validIds }
                groupServerFlows.keys.removeAll { it !in validIds }
                groupLoadMutexes.keys.removeAll { it !in validIds }

                _uiState.update {
                    it.copy(
                        groups = groups,
                        isPro = it.isPro && groups.any { group -> proGroupNumber(group.id) > 0 },
                        selectedGroupId = selectedGroup,
                        selectedGuid = displayedSelection(),
                    )
                }
                groups.forEach { mutableServerGroupState(it.id) }

                if (groups.isEmpty()) {
                    cacheMutex.withLock { groupDataCache.clear() }
                    return@launch
                }

                val selectedServers = loadGroup(selectedGroup, forceRefresh)
                updateGroupUi(selectedGroup, selectedServers)

                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }

                val selectedIndex =
                    groups.indexOfFirst { it.id == selectedGroup }.coerceAtLeast(0)
                val preloadOrder = radialPreloadOrder(groups, selectedIndex)
                preloadJob = viewModelScope.launch(preloadDispatcher) {
                    preloadOrder.forEach { groupId ->
                        ensureActive()
                        delay(32)
                        val servers = loadGroup(groupId, forceRefresh)
                        updateGroupUi(groupId, servers)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to set up group tabs", error)
            } finally {
                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }
            }
        }.also { setupGroupJob = it }
    }

    // ---------- Business actions (coroutine-based) ----------
    private var diagnosticChoiceJob: Job? = null
    private var converterJob: Job? = null

    private fun openConverter() {
        if (uiState.value.converter != null) return
        _uiState.update { it.copy(converter = ConverterState(choicesLoading = true)) }
        converterJob = viewModelScope.launch {
            val choices = try {
                withContext(ioDispatcher) {
                    dataSource.getDiagnosticOutRules().filter {
                        dataSource.decodeServerConfig(it.guid)?.subscriptionId !in
                            setOf(AppConfig.ANDROMEDA_SUBSCRIPTION_ID, AETHER_DIAGNOSTIC_GROUP)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load Protocol Lab sources", error)
                emptyList()
            }
            _uiState.update { state ->
                state.copy(converter = state.converter?.copy(choices = choices, choicesLoading = false))
            }
        }
    }

    private fun startConverter() {
        if (converterJob?.isActive == true || uiState.value.converter == null) return
        cancelAllPing()
        converterJob = viewModelScope.launch {
            if (!prepareDirectOperation()) return@launch
            _uiState.update { state ->
                state.copy(converter = state.converter?.copy(running = true, preparing = false, current = 0, results = emptyMap()))
            }
            for ((index, template) in aetherReferenceProfiles.withIndex()) {
                _uiState.update { s -> s.copy(converter = s.converter?.copy(current = index)) }
                val prepared = try {
                    withContext(ioDispatcher) {
                        quickAether.prepareConverterProfile(template)?.let { profile ->
                            val delayMillis = com.v2ray.ang.core.AetherDelayTester.measureVia(
                                converterContext, "converter-$index", com.v2ray.ang.core.AetherCore.of(profile),
                                raceEndpoints = true,
                                budgetMs = 25_000L,
                            ) { port, deadline, _ ->
                                com.v2ray.ang.core.AetherDelayTester.cancellableRequestDelay(
                                    port, com.v2ray.ang.handler.SettingsManager.getDelayTestUrl(),
                                    deadline, firstSuccess = true,
                                )
                            }
                            if (delayMillis > 0L) ConverterResult(profile, delayMillis) else null
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.e(AppConfig.TAG, "Converter probe failed for ${template.remarks}", error)
                    null
                }
                _uiState.update { s -> s.copy(converter = s.converter?.let {
                    it.copy(results = it.results + (index to prepared))
                }) }
            }
            _uiState.update { s -> s.copy(converter = s.converter?.copy(running = false)) }
        }
    }

    private fun convertWith(action: MainAction.ConvertWith) {
        if (converterJob?.isActive == true) return
        val state = uiState.value.converter ?: return
        val template = aetherReferenceProfiles.firstOrNull { converterVariantKey(it) == action.variantKey } ?: return
        val testedProfile = state.results.values.asSequence().filterNotNull()
            .firstOrNull { converterVariantKey(it.profile) == action.variantKey }?.profile
        converterJob = viewModelScope.launch {
            _uiState.update { current -> current.copy(converter = current.converter?.copy(preparing = true)) }
            try {
                // A manual selection has no successful probe result to reuse, so prepare that one protocol only.
                val prepared = testedProfile ?: run {
                    if (!prepareDirectOperation()) return@launch
                    withContext(ioDispatcher) { quickAether.prepareConverterProfile(template) }
                }
                if (prepared == null) {
                    toastError(R.string.converter_prepare_failed)
                    return@launch
                }
                val group = withContext(ioDispatcher) { dataSource.converterSubscriptionId() }
                val saved = withContext(ioDispatcher) {
                    val allowed = dataSource.getDiagnosticOutRules().mapTo(hashSetOf()) { it.guid }
                    val ids = if (action.subscription) {
                        if (action.source in setOf(AppConfig.ANDROMEDA_SUBSCRIPTION_ID, AETHER_DIAGNOSTIC_GROUP)) {
                            return@withContext false
                        }
                        dataSource.getServerGuidList(action.source)
                    } else listOf(action.source)
                    val converted = ids.filter { it in allowed }.mapNotNull { guid ->
                        val source = dataSource.decodeServerConfig(guid) ?: return@mapNotNull null
                        val outRule = dataSource.getDiagnosticOutRule(guid) ?: return@mapNotNull null
                        java.util.UUID.randomUUID().toString() to prepared.copy(
                            remarks = "${converterProtocolName(prepared)} · ${source.remarks}", subscriptionId = group,
                            aetherEmbeddedOutrole = outRule.copy(),
                        )
                    }.toMap()
                    dataSource.saveConverterProfiles(group, converted).also {
                        if (it) dataSource.setSelectedSubscriptionId(group)
                    }
                }
                if (saved) {
                    _uiState.update { it.copy(converter = null, selectedGroupId = group) }
                    setupGroupTab(forceRefresh = true).join()
                } else toastError(R.string.toast_failure)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Protocol Lab conversion failed for ${action.variantKey}", error)
                toastError(R.string.toast_failure)
            } finally {
                _uiState.update { current -> current.copy(converter = current.converter?.copy(preparing = false)) }
            }
        }
    }

    private fun openDiagnosticConfigs() {
        if (uiState.value.isCreatingAether || isLoading.value) return
        diagnosticChoiceJob?.cancel()
        _uiState.update { it.copy(diagnosticDialog = true, diagnosticLoading = true, diagnosticOutRules = emptyList()) }
        diagnosticChoiceJob = viewModelScope.launch {
            try {
                val choices = withContext(ioDispatcher) { dataSource.getDiagnosticOutRules() }
                _uiState.update { it.copy(diagnosticOutRules = choices, diagnosticLoading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load diagnostic OutRule choices", error)
                _uiState.update { it.copy(diagnosticLoading = false) }
                toastError(R.string.toast_failure)
            }
        }
    }

    private fun buildDiagnosticConfigs(outRuleGuid: String) {
        if (uiState.value.isCreatingAether || isLoading.value) return
        if (!uiState.value.diagnosticDialog || uiState.value.diagnosticOutRules.none { it.guid == outRuleGuid }) return
        cancelAllPing()
        _uiState.update { it.copy(diagnosticDialog = false, aetherProgress = newAetherProgress()) }
        aetherRefreshJob = viewModelScope.launch {
            try {
                if (!withContext(ioDispatcher) {
                        val outRule = dataSource.getDiagnosticOutRule(outRuleGuid) ?: return@withContext false
                        val profiles = aetherDiagnosticProfiles(outRule).associateBy { java.util.UUID.randomUUID().toString() }
                        dataSource.saveDiagnosticProfiles(profiles, profiles.keys.toList()).also { saved ->
                            if (saved) dataSource.setSelectedSubscriptionId(AETHER_DIAGNOSTIC_GROUP)
                        }
                    }) {
                    toastError(R.string.toast_failure)
                    return@launch
                }
                _uiState.update { it.copy(selectedGroupId = AETHER_DIAGNOSTIC_GROUP, aetherProgress = null) }
                setupGroupTab(forceRefresh = true).join()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to build diagnostic configurations", error)
                toastError(R.string.toast_failure)
            } finally {
                aetherRefreshJob = null
                _uiState.update { it.copy(aetherProgress = null) }
            }
        }
    }

    private fun createAetherProfile() {
        if (uiState.value.isDnsConnectionActive || uiState.value.isCreatingAether) return
        _uiState.update { it.copy(aetherProgress = newAetherProgress()) }
        aetherRefreshJob = viewModelScope.launch {
            try {
                val error = quickAether.create(::updateAetherProgress)
                if (error != null) {
                    toastError(error)
                    return@launch
                }

                showNewAetherProfiles()
                toastSuccess(R.string.toast_success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to create Aether WARP profile", error)
                toastError(R.string.toast_failure)
            } finally {
                _uiState.update { it.copy(aetherProgress = null) }
            }
        }
    }

    private fun refreshAetherProfile(guid: String, rebuild: Boolean) {
        if (uiState.value.isDnsConnectionActive) return
        if (uiState.value.isCreatingAether || isLoading.value) return
        val started = System.nanoTime()
        val reconnect = uiState.value.connectedProfile?.guid == guid
        if (reconnect && !rebuild) {
            dataSource.sendMsg2Service(AppConfig.MSG_AETHER_CARD_REFRESH, guid)
            return
        }
        _uiState.update { it.copy(aetherProgress = newAetherProgress(), refreshingAetherGuid = guid, rebuildingAether = rebuild) }
        aetherRefreshJob = viewModelScope.launch {
            var refreshGuard: String? = null
            try {
                if (!rebuild) refreshGuard = withContext(ioDispatcher) {
                    AetherCardRefreshGuard.begin((aetherConnectTimeoutMillis + 30_000L).coerceAtMost(180_000L))
                }
                val testsSni = hasManagedSniCandidates(guid)
                val prepared = if (testsSni) true else if (rebuild) prepareDirectOperation() else {
                    withTimeoutOrNull(AetherSpeedSettings.superTurbo.cycleTimeoutMs) { prepareDirectOperation() } == true
                }
                if (!prepared) return@launch
                val error = quickAether.refresh(guid, rebuild, started, ::updateAetherProgress)
                if (error != null) {
                    LogUtil.w(AppConfig.TAG, "Aether profile refresh kept the existing route: $error")
                    toast(R.string.aether_card_route_kept)
                } else {
                    withContext(ioDispatcher) { dataSource.clearAllTestDelayResults(listOf(guid)) }
                    setupGroupTab(forceRefresh = true)
                    if (!rebuild) toastSuccess(R.string.toast_success)
                }
                if (error == null && (rebuild || reconnect || testsSni) || !testsSni && reconnect) {
                    connectPreparedAether(guid)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to prepare/connect Aether profile guid=$guid rebuild=$rebuild", error)
                toastError(R.string.toast_failure)
            } finally {
                refreshGuard?.let { token ->
                    withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) { AetherCardRefreshGuard.finish(token) }
                }
                aetherRefreshJob = null
                preparedAetherConnection = null
                _uiState.update { it.copy(aetherProgress = null, refreshingAetherGuid = null, rebuildingAether = false, aetherConnectionRequest = null) }
            }
        }
    }

    private fun updateRouteRefresh(
        global: Boolean = false,
        change: (com.v2ray.ang.core.AetherRouteRefresh) -> com.v2ray.ang.core.AetherRouteRefresh,
    ) {
        val group = uiState.value.routeRefreshGroup
        viewModelScope.launch {
            routeRefreshChanges.withLock {
                if (global) {
                    val current = uiState.value.routeRefresh
                    val updated = change(current)
                    if (updated == current) return@withLock
                    if (withContext(ioDispatcher) { dataSource.saveAetherRouteRefresh(updated) }) {
                        _uiState.update { it.copy(routeRefresh = updated) }
                    } else toastError(R.string.toast_failure)
                    return@withLock
                }
                val panel = withContext(ioDispatcher) { dataSource.getManagedRouteRefreshSchedule(group) }
                    ?: com.v2ray.ang.core.ManagedRouteRefreshSchedule(null, null, 0)
                val current = panel.applyTo(uiState.value.routeRefresh)
                val updated = change(current)
                if (updated == current) return@withLock
                if (withContext(ioDispatcher) { dataSource.saveGroupRouteRefresh(group, panel.revision, updated) }) {
                    withContext(ioDispatcher) { refreshManagedSchedules(listOf(group)) }
                } else toastError(R.string.toast_failure)
            }
        }
    }

    private fun refreshAllAetherEndpoints(mode: AetherScanMode? = null, ipv6Only: Boolean = false) {
        if (uiState.value.isDnsConnectionActive) return
        if (uiState.value.isCreatingAether || isLoading.value || aetherRefreshJob?.isActive == true) return
        val started = System.nanoTime()
        val groupId = if (mode == null) uiState.value.selectedGroupId.ifEmpty { AppConfig.DEFAULT_SUBSCRIPTION_ID } else ""
        cancelAllPing()
        _uiState.update { it.copy(aetherProgress = newAetherProgress(), refreshingAllEndpoints = true, endpointRefreshResults = emptyMap()) }
        aetherRefreshJob = viewModelScope.launch {
            try {
                val state = uiState.value
                val selected = state.connectedProfile?.guid ?: state.selectedGuid
                val guids = withContext(ioDispatcher) { dataSource.getServerGuidList(groupId).toList() }
                val representative = withContext(ioDispatcher) {
                    guids.sortedBy { it != selected }.firstOrNull {
                        dataSource.decodeServerConfig(it)?.let(QuickAetherProfile::canRefresh) == true
                    }
                }
                if (mode != null && representative != null && state.connectedProfile?.guid == representative) {
                    val id = java.util.UUID.randomUUID().toString()
                    val reply = CompletableDeferred<List<String>>()
                    radarReply = id to reply
                    try {
                        dataSource.sendMsg2Service(AppConfig.MSG_AETHER_CONNECTED_RADAR, "$representative|${mode.name}|$ipv6Only|$id")
                        // Queue allowance plus the scan and live-route validation.
                        val saved = withTimeoutOrNull((AetherSpeedSettings.radarTimeoutMs(mode) ?: 60_000L) + 35_000L) {
                            reply.await()
                        }
                        if (saved.isNullOrEmpty()) toastError(R.string.toast_failure)
                        else showManagedRadarResult(saved)
                    } finally {
                        if (radarReply?.first == id) radarReply = null
                    }
                    return@launch
                }
                val testsSni = if (mode == AetherScanMode.IRONCLAD) withContext(ioDispatcher) {
                    guids.any { guid ->
                        val profile = dataSource.decodeServerConfig(guid) ?: return@any false
                        ManagedConnectionPolicy.read(profile.subscriptionId)?.verifiedMasqueSniCandidates(profile)
                            .orEmpty().isNotEmpty()
                    }
                } else hasManagedSniCandidates(representative)
                val radarBudgetMs = AetherSpeedSettings.radarTimeoutMs(mode)
                val prepared = if (testsSni) true else if (radarBudgetMs != null) {
                    withTimeoutOrNull(radarBudgetMs) { prepareDirectOperation() } == true
                } else prepareDirectOperation()
                if (!prepared) return@launch
                val scanIpv6 = if (mode == null) uiState.value.routeRefresh.ipv6Only else ipv6Only
                val scanOrder = if (mode == null && !testsSni) guids else guids.sortedBy { it != representative }
                val result = quickAether.refreshAll(
                    scanOrder, mode ?: AetherScanMode.BALANCED, scanIpv6, started,
                    keepConnection = testsSni, onProgress = ::updateAetherProgress,
                )
                _uiState.update {
                    it.copy(endpointRefreshResults = result.guids.associateWith { true } +
                        (if (mode == null || mode == AetherScanMode.IRONCLAD) result.failedGuids.associateWith { false } else emptyMap()))
                }
                if (result.guids.isNotEmpty()) {
                    withContext(ioDispatcher) { dataSource.clearAllTestDelayResults(result.guids) }
                    _uiState.update { state -> state.copy(starredTestGuids = state.starredTestGuids.mapValues { (_, ids) -> ids - result.guids.toSet() }) }
                    setupGroupTab(forceRefresh = true).join()
                    if (result.error == null) toastSuccess(R.string.toast_success)
                }
                result.error?.let { toastError(it) }
                if ((testsSni || result.verifiedNetworkSni) && result.error == null && representative != null && representative in result.guids &&
                    (state.connectedProfile == null || state.connectedProfile.guid == representative)
                ) connectPreparedAether(representative)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to refresh Aether endpoint batch", error)
                toastError(R.string.toast_failure)
            } finally {
                aetherRefreshJob = null
                preparedAetherConnection = null
                _uiState.update { it.copy(aetherProgress = null, refreshingAllEndpoints = false, aetherConnectionRequest = null) }
            }
        }
    }

    private suspend fun hasManagedSniCandidates(guid: String?): Boolean = withContext(ioDispatcher) {
        val profile = guid?.let(dataSource::decodeServerConfig) ?: return@withContext false
        ManagedConnectionPolicy.read(profile.subscriptionId)?.masqueSniCandidates(profile).orEmpty().isNotEmpty()
    }

    private suspend fun connectPreparedAether(guid: String) {
        val valid = withContext(ioDispatcher) {
            val profile = dataSource.decodeServerConfig(guid)
            profile != null && QuickAetherProfile.canRefresh(profile)
        }
        if (!valid) {
            toastError(R.string.toast_failure)
            return
        }
        // Use the same selection owner as a card tap, after cancellable validation. A cancelled IO
        // read must never write its old selection over a newer tap.
        currentCoroutineContext().ensureActive()
        updateSelectedGuid(guid)
        if (dataSource.getSelectServer() != guid) {
            toastError(R.string.toast_failure)
            return
        }
        val pending = PreparedAetherConnection(guid)
        preparedAetherConnection = pending
        _uiState.update {
            it.copy(selectedGuid = guid, aetherConnectionRequest = guid,
                aetherProgress = it.aetherProgress?.copy(message = R.string.aether_import_progress_working))
        }
        try {
            // Permission may need the user's response. The connection timeout starts only after service dispatch.
            if (pending.start.await()) {
                val connected = withTimeoutOrNull(aetherConnectTimeoutMillis) { pending.result.await() }
                if (connected == null) {
                    LogUtil.w(AppConfig.TAG, "Aether auto-connect timed out guid=$guid")
                    if (uiState.value.selectedGuid == guid) {
                        dataSource.sendMsg2Service(AppConfig.MSG_STATE_STOP, "")
                    }
                    toastError(R.string.toast_services_failure)
                }
            }
        } finally {
            pending.start.cancel()
            pending.result.cancel()
        }
    }

    /** Consumed by the foreground Activity, once, including across recomposition or rotation. */
    internal fun claimPreparedAetherConnection(guid: String): Boolean {
        val pending = preparedAetherConnection ?: return false
        if (pending.guid != guid || pending.claimed || uiState.value.selectedGuid != guid) return false
        pending.claimed = true
        _uiState.update { it.copy(aetherConnectionRequest = null) }
        return true
    }

    internal fun beginPreparedAetherConnection(): Boolean {
        val pending = preparedAetherConnection ?: return false
        if (!pending.claimed || pending.started) return false
        if (uiState.value.selectedGuid != pending.guid || dataSource.getSelectServer() != pending.guid) {
            cancelPreparedAetherConnection()
            return false
        }
        pending.started = true
        pending.start.complete(true)
        return true
    }

    internal fun isPreparedAetherConnectionCurrent(): Boolean {
        val pending = preparedAetherConnection ?: return false
        return pending.started && !pending.result.isCompleted &&
            uiState.value.selectedGuid == pending.guid && dataSource.getSelectServer() == pending.guid
    }

    private fun cancelPreparedAetherConnection() {
        preparedAetherConnection?.let {
            it.start.complete(false)
            it.result.complete(false)
        }
    }

    private fun newAetherProgress(@StringRes message: Int = R.string.aether_progress_preparing) =
        AetherProgress(message, TimeSource.Monotonic.markNow())

    private fun updateAetherProgress(message: Int) {
        _uiState.update { state ->
            state.copy(aetherProgress = state.aetherProgress?.copy(message = message))
        }
    }

    private fun showNewAetherProfiles() {
        // Keep locally prepared profiles out of groups managed by a subscription.
        val currentGroup = uiState.value.selectedGroupId
        val defaultGroup = AppConfig.DEFAULT_SUBSCRIPTION_ID
        if (currentGroup.isNotEmpty() && currentGroup != defaultGroup) {
            subscriptionIdChanged(defaultGroup)
        }
        setupGroupTab(forceRefresh = true)
    }

    private fun cancelPreparation() {
        val pending = preparedAetherConnection
        if (pending?.started == true && uiState.value.selectedGuid == pending.guid) {
            dataSource.sendMsg2Service(AppConfig.MSG_STATE_STOP, "")
        }
        importJob?.cancel()
        aetherRefreshJob?.cancel()
        cancelPreparedAetherConnection()
        cancelAllPing()
    }

    private fun launchImport(block: suspend () -> Unit) {
        if (isLoading.value || uiState.value.isCreatingAether) return
        importJob = viewModelScope.launch {
            _isLoading.value = true
            try {
                ManagedSubscriptionUpdate.lock.withLock { block() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LinkageError) {
                reportImportFailure(error)
            } catch (error: Exception) {
                reportImportFailure(error)
            } finally {
                _uiState.update { it.copy(aetherProgress = null, proBusy = false) }
                importJob = null
                _isLoading.value = false
            }
        }
    }

    private fun reportImportFailure(error: Throwable) {
        val safeError = java.io.IOException(error.javaClass.simpleName).apply { stackTrace = error.stackTrace }
        LogUtil.e(AppConfig.TAG, "Configuration import failed", safeError)
        if (uiState.value.proBusy) {
            _uiState.update { it.copy(proDialog = true, proError = R.string.pro_unavailable) }
        } else {
            toastError(R.string.toast_failure)
        }
    }

    private fun openProSubscription() {
        viewModelScope.launch {
            try {
                val blocked = withContext(ioDispatcher) { proStore.blockedUntil() }
                _uiState.update { it.copy(proDialog = true, proError = null, proBlockedUntil = blocked) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { LogUtil.e(AppConfig.TAG, "Could not open subscription code dialog", error); toastError(R.string.toast_failure) }
        }
    }

    private fun loadUsageReport(group: String) {
        if (!uiState.value.usageOpen || proGroupNumber(group) == 0 || uiState.value.groups.none { it.id == group }) return
        usageJob?.cancel()
        _uiState.update { it.copy(usageGroup = group, usageLoading = true, usageReport = null) }
        usageJob = viewModelScope.launch {
            val report = try {
                withContext(ioDispatcher) { proStore.tokenFor(group)?.let { controlPanelRepository.loadUsage(it) } }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            _uiState.update { it.copy(usageLoading = false, usageReport = report) }
        }
    }

    private fun importProSubscription(code: String? = null, groupId: String = AppConfig.PRO_SUBSCRIPTION_ID) {
        if (isLoading.value || uiState.value.isCreatingAether) return
        launchImport {
            _uiState.update { it.copy(proBusy = true, proError = null,
                endpointRefreshResults = if (code == null) emptyMap() else it.endpointRefreshResults) }
            var stage = "prepare"
            try {
                val clean = code?.trim()
                if (clean != null && !clean.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
                    _uiState.update { it.copy(proError = R.string.pro_invalid_code) }
                    return@launchImport
                }
                if (clean != null && !withContext(ioDispatcher) { proStore.consume() }) {
                    val until = withContext(ioDispatcher) { proStore.blockedUntil() }
                    _uiState.update { it.copy(proBlockedUntil = until, proError = R.string.pro_rate_limited) }
                    return@launchImport
                }
                _uiState.update { it.copy(proDialog = false, aetherProgress = newAetherProgress()) }
                stage = "request"
                val payload = withContext(ioDispatcher) {
                    val token = if (clean == null) {
                        proStore.tokenFor(proParentGroupId(groupId)) ?: proStore.tokenFor(groupId)
                            ?: throw java.io.IOException("No saved Pro subscription token")
                    } else null
                    loadProConfigs(clean, token)
                }
                withContext(ioDispatcher) { proStore.blockFor(payload.retryAfter) }
                val groupTarget = withContext(ioDispatcher) {
                    if (clean == null) groupId else proStore.groupFor(payload.token)
                }
                val customId = proCustomIdForGroup(groupTarget)
                val customFeed = customId?.let { key -> payload.customSubscriptions.firstOrNull { it.id == key } }
                stage = "resolve_feed"
                val targetContent = if (customId == null) payload.content else customFeed?.content
                    ?: throw ProRequestException("missing_custom_feed", 0)
                val previous = withContext(ioDispatcher) {
                    (dataSource.getSubscriptionItem(groupTarget) != null) to dataSource.getServerGuidList(groupTarget).toSet()
                }
                var committed = false
                var childrenUpdated = false
                var staged = emptySet<String>()
                val ipv6Only = uiState.value.effectiveRouteRefresh(groupTarget).ipv6Only
                val pendingKey = pendingProEndpointsKey(groupTarget)
                val hideUntilReady = clean != null && (!previous.first || withContext(ioDispatcher) {
                    MmkvManager.decodeSettingsBool(pendingKey)
                })
                try {
                    stage = "import"
                    val group = withContext(ioDispatcher) {
                        if (hideUntilReady) check(MmkvManager.encodeSettings(pendingKey, true))
                        dataSource.ensureProSubscription(
                            groupTarget,
                            customFeed?.name ?: "Andromeda ${proGroupNumber(groupTarget)}",
                        )
                    }
                        ?: throw IllegalStateException("Could not store subscription")
                    val imported = stageManagedActivation(targetContent, group, previousGuids = previous.second,
                        prepareHomeRoutes = clean == null)
                    val expected = withContext(defaultDispatcher) {
                        targetContent.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().count()
                    }
                    if (imported > 0 && imported == expected) {
                        currentCoroutineContext().ensureActive()
                        if (clean != null) {
                            val (fresh, existing) = withContext(ioDispatcher) {
                                (dataSource.getServerGuidList(groupTarget).toSet() - previous.second) to dataSource.getServerGuidList("")
                            }
                            staged = fresh
                            quickAether.reuseProEndpoints(staged, existing, ipv6Only)
                        }
                        withContext(NonCancellable + ioDispatcher) {
                            stage = "commit"
                            proStore.activateGroup(groupTarget, payload.token)
                            if (!dataSource.commitProImport(groupTarget, previous.second)) {
                                throw IllegalStateException("Could not replace managed subscription")
                            }
                            committed = true
                            ManagedConnectionPolicy.saveFromSubscription(groupTarget, payload.connectionPolicy)
                            runCatching { SubscriptionUpdater.updateLastUpdatedAndReschedule(getApplication<Application>(), groupTarget) }
                            val updated = if (clean == null) dataSource.getServerGuidList(groupTarget).associateWith { true } else emptyMap()
                            _uiState.update { it.copy(isPro = true, endpointRefreshResults = it.endpointRefreshResults + updated) }
                        }
                    } else if (clean == null) {
                        toastError(R.string.pro_unavailable)
                    } else {
                        _uiState.update { it.copy(proDialog = true, proError = R.string.pro_unavailable) }
                    }
                } finally {
                    if (!committed) withContext(NonCancellable + ioDispatcher) {
                        if (!dataSource.rollbackProImport(groupTarget, previous.second, removeGroup = !previous.first)) {
                            LogUtil.w(AppConfig.TAG, "Could not roll back managed subscription import")
                        }
                        if (hideUntilReady && !previous.first) MmkvManager.encodeSettings(pendingKey, false)
                    }
                    if (committed) stage = "sync_related_feeds"
                    if ((committed || clean == null) && isProParentGroup(groupTarget)) {
                        withContext(ioDispatcher) {
                            try {
                                val synced = ProCustomSubscriptionSync.apply(
                                    getApplication<Application>(), groupTarget, payload.token,
                                    payload.customSubscriptions, force = clean == null,
                                )
                                childrenUpdated = synced
                                if (!synced) toastError(R.string.toast_failure)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                toastError(R.string.toast_failure)
                                LogUtil.w(AppConfig.TAG, "Could not refresh custom Pro subscriptions, group=$groupTarget", HttpUtil.privateDownloadError(error))
                            }
                        }
                    }
                    if (clean == null && isProParentGroup(groupTarget)) {
                        refreshImportedChildren(groupTarget)
                    }
                    if (committed && clean != null) {
                        staged = proActivationGuids(groupTarget)
                    }
                    if (committed && clean != null && staged.isNotEmpty()) {
                        stage = "scan_activation_endpoints"
                        try {
                            withTimeoutOrNull(12_000L) {
                                withContext(ioDispatcher) {
                                    withTimeoutOrNull(3_000L) { controlPanelRepository.refreshManagedExits() }
                                }
                                quickAether.refreshActivatedPro(staged, ipv6Only, missingOnly = false)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            LogUtil.w(AppConfig.TAG, "Pro activation endpoint scan failed", HttpUtil.privateDownloadError(error))
                        }
                    }
                    if (committed && hideUntilReady) withContext(ioDispatcher) {
                        check(MmkvManager.encodeSettings(pendingKey, false))
                    }
                    val groupRefresh = setupGroupTab(forceRefresh = true)
                    if (committed || clean == null) groupRefresh.join()
                    if (clean == null && isProParentGroup(groupTarget)) {
                        refreshParentCards(groupTarget, childrenUpdated)
                    }
                    if (committed && clean != null) {
                        subscriptionIdChanged(groupTarget)
                        finishHomeConfigImport(groupTarget)
                        refreshActivatedProInBackground(groupTarget, staged, ipv6Only)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (error !is ProRequestException || error.reason == "missing_custom_feed") {
                    val reason = if (error is ProRequestException) error.reason else error.javaClass.simpleName
                    LogUtil.w(AppConfig.TAG, "Managed Pro subscription failed stage=$stage group=$groupId reason=$reason",
                        HttpUtil.privateDownloadError(error))
                }
                if (error is ProRequestException) withContext(ioDispatcher) { proStore.blockFor(error.retryAfter) }
                val until = withContext(ioDispatcher) { proStore.blockedUntil() }
                val message = when {
                    until > System.currentTimeMillis() -> R.string.pro_rate_limited
                    error is ProRequestException && error.reason == "invalid_code" -> R.string.pro_invalid_code
                    error is ProRequestException -> R.string.pro_unavailable
                    error is java.io.IOException -> R.string.pro_network_error
                    else -> R.string.pro_unavailable
                }
                if (code == null) {
                    _uiState.update { it.copy(proDialog = false, proBlockedUntil = until, proError = null) }
                    toastError(message)
                } else {
                    _uiState.update { it.copy(proDialog = true, proBlockedUntil = until, proError = message) }
                }
            }
        }
    }

    private suspend fun proActivationGuids(parent: String): Set<String> = withContext(ioDispatcher) {
        MmkvManager.decodeSubsList().filter { (subscriptionTabParent(it) ?: it) == parent }
            .flatMap { dataSource.getServerGuidList(it) }.toSet()
    }

    private fun refreshActivatedProInBackground(group: String, guids: Set<String>, ipv6Only: Boolean) {
        if (guids.isEmpty()) return
        viewModelScope.launch {
            isLoading.first { !it }
            try {
                withContext(ioDispatcher) {
                    withTimeoutOrNull(3_000L) { controlPanelRepository.refreshManagedExits() }
                }
                val result = quickAether.refreshActivatedPro(guids, ipv6Only)
                val reveal = withContext(ioDispatcher) {
                    val key = pendingProEndpointsKey(group)
                    MmkvManager.decodeSettingsBool(key) && MmkvManager.encodeSettings(key, false)
                }
                if (reveal || result.guids.isNotEmpty()) setupGroupTab(forceRefresh = true).join()
                if (reveal) {
                    subscriptionIdChanged(group)
                    finishHomeConfigImport(group)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Background Pro endpoint scan failed", java.io.IOException(error.javaClass.simpleName))
            }
        }
    }

    private fun importFreeConfiguration(showUpdateResult: Boolean = false) {
        if (isLoading.value || uiState.value.isCreatingAether) return
        launchImport {
            val onboarding = uiState.value.homeSetup == HomeSetup.CHOOSE_CONFIG
            var childrenUpdated = false
            fun reportFailure(@StringRes message: Int) {
                if (onboarding) _uiState.update { it.copy(homeFreeImportError = message) }
                else toastError(message)
            }
            _uiState.update { it.copy(aetherProgress = newAetherProgress(), homeFreeImportError = null,
                endpointRefreshResults = if (showUpdateResult) emptyMap() else it.endpointRefreshResults) }
            try {
                val configText = withContext(ioDispatcher) { loadFreeConfig() }
                if (configText == null) {
                    if (onboarding) reportFailure(R.string.control_panel_free_unavailable)
                    else toast(R.string.control_panel_free_unavailable)
                }
                else {
                    val freeId = AppConfig.ANDROMEDA_SUBSCRIPTION_ID
                    val hideUntilReady = withContext(ioDispatcher) {
                        dataSource.getSubscriptionItem(freeId) == null ||
                            MmkvManager.decodeSettingsBool(pendingProEndpointsKey(freeId))
                    }
                    val group = withContext(ioDispatcher) {
                        if (hideUntilReady) check(MmkvManager.encodeSettings(pendingProEndpointsKey(freeId), true))
                        dataSource.ensureFreeSubscription()
                    }
                    if (group == null) reportFailure(R.string.toast_failure)
                    else {
                        childrenUpdated = replaceFreeGroup(configText, group, onboarding, showUpdateResult,
                            hideUntilReady, ::reportFailure)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Could not load free configurations", HttpUtil.privateDownloadError(error))
                reportFailure(R.string.toast_failure)
            }
            if (showUpdateResult) {
                refreshImportedChildren(AppConfig.ANDROMEDA_SUBSCRIPTION_ID)
                setupGroupTab(forceRefresh = true).join()
                refreshParentCards(AppConfig.ANDROMEDA_SUBSCRIPTION_ID, childrenUpdated)
            }
        }
    }

    private suspend fun replaceFreeGroup(
        configText: String, group: String, onboarding: Boolean, showUpdateResult: Boolean,
        hideUntilReady: Boolean,
        onFailure: (Int) -> Unit,
    ): Boolean {
        val previous = withContext(ioDispatcher) { dataSource.getServerGuidList(group).toSet() }
        var committed = false
        try {
            val count = stageManagedActivation(configText, group, skipInvalidSetupLinks = onboarding,
                previousGuids = previous, prepareHomeRoutes = !hideUntilReady)
            if (onboarding && count == 0) {
                onFailure(R.string.control_panel_free_unavailable)
                return false
            }
            currentCoroutineContext().ensureActive()
            val expected = configText.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().count()
            if (count > 0 && count == expected) withContext(NonCancellable + ioDispatcher) {
                // Publish the commit before cancellation can resume the caller; never roll back
                // a successful replacement after the old payloads have already been retired.
                committed = dataSource.finalizeFreeImport(previous, commit = true)
                if (committed) {
                    runCatching { SubscriptionUpdater.updateLastUpdatedAndReschedule(getApplication<Application>(), group) }
                    if (showUpdateResult) {
                        val updated = dataSource.getServerGuidList(group).associateWith { true }
                        _uiState.update { it.copy(endpointRefreshResults = it.endpointRefreshResults + updated) }
                    }
                }
            }
            if (!committed) onFailure(R.string.toast_failure)
            if (!committed) return false
            val synced = withContext(ioDispatcher) { syncPublicSubscriptions(force = showUpdateResult) }
            if (!synced && showUpdateResult) toastError(R.string.toast_failure)
            if (hideUntilReady) {
                val guids = proActivationGuids(group)
                val ipv6Only = uiState.value.effectiveRouteRefresh(group).ipv6Only
                withTimeoutOrNull(12_000L) {
                    withContext(ioDispatcher) {
                        withTimeoutOrNull(3_000L) { controlPanelRepository.refreshManagedExits() }
                    }
                    quickAether.refreshActivatedPro(guids, ipv6Only, missingOnly = false)
                }
                withContext(ioDispatcher) {
                    check(MmkvManager.encodeSettings(pendingProEndpointsKey(group), false))
                }
                refreshActivatedProInBackground(group, guids, ipv6Only)
            }
            return synced
        } finally {
            if (!committed) withContext(NonCancellable + ioDispatcher) {
                if (!dataSource.finalizeFreeImport(previous, commit = false))
                    LogUtil.e(AppConfig.TAG, "Could not roll back free config download")
            }
            if (!showUpdateResult) setupGroupTab(forceRefresh = true).join()
            if (committed && onboarding &&
                !withContext(ioDispatcher) { MmkvManager.decodeSettingsBool(pendingProEndpointsKey(group)) }) {
                finishHomeConfigImport(group)
            }
        }
    }

    internal suspend fun refreshHeaderSubscriptionStatus(group: String) {
        try {
            val status = withContext(ioDispatcher) {
                val token = proStore.tokenFor(group) ?: return@withContext null
                controlPanelRepository.loadSubscriptionStatus(token)
            } ?: return
            _uiState.update { it.copy(liveSubscriptionStatus = it.liveSubscriptionStatus + (group to status)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the most recent status if the panel is temporarily unreachable.
        }
    }

    private suspend fun stageManagedActivation(
        content: String, group: String, skipInvalidSetupLinks: Boolean = false, previousGuids: Set<String> = emptySet(),
        prepareHomeRoutes: Boolean = true,
    ): Int {
        val (setup, ordinary) = withContext(defaultDispatcher) { AetherSetupLink.splitImport(content) }
        return withContext(ioDispatcher) {
            val ordinaryCount = if (ordinary.isBlank()) 0 else dataSource.importFreeProfiles(ordinary, group)
            val setupCount = when {
                setup.isEmpty() -> 0
                prepareHomeRoutes && uiState.value.homeSetup == HomeSetup.CHOOSE_CONFIG ->
                    quickAether.stageHomeSubscriptionLinks(setup, group, homeSetupRoutesForImport(), skipInvalidSetupLinks) ?: return@withContext 0
                quickAether.stageSubscriptionLinks(setup, group, previousGuids.mapNotNull(dataSource::decodeServerConfig)) -> setup.size
                else -> 0
            }
            if (skipInvalidSetupLinks && setupCount < setup.size) {
                LogUtil.w(AppConfig.TAG, "Free config import skipped ${setup.size - setupCount} invalid links")
            }
            ordinaryCount + setupCount
        }
    }

    private fun importBatchConfig(configText: String) = launchImport { importConfigText(configText) }

    private suspend fun importConfigText(configText: String): Int {
        var imported = 0
        try {
            val (setupLinks, ordinaryText) = withContext(defaultDispatcher) {
                AetherSetupLink.splitImport(configText)
            }
            if (ordinaryText.isNotBlank()) {
                val (count, countSub) = withContext(ioDispatcher) {
                    dataSource.importBatchConfig(ordinaryText, uiState.value.selectedGroupId, true)
                }
                imported += count
                if (count + countSub > 0) setupGroupTab(forceRefresh = true)
                else if (setupLinks.isEmpty()) toastError(R.string.toast_failure)
                if (count > 0) toast(dataSource.getString(R.string.title_import_config_count, count))
            }
            if (setupLinks.isNotEmpty()) imported += importAetherSetupLinks(setupLinks)
            else if (ordinaryText.isBlank()) toastError(R.string.toast_failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import batch config", error)
            toastError(R.string.toast_failure)
        }
        return imported
    }

    private suspend fun importAetherSetupLinks(links: List<String>, targetGroupId: String? = null): Int {
        if (aetherRefreshJob?.isActive == true) {
            toast(R.string.aether_import_progress_working)
            return 0
        }
        _uiState.update {
            it.copy(aetherProgress = newAetherProgress(R.string.aether_import_progress_preparing))
        }
        try {
            val result = quickAether.importLinks(links, targetGroupId, ::updateAetherProgress)
            if (result.count > 0) {
                if (targetGroupId == null) showNewAetherProfiles()
                else {
                    setupGroupTab(forceRefresh = true).join()
                    subscriptionIdChanged(targetGroupId)
                }
                toast(dataSource.getString(R.string.title_import_config_count, result.count))
            }
            when (result.error) {
                null -> Unit
                R.string.aether_scan_disconnect_vpn -> toastError(R.string.aether_scan_disconnect_vpn)
                else -> toastError(R.string.aether_import_failed)
            }
            return result.count
        } finally {
            _uiState.update { it.copy(aetherProgress = null) }
        }
    }

    // Refresh the requested parent even if the user switched tabs during the download.
    private suspend fun refreshParentCards(parent: String, childrenUpdated: Boolean) {
        val reading = withContext(ioDispatcher) { loadGroup(parent, forceRefresh = true) }
        withContext(defaultDispatcher) { updateGroupUi(parent, reading) }
        val previews = reading.servers.filter { isSubscriptionPreview(parent, it.profile.subscriptionId) }
        val ids = previews.map { it.guid }
        _uiState.update { state ->
            val results = state.endpointRefreshResults - ids.toSet()
            state.copy(endpointRefreshResults = if (childrenUpdated) results + ids.associateWith { true } else results)
        }
    }

    private suspend fun syncPublicSubscriptions(force: Boolean = false): Boolean {
        return try {
            PublicSubscriptionSync.apply(getApplication<Application>(), controlPanelRepository.loadGlobalSubscriptions(), force)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Could not refresh public configuration subscriptions", HttpUtil.privateDownloadError(error))
            false
        }
    }

    // Imported URL subscriptions can be grouped visually by their names.
    // The managed feed sync handles panel children; refresh URL children separately.
    private suspend fun refreshImportedChildren(parent: String) {
        val result = withContext(ioDispatcher) {
            val children = subscriptionLayout(dataSource.getSubscriptions().map {
                GroupMapItem(it.guid, it.subscription.remarks)
            }).updateTargets(parent).drop(1).filterNot(ManagedSubscriptionUpdate::handles)
                .mapNotNull { id -> dataSource.getSubscriptionItem(id)?.let { SubscriptionCache(id, it) } }
            if (children.isEmpty()) return@withContext SubscriptionUpdateResult()
            val context = getApplication<Application>()
            withSubscriptionNetwork(context) { network ->
                children.fold(SubscriptionUpdateResult()) { acc, child ->
                    currentCoroutineContext().ensureActive()
                    acc + dataSource.updateConfigViaSubDirect(child, network)
                }
            } ?: SubscriptionUpdateResult(failureCount = children.size)
        }
        if (result.failureCount > 0) toastError(R.string.toast_failure)
        if (result.updatedGuids.isNotEmpty()) {
            _uiState.update { it.copy(endpointRefreshResults = it.endpointRefreshResults + result.updatedGuids.associateWith { true }) }
        }
    }

    private fun importConfigViaSub(subId: String) {
        if (ManagedSubscriptionUpdate.handles(subId)) {
            viewModelScope.launch(ioDispatcher) { controlPanelRepository.refreshManagedExits() }
        }
        if (publicGlobalIdForGroup(subId) != null) {
            launchLoading {
                val context = getApplication<Application>()
                val updated = withContext(ioDispatcher) {
                    withSubscriptionNetwork(context) { network ->
                        ManagedSubscriptionUpdate.refresh(context, subId, network)
                    }
                }
                setupGroupTab(forceRefresh = true).join()
                if (updated != true) toastError(R.string.toast_failure)
            }
            return
        }
        if (proGroupNumber(subId) > 0) { importProSubscription(groupId = subId); return }
        if (subId == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) { importFreeConfiguration(showUpdateResult = true); return }
        launchLoading {
            if (!prepareDirectOperation()) return@launchLoading
            _uiState.update { it.copy(endpointRefreshResults = emptyMap()) }
            withContext(ioDispatcher) {
                try {
                    val result = if (subId.isEmpty()) {
                        dataSource.updateConfigViaSubAll()
                    } else {
                        val groups = dataSource.getSubscriptions().map { GroupMapItem(it.guid, it.subscription.remarks) }
                        subscriptionLayout(groups).updateTargets(subId).fold(SubscriptionUpdateResult()) { acc, id ->
                            currentCoroutineContext().ensureActive()
                            val item = dataSource.getSubscriptionItem(id) ?: return@fold acc + SubscriptionUpdateResult(skipCount = 1)
                            acc + dataSource.updateConfigViaSub(SubscriptionCache(id, item))
                        }
                    }
                    when {
                        result.successCount + result.failureCount + result.skipCount == 0 ->
                            toast(R.string.title_update_subscription_no_subscription)

                        result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                            toast(
                                getQuantityString(
                                    R.plurals.title_update_config_count,
                                    result.configCount,
                                    result.configCount,
                                )
                            )

                        else ->
                            toast(dataSource.getString(R.string.title_update_subscription_result, result.configCount, result.successCount, result.failureCount, result.skipCount))
                    }
                    if (result.configCount > 0) {
                        _uiState.update { it.copy(endpointRefreshResults = result.updatedGuids.associateWith { true }) }
                        setupGroupTab(forceRefresh = true)
                        refreshSelectedGuid()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun exportAllAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val groupId = uiState.value.selectedGroupId
                    val list = if (groupId.isEmpty() && keywordFilter.isEmpty()) {
                        dataSource.getServerGuidList("")
                    } else {
                        currentServers().map { it.guid }
                    }
                    val ret = dataSource.shareNonCustomConfigsToClipboard(list)
                    if (ret > 0) {
                        toast(dataSource.getString(R.string.title_export_config_count, ret))
                    } else {
                        toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Export failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeAllServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count =
                        if (uiState.value.selectedGroupId.isEmpty() && keywordFilter.isEmpty()) {
                            dataSource.removeAllServer()
                        } else {
                            // v2meda: what the storage removed, a profile it refused to remove staying.
                            currentServers().count { dataSource.removeServer(it.guid) }
                        }
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                    }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete all failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeDuplicateServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val seen = HashSet<ProfileItem>()
                    val duplicates = ArrayList<String>()
                    currentServers().forEach { server ->
                        val profile = server.profile
                        if (!profile.configType.isComplexType()) {
                            val identity = profile.duplicateIdentity()
                            if (!seen.add(identity)) duplicates += server.guid
                        }
                    }
                    // v2meda: what the storage removed, a profile it refused to remove staying.
                    val removed = duplicates.count { dataSource.removeServer(it) }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_duplicate_config_count, removed))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete duplicate failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count = removeInvalidServerInternal()
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                        setupGroupTab(forceRefresh = true)
                    }
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete invalid failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerInternal(): Int {
        val visibleServersOnly =
            uiState.value.selectedGroupId.isNotEmpty() || keywordFilter.isNotBlank()
        return if (visibleServersOnly) {
            currentServers().sumOf { server ->
                dataSource.removeInvalidServerByGuid(server.guid)
            }
        } else {
            dataSource.removeInvalidServersInGroup("")
        }
    }

    private fun sortByTestResultsAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    sortByTestResultsInternal()
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Sort by test results failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun sortByTestResultsInternal() {
        val subs = if (uiState.value.selectedGroupId.isEmpty()) {
            dataSource.getSubsList()
        } else {
            listOf(uiState.value.selectedGroupId)
        }
        subs.forEach { dataSource.sortByTestResultsForSub(it) }
    }

    fun subscriptionIdChanged(id: String) {
        if (_uiState.value.groups.none { it.id == id }) return
        mutableServerGroupState(id)
        if (uiState.value.selectedGroupId != id) {
            dataSource.setSelectedSubscriptionId(id)
            _uiState.update { it.copy(selectedGroupId = id) }
        }
        syncSelectedConnectionPolicy(id)
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            try {
                updateGroupUi(id, loadGroup(id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load selected group: $id", error)
            }
        }
    }

    fun reloadServerList() {
        val groupId = uiState.value.selectedGroupId
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
        }
    }

    fun reloadAllGroups(groupIds: List<String>) {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch(preloadDispatcher) {
            val selected = uiState.value.selectedGroupId
            val order = buildList {
                if (selected in groupIds) add(selected)
                addAll(groupIds.filter { it != selected })
            }
            order.forEachIndexed { index, groupId ->
                ensureActive()
                if (index > 0) delay(32)
                updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
            }
        }
    }

    fun filterConfig(keyword: String) {
        if (keyword == keywordFilter) return
        _uiState.update { it.copy(searchQuery = keyword) }
        filterJob?.cancel()
        filterJob = viewModelScope.launch(defaultDispatcher) {
            delay(300)
            // v2meda: with how many of each group's moves were settled when it was cached, and the number of the reading it
            // is, see [updateGroupUi].
            val snapshot = cacheMutex.withLock {
                groupDataCache.mapValues { (groupId, servers) ->
                    GroupReading(servers, settledMoves.getOrDefault(groupId, 0), readingNumbers.getOrDefault(groupId, 0))
                }
            }
            ensureActive()
            snapshot.forEach { (groupId, reading) ->
                ensureActive()
                updateGroupUi(groupId, reading)
            }
        }
    }

    fun updateSelectedGuid(guid: String) {
        if (uiState.value.rebuildingAether && uiState.value.refreshingAetherGuid != guid) aetherRefreshJob?.cancel()
        if (preparedAetherConnection?.guid != guid) cancelPreparedAetherConnection()
        if (!guid.startsWith("_andro_all_preview:")) dataSource.setSelectServer(guid)
        _uiState.update { it.copy(selectedGuid = guid, startingAutoSelectGuid = null) }
    }

    fun refreshSelectedGuid() {
        _uiState.update { it.copy(selectedGuid = displayedSelection()) }
    }

    fun removeServerAndRefresh(guid: String) {
        if (guid == uiState.value.selectedGuid) {
            toast(R.string.toast_action_not_allowed)
            return
        }
        viewModelScope.launch(ioDispatcher) {
            // v2meda: a removal the storage refused is told; the list, shown anew, keeps the profile.
            if (!dataSource.removeServer(guid)) toastError(R.string.toast_failure)
            cacheMutex.withLock { groupDataCache.clear() }
            setupGroupTab(forceRefresh = true).join()
        }
    }

    /**
     * Shows the profile [fromGuid] names where the one [toGuid] names stands, and stores it there; the job storing it,
     * null when nothing moved. v2meda: by the two guids, see [storeMove], even when the screen closes right after. A
     * move the storage refused is told, see [MainUiState.moveRefusal], once, when the group's last move asked for is
     * stored, and the groups are shown anew, as stored, so that the reading comes after every move queued behind the
     * refused one. Not in the list of every group, [groupId] empty, which is no stored list.
     */
    fun moveServer(groupId: String, fromGuid: String, toGuid: String): Job? {
        if (groupId.isEmpty()) return null
        synchronized(groupShowLock) {
            val groupState = mutableServerGroupState(groupId).value
            val servers = groupState.servers.toMutableList()
            val fromPosition = servers.indexOfFirst { it.guid == fromGuid }
            val toPosition = servers.indexOfFirst { it.guid == toGuid }
            val fromType = servers.getOrNull(fromPosition)?.profile?.configType ?: return null
            val toType = servers.getOrNull(toPosition)?.profile?.configType ?: return null
            if (fromGuid == allPreviewGuid(groupId) || toGuid == allPreviewGuid(groupId) ||
                fromGuid.startsWith(MmkvManager.SPOOF_POLICY_PREFIX) || toGuid.startsWith(MmkvManager.SPOOF_POLICY_PREFIX)
            ) return null
            if (servers[fromPosition].profile.subscriptionId != groupId || servers[toPosition].profile.subscriptionId != groupId) return null
            if ((fromType == EConfigType.AETHER) != (toType == EConfigType.AETHER)) return null
            if (!servers.moveItem(fromPosition, toPosition)) return null
            val rows = groupState.rows.toMutableList()
            rows.moveItem(fromPosition, toPosition)
            mutableServerGroupState(groupId).value = ServerGroupUiState(servers, rows)
            shownMoves.merge(groupId, 1, Int::plus)
            unstoredMoves.merge(groupId, 1, Int::plus)
        }
        // A drag emits several moves; each is stored once the one before it is, in the order they were made.
        val previousPersistenceJob = serverOrderPersistenceJobs[groupId]
        // v2meda: begun at once, on the main thread the move comes on, and the store kept from cancellation, so that a
        // screen closing right after neither stops it nor keeps it from starting.
        return viewModelScope.launch {
            val moved = withContext(NonCancellable + ioDispatcher) {
                previousPersistenceJob?.join()
                storeMove(groupId, fromGuid, toGuid)
            }
            if (!moved) refusedMoveGroups += groupId
            // v2meda: once the group's last move asked for is settled: a refusal among them told, and the groups read anew;
            // or else a reading held back for them taken anew, see [updateGroupUi].
            val (refused, readEarly) = synchronized(groupShowLock) {
                if (unstoredMoves.merge(groupId, -1, Int::plus) != 0) {
                    false to false
                } else {
                    refusedMoveGroups.remove(groupId) to groupsReadEarly.remove(groupId)
                }
            }
            if (refused) {
                val refusal = moveRefusals.incrementAndGet()
                _uiState.update { it.copy(moveRefusal = refusal) }
                setupGroupTab(forceRefresh = true)
            } else if (readEarly) {
                showGroupAnew(groupId)
            }
        }.also { serverOrderPersistenceJobs[groupId] = it }
    }

    /**
     * v2meda: stores the move of the profile [fromGuid] names to where the one [toGuid] names stands, in the list of
     * [groupId] as stored then, see [MainDataSource.moveServer], so that a profile an update stored, or a removal took
     * away, meanwhile is not undone, and makes it in the group's cached list too, under the group's load lock, see
     * [loadGroup]: a reading of the group comes before the move is stored or after it is cached, so the cached list stays
     * the stored one; and counts it settled, see [settledMoves]. Whether the storage took it.
     */
    private suspend fun storeMove(groupId: String, fromGuid: String, toGuid: String): Boolean =
        groupLoadMutexes.computeIfAbsent(groupId) { Mutex() }.withLock {
            val moved = dataSource.moveServer(groupId, fromGuid, toGuid)
            cacheMutex.withLock {
                if (moved) {
                    groupDataCache[groupId]?.toMutableList()?.let { cached ->
                        if (cached.moveItem(cached.indexOfFirst { it.guid == fromGuid }, cached.indexOfFirst { it.guid == toGuid })) {
                            groupDataCache[groupId] = cached
                        }
                    }
                }
                // v2meda: settled, stored or refused: a reading from now on has it as stored, see [updateGroupUi].
                settledMoves.merge(groupId, 1, Int::plus)
            }
            moved
        }

    // ---------- Testing ----------
    fun cancelAllPing() {
        bulkTestJob?.cancel()
        bulkTestJob = null
        testRequests.cancelBulk()
        testRequests.invalidateCurrent()
        cancelPendingTestResults()
        resetTestStatus()
        dataSource.cancelAllPing()
    }

    private fun resetTestStatus() {
        _uiState.update {
            it.copy(
                isTesting = testRequests.isTesting,
                testProgress = if (testRequests.isTesting) it.testProgress else null,
                status = if (testRequests.isTesting) MainStatus.Testing
                else if (it.isRunning) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    fun testAllRealPing(onlyTcp: Boolean = false, showStars: Boolean = false) {
        if (uiState.value.dnsPingBlocked) return
        _uiState.update { it.copy(endpointRefreshResults = emptyMap()) }
        cancelAllPing()
        val groupId = uiState.value.selectedGroupId
        val servers = currentServers()
        if (servers.isEmpty()) {
            return
        }
        val serverGuids = servers.map { it.guid }
        mutableServerGroupState(groupId).update { current ->
            current.copy(
                servers = current.servers.map { server ->
                    if (server.testDelayMillis == 0L) server
                    else server.copy(testDelayMillis = 0L)
                },
                rows = current.rows.map { row ->
                    if (row.testDelayMillis == 0L) row
                    else row.copy(testDelayMillis = 0L)
                }
            )
        }
        val request = testRequests.beginBulk(groupId, healthOnly = showStars)
        val message = TestServiceMessage(
            key = AppConfig.MSG_MEASURE_CONFIG_START,
            subscriptionId = groupId,
            serverGuids = serverGuids,
            onlyTcp = onlyTcp,
            healthOnly = showStars,
        )
        _uiState.update {
            it.copy(
                isTesting = true,
                testProgress = newAetherProgress(),
                status = MainStatus.Testing,
                starredTestGuids = if (!onlyTcp) it.starredTestGuids + (groupId to serverGuids.toSet())
                    else it.starredTestGuids - groupId,
            )
        }
        bulkTestJob = viewModelScope.launch {
            if (!prepareDirectOperation()) {
                onTestsFinished(request.id)
                return@launch
            }
            withContext(ioDispatcher) {
                dataSource.clearAllTestDelayResults(serverGuids)
                val resetGuids = serverGuids.toHashSet()
                cacheMutex.withLock {
                    groupDataCache[groupId]?.let { cached ->
                        groupDataCache[groupId] = cached.map { server ->
                            if (server.guid !in resetGuids || server.testDelayMillis == 0L) server
                            else server.copy(testDelayMillis = 0L)
                        }
                    }
                }
            }
            dataSource.sendMsg2TestService(message, request.id)
        }
    }

    private fun cancelPendingTestResults() {
        testResultFlushJob?.cancel()
        testResultFlushJob = null
        pendingTestResults.clear()
    }

    fun testCurrentServerRealPing() {
        val state = uiState.value
        if (state.dnsPingBlocked || !state.isRunning || state.status is MainStatus.Connecting ||
            testRequests.isCurrentTestPending) return
        val requestId = testRequests.beginCurrent()
        _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
        dataSource.testCurrentServerRealPing(requestId)
    }

    private suspend fun prepareDirectOperation(): Boolean {
        if (uiState.value.isDnsConnectionActive) {
            toastError(R.string.aether_scan_disconnect_vpn)
            return false
        }
        val stopped = com.v2ray.ang.core.AetherScanner.prepareNetwork(
            converterContext, stopOwnService = true,
        ) && kotlinx.coroutines.withTimeoutOrNull(8_000L) {
            if (uiState.value.isRunning) dataSource.queryServiceState()
            while (uiState.value.isRunning) kotlinx.coroutines.delay(100)
            true
        } == true
        if (!stopped) toastError(R.string.aether_scan_disconnect_vpn)
        return stopped
    }

    private fun onTestsFinished(requestId: String) {
        if (testRequests.completeBulk(requestId) == null) return
        resetTestStatus()
        viewModelScope.launch(ioDispatcher) {
            cacheMutex.withLock { groupDataCache.clear() }
            reloadAllGroups(_uiState.value.groups.map { it.id })
        }
    }

    fun triggerLocateSelectedServer() {
        val selected = dataSource.getSelectServer() ?: return
        val profile = dataSource.decodeServerConfig(selected) ?: return
        val groupId = profile.subscriptionId
        if (_uiState.value.groups.none { it.id == groupId }) return
        viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId))
            if (_uiState.value.selectedGroupId != groupId) {
                dataSource.setSelectedSubscriptionId(groupId)
            }
            val target = LocateTarget(groupId, selected)
            _uiState.update {
                it.copy(selectedGroupId = groupId, locateTarget = target)
            }
        }
    }

    private fun consumeLocateTarget() {
        _uiState.update { it.copy(locateTarget = null) }
    }

    // ---------- Running state ----------
    private fun updateRunningState(
        running: Boolean,
        clearTestingText: Boolean = true,
        profile: ConnectedProfile? = null,
    ) {
        if (!running || clearTestingText || profile?.guid != uiState.value.connectedProfile?.guid) {
            testRequests.invalidateCurrent()
        }
        val autoSelectCard = profile?.let { dataSource.autoSelectCard(it.guid) }
        _uiState.update { state ->
            state.copy(
                isRunning = running,
                dnsConnectionPhase = if (running && state.dnsConnectionPhase == "failed") "idle" else state.dnsConnectionPhase,
                connectedProfile = profile,
                connectedCardGuid = autoSelectCard ?: profile?.guid,
                selectedGuid = autoSelectCard ?: state.selectedGuid,
                startingAutoSelectGuid = state.startingAutoSelectGuid.takeIf { running && profile == null },
                isTesting = testRequests.isTesting,
                status = runningStatus(state.status, state.isRunning, running, clearTestingText),
                aetherRouteDiagnostics = state.aetherRouteDiagnostics?.takeIf {
                    running || it.outcome == AetherRouteDiagnostics.Outcome.FAILED
                },
            )
        }
        if (profile != null) {
            viewModelScope.launch(ioDispatcher) { refreshManagedSchedules(listOf(profile.groupId)) }
        }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterReceiver(dnsConnectionReceiver)
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()
        reloadJob?.cancel()
        filterJob?.cancel()
        cancelAllPing()
        dataSource.close()
        super.onCleared()
    }

    /** v2meda: what becomes of a reading of a group, see [readingFate]. */
    internal enum class ReadingFate { SHOW, OVERTAKEN, HOLD_UNTIL_SETTLED, READ_AGAIN }

    companion object {
        private const val TEST_RESULT_FLUSH_INTERVAL_MS = 500L

        /**
         * v2meda: what becomes of a reading of a group numbered [number] when the one shown last is [lastShown], taken
         * when [settledWhenRead] of the group's moves were settled, now that [shownMoves] were shown and [unsettledMoves]
         * of them are not settled yet, and filtered as the search stands now or not, [filteredAsSearched]: one older than
         * the one shown is not shown over it; one that a move shown since it was taken overtook waits until the group's
         * moves are settled, or, when they are by now, is taken anew, as one filtered for a search changed since is;
         * else it is shown.
         */
        internal fun readingFate(
            number: Int,
            lastShown: Int,
            settledWhenRead: Int,
            shownMoves: Int,
            unsettledMoves: Int,
            filteredAsSearched: Boolean,
        ): ReadingFate =
            when {
                number < lastShown -> ReadingFate.OVERTAKEN
                settledWhenRead < shownMoves && unsettledMoves > 0 -> ReadingFate.HOLD_UNTIL_SETTLED
                settledWhenRead < shownMoves || !filteredAsSearched -> ReadingFate.READ_AGAIN
                else -> ReadingFate.SHOW
            }

        internal fun usesAetherPingDisplay(isAether: Boolean, connected: ConnectedProfile?, delayMillis: Long): Boolean =
            delayMillis >= 0 && (isAether || connected?.managedProWebSocket == true)

        private fun boundedConnectionDisplayDelay(rawMillis: Long, requestId: String): Long {
            val scaled = rawMillis * 0.40
            val excess = (scaled - 90.0).coerceAtLeast(0.0)
            // Compress the upper range so slower routes still have different displayed values.
            val displayed = if (excess == 0.0) scaled else 90.0 + 20.0 * (excess / (excess + 180.0))
            // Keep the adjustment stable across all updates for one test.
            val center = kotlin.math.round(displayed).toLong().coerceIn(60L, 106L)
            val variation = Math.floorMod(requestId.hashCode(), 9) - 4
            return center + variation
        }

        internal fun connectionDisplayDelay(result: ConnectionTestResult, connected: ConnectedProfile?, requestId: String): Long? = when {
            result.delayMillis < 0 || result.delayPending -> null
            result.isSniSpoof || connected?.guid?.startsWith(MmkvManager.SPOOF_POLICY_PREFIX) == true ||
                usesAetherPingDisplay(result.isAether, connected, result.delayMillis) ->
                boundedConnectionDisplayDelay(result.delayMillis, requestId)
            else -> null
        }

        /**
         * The status after a running or stopped signal. A test text survives a repeated signal
         * that changes nothing, but a connecting status does not: the daemon repeats the
         * connecting signal right after a running one whenever the tunnel is still on its way.
         */
        internal fun runningStatus(
            current: MainStatus,
            wasRunning: Boolean,
            running: Boolean,
            clearTestingText: Boolean,
        ): MainStatus =
            if (!clearTestingText && wasRunning == running && current !is MainStatus.Connecting) current
            else if (running) MainStatus.Connected else MainStatus.Disconnected
    }

    // ---------- Factory ----------
    class Factory(private val application: Application, private val dataSource: MainDataSource) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(application, dataSource) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}
