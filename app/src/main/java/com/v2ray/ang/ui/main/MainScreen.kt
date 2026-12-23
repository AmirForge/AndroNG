package com.v2ray.ang.ui.main

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.animateContentSize
import androidx.compose.material3.TextButton
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.proGroupNumber
import com.v2ray.ang.ui.compose.QRCodeDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@Composable
fun MainScreen(
    mainViewModel: MainViewModel,
    onAction: (MainAction) -> Unit,
    onNavigate: (MainDestination) -> Unit,
    startupVisible: Boolean = false,
    findingExitRoute: Boolean = false,
) {
    val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()
    uiState.converter?.let { converter ->
        ConfigConverterScreen(converter, uiState, onAction)
        return
    }
    val tabs = remember(uiState.groups) { subscriptionLayout(uiState.groups) }
    val groups = tabs.pages
    var expandedGroupId by rememberSaveable { mutableStateOf<String?>(null) }
    val pagerGroups = remember(tabs, expandedGroupId, uiState.selectedGroupId) {
        tabs.parents.flatMap { parent ->
            if (parent.id == expandedGroupId) {
                listOf(parent) + tabs.children[parent.id].orEmpty()
            } else {
                // Keep the currently selected child visible when its menu closes,
                // using its parent's single page slot.
                listOf(tabs.children[parent.id].orEmpty().firstOrNull { it.id == uiState.selectedGroupId } ?: parent)
            }
        }
    }
    val onboardingGuide = uiState.homeSetup == HomeSetup.GUIDE
    val isLoading by mainViewModel.isLoading.collectAsStateWithLifecycle()
    val isRunning = uiState.isRunning
    val isConnecting = uiState.status is MainStatus.Connecting
    var connectTapped by remember { mutableStateOf(false) }
    LaunchedEffect(connectTapped, isRunning, isConnecting) {
        if (connectTapped) {
            if (!isRunning && !isConnecting) delay(2500)
            connectTapped = false
        }
    }
    val showConnectionAnimation = connectTapped || findingExitRoute || isRunning || isConnecting
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, uiState.selectedGroupId) {
        val group = uiState.selectedGroupId
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                mainViewModel.refreshHeaderSubscriptionStatus(group)
                delay(45_000L)
            }
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(60_000L)
                onAction(MainAction.RefreshControlPanel)
            }
        }
    }
    LaunchedEffect(uiState.aetherConnectionRequest, lifecycleOwner) {
        uiState.aetherConnectionRequest?.let { guid ->
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                onAction(MainAction.ConnectPreparedAether(guid))
            }
        }
    }
    val hapticFeedback = LocalHapticFeedback.current
    val rebuildingGuid = uiState.refreshingAetherGuid.takeIf { uiState.rebuildingAether }
    // Keep feedback owned by the visible screen even when the refreshed card scrolls offscreen.
    LaunchedEffect(rebuildingGuid, lifecycleOwner, hapticFeedback) {
        if (rebuildingGuid != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                pulseAetherRefreshHaptics {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
            }
        }
    }
    var refreshBurstOrigin by remember { mutableStateOf(Rect.Zero) }
    val connected = uiState.connectedProfile
    val dnsPhase = uiState.dnsConnectionPhase
    val dnsActive = uiState.isDnsConnectionActive
    val dnsStatus = when (dnsPhase) {
        "connected" -> stringResource(R.string.soar_connected)
        "failed" -> stringResource(R.string.dns_bridge_cannot_connect)
        else -> stringResource(R.string.soar_checking)
    }
    val dnsProgress = if (uiState.dnsConnectionTotal > 0) {
        "${uiState.dnsConnectionAttempt}/${uiState.dnsConnectionTotal} ${dnsStatus}"
    } else dnsStatus
    val displayText = when {
        dnsActive -> dnsProgress
        findingExitRoute && !isConnecting && !isRunning -> stringResource(R.string.aether_finding_exit_route)
        dnsPhase == "failed" && !isRunning -> dnsProgress
        else -> mainViewModel.formatStatus(uiState.status)
    }
    val selectedGuid = uiState.selectedGuid
    val doubleColumnDisplay = uiState.doubleColumnDisplay
    val confirmRemove = uiState.confirmRemove
    val shareQRCodeBitmap = uiState.shareQRCodeBitmap
    uiState.controlPanel.update?.let { ControlPanelUpdateDialog(it, onAction) }

    // v2meda: a move of a profile the storage refused is told once, each refusal by its number, so that one set again
    // right after the last was told is told too; the groups are shown anew, as stored.
    val context = LocalContext.current
    val failureText = stringResource(R.string.toast_failure)
    val moveRefusal = uiState.moveRefusal
    LaunchedEffect(moveRefusal) {
        if (moveRefusal != null) {
            context.toastError(failureText)
            onAction(MainAction.MoveRefusalShown(moveRefusal))
        }
    }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    val searchQuery = uiState.searchQuery
    val showSearch = searchExpanded || searchQuery.isNotEmpty()
    var showScanModes by rememberSaveable { mutableStateOf(false) }
    var showDelAllConfirm by remember { mutableStateOf(false) }
    var showDelDuplicateConfirm by remember { mutableStateOf(false) }
    var showDelInvalidConfirm by remember { mutableStateOf(false) }
    var showRemoveConfirm by rememberSaveable(stateSaver = ServerDeleteTarget.Saver) {
        mutableStateOf<ServerDeleteTarget?>(null)
    }

    var shareTarget by remember { mutableStateOf<Triple<String, ProfileItem, Boolean>?>(null) }
    val removeServer: (String, String) -> Unit = { guid, profileName ->
        if (confirmRemove) {
            showRemoveConfirm = ServerDeleteTarget(guid, profileName)
        } else {
            onAction(MainAction.RemoveServer(guid))
        }
    }

    val pagerState = androidx.compose.runtime.key(pagerGroups.map { it.id }) {
        rememberPagerState(
            initialPage = pagerGroups.indexOfFirst { it.id == uiState.selectedGroupId }.coerceAtLeast(0),
            pageCount = { pagerGroups.size.coerceAtLeast(1) },
        )
    }
    val coachAnchors = remember { HomeCoachAnchors() }
    var coachStep by rememberSaveable { mutableStateOf<HomeCoachStep?>(null) }
    var coachGuid by rememberSaveable { mutableStateOf<String?>(null) }
    var coachScanOpen by rememberSaveable { mutableStateOf(false) }
    val activeCoachStep = coachStep.takeIf { uiState.showHomeCoach }
    val activePageId = pagerGroups.getOrNull(pagerState.settledPage)?.id
    val coachConfig = if (uiState.showHomeCoach && coachStep == null) coachAnchors.firstConfig() else null
    val canIntroduceCoach = !startupVisible && coachConfig != null && coachAnchors.find(HomeCoachStep.Radar) != null &&
        !showSearch && !showScanModes && !isLoading && !uiState.isCreatingAether &&
        !uiState.isTesting && uiState.pendingExternalImport == null && !uiState.proDialog && !uiState.usageOpen &&
        uiState.proInfoGroup == null && !uiState.andromedaOpen && !uiState.diagnosticDialog &&
        uiState.controlPanel.update == null && !drawerState.isOpen && !pagerState.isScrollInProgress &&
        activePageId == uiState.selectedGroupId && !showDelAllConfirm && !showDelDuplicateConfirm &&
        !showDelInvalidConfirm && showRemoveConfirm == null && shareTarget == null && shareQRCodeBitmap == null
    LaunchedEffect(coachConfig, canIntroduceCoach) {
        if (coachConfig != null && canIntroduceCoach) {
            delay(350)
            if (coachAnchors.find(HomeCoachStep.Radar) != null &&
                coachAnchors.find(HomeCoachStep.Refresh, coachConfig) != null &&
                coachAnchors.find(HomeCoachStep.Bolt, coachConfig) != null
            ) {
                coachGuid = coachConfig
                coachStep = HomeCoachStep.Radar
            }
        }
    }
    val dismissCoach = {
        coachStep = null
        coachScanOpen = false
        coachGuid = null
        onAction(MainAction.DismissHomeCoach)
    }

    val lazyListStates = remember { mutableStateMapOf<String, LazyListState>() }
    val lazyGridStates = remember { mutableStateMapOf<String, LazyGridState>() }

    LaunchedEffect(groups) {
        val validGroupIds = groups.map { it.id }.toSet()
        lazyListStates.keys.retainAll(validGroupIds)
        lazyGridStates.keys.retainAll(validGroupIds)
    }

    LaunchedEffect(pagerGroups, uiState.selectedGroupId, pagerState) {
        if (pagerGroups.isEmpty()) return@LaunchedEffect
        val selectedIndex = pagerGroups.indexOfFirst { it.id == uiState.selectedGroupId }
            .takeIf { it >= 0 } ?: 0
        if (!pagerState.isScrollInProgress && pagerState.settledPage != selectedIndex) {
            pagerState.scrollToPage(selectedIndex)
        }
    }

    val latestGroups by rememberUpdatedState(pagerGroups)
    // Height of the floating connection bar, so the server lists can scroll clear of it.
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }
    var progressHeightPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect { page ->
                val currentGroups = latestGroups
                if (page in currentGroups.indices) {
                    val id = currentGroups[page].id
                    val owner = tabs.owner[id] ?: id
                    if (expandedGroupId != null && expandedGroupId != owner) expandedGroupId = null
                    onAction(MainAction.SelectGroup(id))
                }
            }
    }

    MainDialogs(
        showDelAllConfirm = showDelAllConfirm,
        onDismissDelAll = { showDelAllConfirm = false },
        onConfirmDelAll = { showDelAllConfirm = false; onAction(MainAction.RemoveAllServers) },
        showDelDuplicateConfirm = showDelDuplicateConfirm,
        onDismissDelDuplicate = { showDelDuplicateConfirm = false },
        onConfirmDelDuplicate = { showDelDuplicateConfirm = false; onAction(MainAction.RemoveDuplicateServers) },
        showDelInvalidConfirm = showDelInvalidConfirm,
        onDismissDelInvalid = { showDelInvalidConfirm = false },
        onConfirmDelInvalid = { showDelInvalidConfirm = false; onAction(MainAction.RemoveInvalidServers) },
        showRemoveConfirm = showRemoveConfirm,
        onDismissRemove = { showRemoveConfirm = null },
        onConfirmRemove = { guid -> showRemoveConfirm = null; onAction(MainAction.RemoveServer(guid)) }
    )

    if (shareTarget != null) {
        val (guid, profile, more) = shareTarget!!
        ShareMethodDialog(
            guid = guid,
            profile = profile,
            more = more,
            onDismiss = { shareTarget = null },
            onAction = onAction,
            onRemove = removeServer,
        )
    }
    if (shareQRCodeBitmap != null) {
        QRCodeDialog(bitmap = shareQRCodeBitmap, onDismiss = { onAction(MainAction.DismissQRCodeDialog) })
    }

    if (uiState.andromedaOpen) AndromedaEasterEgg(onDismiss = { onAction(MainAction.DismissAndromeda) })
    val showCoachScan = activeCoachStep == HomeCoachStep.Radar && coachScanOpen
    if (showScanModes || showCoachScan) {
        RadarScanSheet(
            schedule = uiState.effectiveRouteRefresh(),
            dnsBridgeEnabled = uiState.dnsBridgeEnabled,
            dnsBridgeLoading = uiState.dnsBridgeLoading,
            dnsBridgeEngines = uiState.dnsBridgeEngines,
            dnsBridgeEngine = uiState.dnsBridgeEngine,
            dnsBridgeResolverCount = uiState.dnsBridgeResolverCount,
            dnsConnectionActive = dnsActive,
            canSwitchRoute = uiState.isRunning && uiState.connectedProfile?.supportsRouteRefresh == true,
            onAction = onAction,
            onDismiss = {
                if (showCoachScan) coachScanOpen = false else showScanModes = false
            },
            onCoachNext = if (showCoachScan) ({
                coachScanOpen = false
                coachStep = HomeCoachStep.Refresh
            }) else null,
            onCoachSkip = dismissCoach,
        )
    }

    if (uiState.pendingExternalImport != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { onAction(MainAction.DismissExternalImport) },
            title = { Text(stringResource(R.string.external_import_title)) },
            text = { Text(stringResource(R.string.external_import_message)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { onAction(MainAction.ConfirmExternalImport) }) {
                    Text(stringResource(R.string.external_import_accept))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { onAction(MainAction.DismissExternalImport) }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    if (uiState.proDialog) ProCodeDialog(uiState, onAction)
    if (uiState.homeSetup == HomeSetup.CHOOSE_CONFIG && !startupVisible && !uiState.proDialog && !isLoading && !uiState.isCreatingAether) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.home_setup_choose)) },
            text = uiState.homeFreeImportError?.let { message ->
                { Text(stringResource(message), color = MaterialTheme.colorScheme.error) }
            },
            confirmButton = {
                Button(onClick = { onAction(MainAction.OpenProSubscription) }) {
                    Text(stringResource(R.string.home_pro_code))
                }
            },
            dismissButton = {
                TextButton(onClick = { onAction(MainAction.ImportFreeConfiguration) }) {
                    Text(stringResource(R.string.control_panel_free_config))
                }
            },
        )
    }
    val proInfoGroup = groups.firstOrNull { it.id == uiState.proInfoGroup }
    if (proInfoGroup != null) {
        ProInfoSheet(
            subscriptionName = proInfoGroup.remarks,
            usage = uiState.liveSubscriptionStatus[proInfoGroup.id] ?: proInfoGroup.usageInfo,
            decoyUsage = uiState.decoyDailyUsage[proInfoGroup.id],
            schedule = uiState.effectiveRouteRefresh(proInfoGroup.id).takeIf { it.enabled },
            nextSubscriptionUpdateAt = proInfoGroup.nextSubscriptionUpdateAt,
            onDismiss = { onAction(MainAction.CloseProInfo) },
            onReport = { onAction(MainAction.OpenUsageReportForGroup(proInfoGroup.id)) },
        )
    }
    if (uiState.usageOpen) UsageReportDialog(uiState, onAction)
    if (uiState.diagnosticDialog) DiagnosticOutRuleDialog(uiState, onAction)

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = activeCoachStep == null,
        drawerContent = {
            MainDrawerContent(
                drawerState = drawerState,
                tutorialsUrl = uiState.controlPanel.tutorialsUrl,
                onNavigate = { route ->
                    scope.launch { drawerState.close() }
                    onNavigate(route)
                },
                onAction = { action ->
                    if (action == MainAction.OpenProSubscription || action == MainAction.OpenUsageReport ||
                        action == MainAction.BuildDiagnosticConfigs || action is MainAction.OpenSubscriptionLink
                    ) scope.launch { drawerState.close() }
                    onAction(action)
                },
            )
        }
    ) {
        val colors = MaterialTheme.colorScheme
        HomeCoachLayer(
            anchors = coachAnchors.takeIf { uiState.showHomeCoach },
            step = activeCoachStep,
            target = activeCoachStep?.let { step ->
                if (step == HomeCoachStep.Radar) coachAnchors.find(step)
                else coachGuid?.let { coachAnchors.find(step, it) }
            },
            panelOpen = showCoachScan,
            onSkip = dismissCoach,
            onNext = {
                when (activeCoachStep) {
                    HomeCoachStep.Radar -> coachScanOpen = true
                    HomeCoachStep.Refresh -> coachStep = HomeCoachStep.Bolt
                    HomeCoachStep.Bolt -> dismissCoach()
                    null -> Unit
                }
            },
        ) { backdrop ->
        Scaffold(
            modifier = backdrop.drawWithCache {
                val radius = maxOf(size.width, size.height) * 0.74f
                val headerLight = Brush.radialGradient(
                    listOf(colors.primaryContainer, Color.Transparent),
                    center = Offset(size.width * 0.08f, 0f),
                    radius = radius.coerceAtLeast(1f),
                )
                val dockLight = Brush.radialGradient(
                    listOf(colors.primaryContainer, Color.Transparent),
                    center = Offset(size.width * 0.82f, size.height),
                    radius = (radius * 0.78f).coerceAtLeast(1f),
                )
                val roseLight = Brush.radialGradient(
                    listOf(colors.primary.copy(alpha = .19f), Color.Transparent),
                    center = Offset(size.width * .38f, size.height * .30f),
                    radius = (size.width * .46f).coerceAtLeast(1f),
                )
                onDrawBehind {
                    drawRect(colors.background)
                    drawRect(headerLight)
                    drawRect(dockLight)
                    drawRect(roseLight)
                }
            },
            containerColor = Color.Transparent,
            contentColor = colors.onBackground,
            contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
            topBar = {
                MainTopBar(
                    isLoading = isLoading || uiState.isCreatingAether,
                    isPro = uiState.isPro,
                    isTesting = uiState.isTesting,
                    pingEnabled = !uiState.dnsPingBlocked,
                    refreshingEndpoints = uiState.refreshingAllEndpoints,
                    showSearch = showSearch,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { onAction(MainAction.Search(it)) },
                    onSearchClose = {
                        onAction(MainAction.Search(""))
                        searchExpanded = false
                    },
                    onSearchToggle = { show -> searchExpanded = show },
                    onMenuClick = { scope.launch { drawerState.open() } },
                    onAction = { action ->
                        if (action == MainAction.RefreshAllAetherEndpoints) showScanModes = true else onAction(action)
                    },
                    onMoreMenuAction = { action ->
                        when (action) {
                            MainMoreMenuAction.RestartService -> onAction(MainAction.RestartService)
                            MainMoreMenuAction.DeleteAll -> showDelAllConfirm = true
                            MainMoreMenuAction.DeleteDuplicate -> showDelDuplicateConfirm = true
                            MainMoreMenuAction.DeleteInvalid -> showDelInvalidConfirm = true
                            MainMoreMenuAction.ExportAll -> onAction(MainAction.ExportAll)
                            MainMoreMenuAction.LocateSelected -> onAction(MainAction.LocateSelectedServer)
                            MainMoreMenuAction.SortByTestResults -> onAction(MainAction.SortByTestResults)
                            MainMoreMenuAction.TestAllRealPing -> onAction(MainAction.TestRealAllServers)
                            MainMoreMenuAction.UpdateSubscriptions -> onAction(MainAction.UpdateSubscriptions)
                        }
                    }
                )
            },
            floatingActionButton = {},
        ) { innerPadding ->
            val layoutDirection = LocalLayoutDirection.current
            val bottomBarHeight = with(LocalDensity.current) { bottomBarHeightPx.toDp() }
            val progress = uiState.aetherProgress
            val progressClearance = if (progress == null) 0.dp else with(LocalDensity.current) {
                progressHeightPx.toDp() + 12.dp
            }

            Box(Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        // No bottom padding: the lists run behind the floating connection bar.
                        .padding(
                            start = innerPadding.calculateStartPadding(layoutDirection),
                            top = innerPadding.calculateTopPadding(),
                            end = innerPadding.calculateEndPadding(layoutDirection)
                        )
                ) {
                    if (!showSearch) {
                        val usage = uiState.liveSubscriptionStatus[uiState.selectedGroupId]
                            ?: groups.firstOrNull { it.id == uiState.selectedGroupId }?.usageInfo
                        var expired by remember(usage?.expire) {
                            mutableStateOf(usage?.let { buildSubscriptionInfoUiModel(it, System.currentTimeMillis()).expired } == true)
                        }
                        LaunchedEffect(usage?.expire) {
                            val expiry = usage?.expire?.takeIf { it > 0 } ?: return@LaunchedEffect
                            while (!expired) {
                                val remaining = expiry - System.currentTimeMillis() / 1000
                                if (remaining <= 0) expired = true
                                else delay(remaining.coerceAtMost(60) * 1000)
                            }
                        }
                        HomeHeader(
                            expired = expired || (usage != null && usage.total > 0L && usage.used >= usage.total),
                            expiresAt = usage?.expire ?: 0L,
                            updateUrl = uiState.headerUpdateUrl,
                            animateGalaxy = showConnectionAnimation,
                            importing = isLoading || uiState.isCreatingAether,
                            energised = uiState.rebuildingAether,
                            selectedGroupId = uiState.selectedGroupId,
                            decoyUnsupported = uiState.decoyUnsupported && HighestUpload.isPanelAll(uiState.selectedGroupId),
                            proActionOpen = uiState.proDialog || proInfoGroup?.id == uiState.selectedGroupId,
                            onAction = onAction,
                        )
                        uiState.controlPanel.banner?.let { banner ->
                            ControlPanelBannerCard(
                                banner = banner,
                                onAction = onAction,
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 6.dp),
                            )
                        }
                    }
                    if (groups.isNotEmpty()) GroupTabBar(
                            tabs = tabs,
                            selectedId = pagerGroups.getOrNull(pagerState.currentPage)?.id,
                            expanded = expandedGroupId,
                            onExpandedChange = { expandedGroupId = it },
                            onTabClick = { targetId ->
                                if (!onboardingGuide && groups.any { it.id == targetId }) {
                                    val targetOwner = tabs.owner[targetId] ?: targetId
                                    if (expandedGroupId != targetOwner) expandedGroupId = null
                                    onAction(MainAction.SelectGroup(targetId))
                                }
                            }
                    ) {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        userScrollEnabled = !onboardingGuide,
                        beyondViewportPageCount = 0,
                        key = { page -> pagerGroups.getOrNull(page)?.id ?: "group-page-$page" }
                    ) { page ->
                        val group = pagerGroups.getOrNull(page) ?: return@HorizontalPager

                        CompositionLocalProvider(
                            LocalHomeCoachAnchors provides coachAnchors.takeIf {
                                uiState.showHomeCoach && group.id == activePageId
                            },
                        ) {
                        GroupPagerPage(
                            groupId = group.id,
                            starredTestGuids = uiState.starredTestGuids[group.id].orEmpty(),
                            endpointRefreshResults = uiState.endpointRefreshResults,
                            decoyUnsupported = uiState.decoyUnsupported,
                            decoyQuotaReached = uiState.decoyDailyUsage.filterValues { it.reached }.keys,
                            mainViewModel = mainViewModel,
                            selectedGuid = selectedGuid,
                            connectedGuid = uiState.connectedCardGuid,
                            startingAutoSelect = uiState.startingAutoSelectGuid != null ||
                                (isRunning && connected == null && selectedGuid?.startsWith("_andro_all_preview:") == true),
                            isPreparingAether = uiState.isCreatingAether || isLoading,
                            refreshingAetherGuid = uiState.refreshingAetherGuid,
                            rebuildingAether = uiState.rebuildingAether,
                            locateTarget = uiState.locateTarget,
                            doubleColumnDisplay = doubleColumnDisplay,
                            searchQuery = searchQuery,
                            lazyListStates = lazyListStates,
                            lazyGridStates = lazyGridStates,
                            onSelectServer = { guid -> onAction(MainAction.SelectServer(guid)) },
                            onEditServer = { guid, profile -> onAction(MainAction.EditServer(guid, profile)) },
                            onRefreshAether = { guid, rebuild, bounds ->
                                if (!uiState.isCreatingAether && !isLoading) {
                                    if (rebuild) refreshBurstOrigin = bounds
                                    if (guid.startsWith("_andro_all_preview:") ||
                                        guid.startsWith(com.v2ray.ang.handler.MmkvManager.SPOOF_POLICY_PREFIX)
                                    ) {
                                        if (!uiState.rebuildingAether) {
                                            onAction(MainAction.StartAutomaticConnection(guid))
                                        }
                                    } else onAction(MainAction.RefreshAetherProfile(guid, rebuild))
                                }
                            },
                            onAutoAction = { connected -> onAction(if (connected) MainAction.ToggleService else MainAction.CancelPreparation) },
                            onShareServer = { guid, profile ->
                                shareTarget = Triple(guid, profile, false)
                            },
                            onMoreServer = { guid, profile ->
                                shareTarget = Triple(guid, profile, true)
                            },
                            onRemoveServer = removeServer,
                            usageInfo = group.usageInfo.takeUnless { proGroupNumber(group.id) > 0 },
                            groupTitle = group.remarks,
                            onOpenLink = { url -> onAction(MainAction.OpenSubscriptionLink(url)) },
                            contentPadding = PaddingValues(
                                start = 14.dp,
                                top = 4.dp,
                                end = 14.dp,
                                bottom = bottomBarHeight + progressClearance + 8.dp
                            )
                        )
                        }
                    }
                    }
                }
                if (progress != null) {
                    AetherProgressPanel(
                        progress = progress,
                        onStop = { onAction(MainAction.CancelPreparation) },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(start = 16.dp, end = 16.dp, bottom = bottomBarHeight + 12.dp)
                            .onSizeChanged { progressHeightPx = it.height },
                    )
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .onSizeChanged { bottomBarHeightPx = it.height },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    uiState.aetherRouteDiagnostics?.takeUnless { dnsActive }?.let { diagnostics ->
                        val directNetwork = uiState.directNetworkDiagnostics
                        ConnectionDiagnosticsCard(
                            directNetwork?.let { diagnostics.copy(operatorName = it.operatorName, asn = it.asn) } ?: diagnostics,
                            showDetails = BuildConfig.DEBUG,
                        )
                    }
                    MainBottomBar(
                        displayText = displayText,
                        status = uiState.status,
                        scanningList = uiState.testProgress != null,
                        isRunning = isRunning || dnsActive || findingExitRoute,
                        canConnect = uiState.canStartConnection,
                        animateStars = showConnectionAnimation || dnsActive,
                        dnsProgress = dnsActive || dnsPhase == "failed" && !isRunning,
                        pingEnabled = !uiState.dnsPingBlocked && !findingExitRoute,
                        onAction = { action ->
                            if (action == MainAction.ToggleService && !isRunning && selectedGuid != null && uiState.canStartConnection) {
                                connectTapped = true
                            }
                            onAction(action)
                        },
                    )
                }
                if (uiState.rebuildingAether && progress != null && refreshBurstOrigin.width > 0f) {
                    ConfigRefreshFlare(
                        originInRoot = refreshBurstOrigin,
                        startedAt = progress.startedAt,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
        }
    }
}

internal suspend fun pulseAetherRefreshHaptics(onPulse: () -> Unit) {
    while (currentCoroutineContext().isActive) {
        delay(900)
        onPulse()
    }
}

@Composable
private fun HomeHeader(
    expired: Boolean,
    expiresAt: Long,
    updateUrl: String?,
    animateGalaxy: Boolean,
    importing: Boolean,
    energised: Boolean,
    selectedGroupId: String,
    proActionOpen: Boolean,
    decoyUnsupported: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val compactHeight = LocalConfiguration.current.screenHeightDp < 480
    val colors = MaterialTheme.colorScheme
    val galaxyActionLabel = stringResource(R.string.andromeda_galaxy_action)
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp)) {
        Box(Modifier.fillMaxWidth()) {
            val artwork = Modifier.fillMaxWidth(.64f).fillMaxHeight().align(Alignment.CenterEnd)
                .offset(y = if (compactHeight) (-4).dp else (-3).dp)
                .semantics { contentDescription = galaxyActionLabel }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                    role = Role.Button, onClickLabel = galaxyActionLabel) { onAction(MainAction.GalaxyTapped) }
            var displayedExpired by remember { mutableStateOf(expired) }
            val artworkScale = remember { Animatable(1f) }
            LaunchedEffect(expired) {
                if (displayedExpired != expired) {
                    artworkScale.animateTo(.035f, tween(170, easing = FastOutSlowInEasing))
                    displayedExpired = expired
                }
                artworkScale.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
            }
            Box(Modifier.matchParentSize()) {
                Box(artwork) {
                    val scaledArtwork = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = artworkScale.value
                        scaleY = artworkScale.value
                    }
                    if (decoyUnsupported) androidx.compose.runtime.key(selectedGroupId) { DecoyCompatibilityGalaxy(scaledArtwork) }
                    else if (displayedExpired) ExpiredSubscriptionPlanet(scaledArtwork)
                    else ConnectionGalaxy(animated = animateGalaxy, energised = energised, modifier = scaledArtwork)
                }
            }
            Column(Modifier.fillMaxWidth(.76f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = if (compactHeight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onBackground,
                )
                val proGroup = proGroupNumber(selectedGroupId) > 0
                HeaderProButton(
                    proGroup = proGroup,
                    expiresAt = expiresAt,
                    expired = expired,
                    actionOpen = proActionOpen && !decoyUnsupported,
                    unavailable = decoyUnsupported,
                    modifier = Modifier.padding(top = 3.dp, bottom = 5.dp),
                ) {
                    onAction(if (proGroup) MainAction.OpenProInfo(selectedGroupId) else MainAction.OpenProSubscription)
                }
            }
        }
        val freeConfigurationPage = isFreeConfigurationPage(selectedGroupId)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HomeShortcut(
                title = stringResource(R.string.home_import_clipboard),
                icon = R.drawable.ic_copy,
                modifier = Modifier.weight(1f, fill = false),
            ) { onAction(MainAction.ImportClipboard) }
            val label = when {
                freeConfigurationPage -> R.string.control_panel_free_config
                expired -> R.string.subscription_expired_header
                else -> R.string.home_update_list
            }
            AndroLiquidShortcut(
                label = label,
                enabled = !importing && !expired,
                modifier = Modifier.weight(1f, fill = false),
                compact = true,
                homeHeader = true,
            ) {
                onAction(if (freeConfigurationPage) MainAction.ImportFreeConfiguration else MainAction.UpdateGroupSubscription(selectedGroupId))
            }
            if (updateUrl != null) {
                val updateDescription = stringResource(R.string.andro_header_update)
                TextButton(onClick = { onAction(MainAction.OpenSubscriptionLink(updateUrl)) },
                    modifier = Modifier.size(52.dp),
                    contentPadding = PaddingValues(0.dp)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_nova_update),
                        contentDescription = updateDescription,
                        modifier = Modifier.size(36.dp),
                        tint = Color.Unspecified,
                    )
                }
            }
        }
    }
}

internal fun isFreeConfigurationPage(groupId: String): Boolean =
    groupId.isEmpty() || groupId == com.v2ray.ang.AppConfig.DEFAULT_SUBSCRIPTION_ID

@Composable
private fun HomeShortcut(title: String, icon: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(0.75.dp, colors.primary.copy(alpha = 0.58f)),
        modifier = modifier.animateContentSize(tween(180)),
    ) {
        Row(
            modifier = Modifier.height(HomeHeaderButtonHeight).padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = colors.primary,
            )
            HomeShortcutLabel(title)
        }
    }
}




