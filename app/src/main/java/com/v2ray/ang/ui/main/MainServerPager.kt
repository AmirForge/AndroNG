package com.v2ray.ang.ui.main

import com.v2ray.ang.handler.isManagedTlsRestricted
import com.v2ray.ang.extension.isComplexType

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.ui.compose.ReorderableGridItem
import com.v2ray.ang.ui.compose.ReorderableListItem
import com.v2ray.ang.ui.compose.verticalScrollbar
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@Composable
private fun AetherRefreshIcon(spinning: Boolean, label: String) {
    val rotation = if (spinning) {
        rememberInfiniteTransition(label = "Profile refresh").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
            label = "Refresh rotation",
        )
    } else null
    Icon(
        painterResource(R.drawable.ic_refresh_24dp),
        contentDescription = label,
        modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = rotation?.value ?: 0f },
    )
}

@Composable
fun GroupPagerPage(
    groupId: String,
    starredTestGuids: Set<String>,
    endpointRefreshResults: Map<String, Boolean>,
    decoyUnsupported: Boolean,
    decoyQuotaReached: Set<String>,
    mainViewModel: MainViewModel,
    selectedGuid: String?,
    connectedGuid: String?,
    startingAutoSelect: Boolean,
    isPreparingAether: Boolean,
    refreshingAetherGuid: String?,
    rebuildingAether: Boolean,
    locateTarget: LocateTarget?,
    doubleColumnDisplay: Boolean,
    searchQuery: String,
    lazyListStates: MutableMap<String, LazyListState>,
    lazyGridStates: MutableMap<String, LazyGridState>,
    onSelectServer: (String) -> Unit,
    onEditServer: (String, ProfileItem) -> Unit,
    onRefreshAether: (String, Boolean, Rect) -> Unit,
    onShareServer: (String, ProfileItem) -> Unit,
    onMoreServer: (String, ProfileItem) -> Unit,
    onRemoveServer: (String, String) -> Unit,
    usageInfo: SubscriptionUsageInfo?,
    groupTitle: String,
    onOpenLink: (String) -> Unit,
    contentPadding: PaddingValues,
    onAutoAction: (Boolean) -> Unit,
) {
    val groupStateFlow = remember(groupId) {
        mainViewModel.serverGroupState(groupId)
    }
    val groupState by groupStateFlow.collectAsStateWithLifecycle()
    val hasAutoSelect = groupState.rows.any { it.guid.startsWith("_andro_all_preview:") }
    val canReorder = groupId.isNotEmpty() && searchQuery.isEmpty()
    val actions = remember(
        onSelectServer,
        onEditServer,
        onRefreshAether,
        isPreparingAether,
        refreshingAetherGuid,
        rebuildingAether,
        connectedGuid,
        onShareServer,
        onMoreServer,
        onRemoveServer,
        onAutoAction,
        hasAutoSelect,
        startingAutoSelect,
        decoyUnsupported,
        decoyQuotaReached,
    ) {
        ServerRowActions(
            select = onSelectServer,
            edit = onEditServer,
            refreshAether = onRefreshAether,
            isPreparingAether = isPreparingAether,
            refreshingAetherGuid = refreshingAetherGuid,
            rebuildingAether = rebuildingAether,
            connectedGuid = connectedGuid,
            startingAutoSelect = startingAutoSelect,
            share = onShareServer,
            more = onMoreServer,
            remove = onRemoveServer,
            autoAction = onAutoAction,
            compactUpdateResult = hasAutoSelect,
            decoyUnsupported = decoyUnsupported,
            decoyQuotaReached = decoyQuotaReached,
        )
    }
    // The box floats over the list (the list scrolls underneath it), so the list is padded by the box height.
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    var infoHeightPx by remember { mutableIntStateOf(0) }
    val listPadding = if (usageInfo == null) {
        contentPadding
    } else {
        PaddingValues(
            start = contentPadding.calculateStartPadding(layoutDirection),
            top = contentPadding.calculateTopPadding() + with(density) { infoHeightPx.toDp() },
            end = contentPadding.calculateEndPadding(layoutDirection),
            bottom = contentPadding.calculateBottomPadding()
        )
    }

    Box(Modifier.fillMaxSize()) {
        ServerListPage(
            rows = groupState.rows,
            starredTestGuids = starredTestGuids,
            endpointRefreshResults = endpointRefreshResults,
            selectedGuid = selectedGuid,
            locateTarget = locateTarget?.takeIf { it.groupId == groupId },
            canReorder = canReorder,
            doubleColumnDisplay = doubleColumnDisplay,
            groupId = groupId,
            lazyListStates = lazyListStates,
            lazyGridStates = lazyGridStates,
            actions = actions,
            onLocateHandled = { mainViewModel.onAction(MainAction.LocateHandled) },
            onMoveServer = { fromGuid, toGuid ->
                mainViewModel.onAction(MainAction.MoveServer(groupId, fromGuid, toGuid))
            },
            contentPadding = listPadding
        )
        if (usageInfo != null) {
            SubscriptionInfoCard(
                info = usageInfo,
                fallbackTitle = groupTitle,
                onOpenLink = onOpenLink,
                onRefresh = { mainViewModel.onAction(MainAction.UpdateGroupSubscription(groupId)) },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .onSizeChanged { infoHeightPx = it.height }
            )
        }
    }
}

private class ServerRowActions(
    val select: (String) -> Unit,
    val edit: (String, ProfileItem) -> Unit,
    val refreshAether: (String, Boolean, Rect) -> Unit,
    val isPreparingAether: Boolean,
    val refreshingAetherGuid: String?,
    val rebuildingAether: Boolean,
    val connectedGuid: String?,
    val startingAutoSelect: Boolean,
    val share: (String, ProfileItem) -> Unit,
    val more: (String, ProfileItem) -> Unit,
    val remove: (String, String) -> Unit,
    val autoAction: (Boolean) -> Unit,
    val compactUpdateResult: Boolean,
    val decoyUnsupported: Boolean,
    val decoyQuotaReached: Set<String>,
)

@Composable
private fun ServerListPage(
    rows: List<ServerRowUiModel>,
    starredTestGuids: Set<String>,
    endpointRefreshResults: Map<String, Boolean>,
    selectedGuid: String?,
    locateTarget: LocateTarget?,
    canReorder: Boolean,
    doubleColumnDisplay: Boolean,
    groupId: String,
    lazyListStates: MutableMap<String, LazyListState>,
    lazyGridStates: MutableMap<String, LazyGridState>,
    actions: ServerRowActions,
    onLocateHandled: () -> Unit,
    onMoveServer: (fromGuid: String, toGuid: String) -> Unit,
    contentPadding: PaddingValues,
) {
    if (doubleColumnDisplay) {
        val gridState = remember(groupId) {
            lazyGridStates.getOrPut(groupId) { LazyGridState() }
        }
        val reorderableGridState = if (canReorder) {
            rememberReorderableLazyGridState(gridState) { from, to ->
                // v2meda: by the keys of the rows, their guids, not by their positions.
                onMoveServer(from.key as? String ?: return@rememberReorderableLazyGridState, to.key as? String ?: return@rememberReorderableLazyGridState)
            }
        } else null

        LocateTargetEffect(locateTarget, rows, gridState, onLocateHandled)

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .verticalScrollbar(gridState),
            contentPadding = contentPadding
        ) {
            itemsIndexed(items = rows, key = { _, item -> item.guid }) { _, row ->
                val content: @Composable () -> Unit = {
                    ServerItemColumn(
                        row = row,
                        isSelected = row.guid == selectedGuid,
                        doubleColumnDisplay = true,
                        showStarredResult = row.guid in starredTestGuids,
                                endpointRefreshResult = endpointRefreshResults[row.guid],
                        actions = actions
                    )
                }
                if (canReorder && reorderableGridState != null) {
                    ReorderableItem(
                        reorderableGridState,
                        key = row.guid
                    ) { isDragging ->
                        ReorderableGridItem(
                            scope = this,
                            isDragging = isDragging
                        ) { content() }
                    }
                } else {
                    content()
                }
            }
        }
    } else {
        val listState = remember(groupId) {
            lazyListStates.getOrPut(groupId) { LazyListState() }
        }
        val reorderableState = if (canReorder) {
            rememberReorderableLazyListState(listState) { from, to ->
                // v2meda: by the keys of the rows, their guids, not by their positions.
                onMoveServer(from.key as? String ?: return@rememberReorderableLazyListState, to.key as? String ?: return@rememberReorderableLazyListState)
            }
        } else null

        LocateTargetEffect(locateTarget, rows, listState, onLocateHandled)

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .verticalScrollbar(listState),
            contentPadding = contentPadding
        ) {
            itemsIndexed(items = rows, key = { _, item -> item.guid }) { _, row ->
                if (canReorder && reorderableState != null) {
                    ReorderableItem(
                        reorderableState,
                        key = row.guid
                    ) { isDragging ->
                        ReorderableListItem(
                            scope = this,
                            isDragging = isDragging,
                            containerColor = Color.Transparent,
                        ) {
                            ServerItemRow(
                                row = row,
                                isSelected = row.guid == selectedGuid,
                                showStarredResult = row.guid in starredTestGuids,
                                endpointRefreshResult = endpointRefreshResults[row.guid],
                                actions = actions
                            )
                        }
                    }
                } else {
                    ServerItemRow(
                        row = row,
                        isSelected = row.guid == selectedGuid,
                        showStarredResult = row.guid in starredTestGuids,
                                endpointRefreshResult = endpointRefreshResults[row.guid],
                        actions = actions
                    )
                }
            }
        }
    }
}

@Composable
private fun LocateTargetEffect(
    target: LocateTarget?,
    rows: List<ServerRowUiModel>,
    state: LazyListState,
    onHandled: () -> Unit,
) {
    if (target == null) return
    LaunchedEffect(target, rows) {
        val index = rows.indexOfFirst { it.guid == target.serverGuid }
        if (index < 0) return@LaunchedEffect
        state.scrollToItem(index, -state.layoutInfo.viewportSize.height / 3)
        onHandled()
    }
}

@Composable
private fun LocateTargetEffect(
    target: LocateTarget?,
    rows: List<ServerRowUiModel>,
    state: LazyGridState,
    onHandled: () -> Unit,
) {
    if (target == null) return
    LaunchedEffect(target, rows) {
        val index = rows.indexOfFirst { it.guid == target.serverGuid }
        if (index < 0) return@LaunchedEffect
        state.scrollToItem(index, -state.layoutInfo.viewportSize.height / 3)
        onHandled()
    }
}

@Composable
private fun ServerItemRow(
    row: ServerRowUiModel,
    isSelected: Boolean,
    showStarredResult: Boolean,
    endpointRefreshResult: Boolean?,
    actions: ServerRowActions
) {
    ServerItemColumn(row, isSelected, doubleColumnDisplay = false, showStarredResult = showStarredResult, endpointRefreshResult = endpointRefreshResult, actions = actions)
}

@Composable
private fun ServerItemColumn(
    row: ServerRowUiModel,
    isSelected: Boolean,
    doubleColumnDisplay: Boolean,
    showStarredResult: Boolean,
    endpointRefreshResult: Boolean?,
    actions: ServerRowActions
) {
    ServerListItem(row, isSelected, doubleColumnDisplay, showStarredResult, endpointRefreshResult, actions)
}

@Composable
private fun ServerListItem(
    row: ServerRowUiModel,
    isSelected: Boolean,
    doubleColumnDisplay: Boolean,
    showStarredResult: Boolean,
    endpointRefreshResult: Boolean?,
    actions: ServerRowActions
) {
    val connected = actions.connectedGuid == row.guid
    val selectedStateDescription = when {
        connected -> stringResource(R.string.home_connected)
        isSelected -> stringResource(R.string.acc_selected_server)
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val cardColor = if (connected || isSelected) colors.primaryContainer else colors.surfaceContainerLow
    val outline = colors.primary.copy(alpha = when {
        connected -> 0.60f
        isSelected -> 0.56f
        else -> 0.29f
    })
    val isAutoSelect = row.guid.startsWith("_andro_all_preview:")
    val canRefreshAether = QuickAetherProfile.canRefresh(row.profile) && !isAutoSelect
    val isFreeProfile = row.profile.subscriptionId == com.v2ray.ang.AppConfig.ANDROMEDA_SUBSCRIPTION_ID
    val hapticFeedback = LocalHapticFeedback.current
    var cardBounds by remember(row.guid) { mutableStateOf(Rect.Zero) }
    val rebuilding = actions.rebuildingAether && actions.refreshingAetherGuid == row.guid
    val isSpoofPolicy = row.guid.startsWith(com.v2ray.ang.handler.MmkvManager.SPOOF_POLICY_PREFIX)
    val starting = isAutoSelect && isSelected && actions.startingAutoSelect
    val isDecoy = isSpoofPolicy || com.v2ray.ang.core.DecoyCompatibility.isDecoyMode(row.profile.dialMode)
    val quotaReached = isDecoy &&
        com.v2ray.ang.handler.proParentGroupId(row.profile.subscriptionId.orEmpty()) in actions.decoyQuotaReached
    if (isDecoy && (actions.decoyUnsupported || quotaReached)) {
        androidx.compose.material3.Surface(
            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).graphicsLayer { alpha = .58f }
                .semantics { stateDescription = selectedStateDescription.orEmpty() },
            shape = shape,
            color = colors.surfaceContainerLow,
            border = androidx.compose.foundation.BorderStroke(.75.dp, outline),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    ServerCardTitle(if (isSpoofPolicy) stringResource(R.string.spoof_policy_title) else row.remarks)
                    if (quotaReached) Text(stringResource(R.string.decoy_daily_reached),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Icon(
                    painterResource(R.drawable.ic_lock_24dp),
                    if (quotaReached) null else stringResource(R.string.decoy_compatibility_unsupported),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp).size(20.dp),
                )
            }
        }
        return
    }
    if (isAutoSelect || isSpoofPolicy) {
        LiquidAutoSelectCard(
            compactTitle = isSpoofPolicy,
            checked = connected || rebuilding || starting,
            title = stringResource(if (isSpoofPolicy) R.string.spoof_policy_title else R.string.aether_auto_select_title),
            subtitle = if (isSpoofPolicy && !connected && !rebuilding && !starting &&
                com.v2ray.ang.core.UploadPolicy.current?.supports(row.profile.subscriptionId) == true
            ) "Highest Upload" else stringResource(when {
                connected -> R.string.home_connected
                rebuilding || starting -> R.string.connection_test_testing
                isSpoofPolicy -> R.string.spoof_policy_lowest_ping
                else -> R.string.social_lab_fastest
            }),
            enabled = connected || rebuilding || !starting && !actions.isPreparingAether,
            modifier = Modifier.onGloballyPositioned { cardBounds = it.boundsInRoot() },
            onCheckedChange = {
                if (connected || rebuilding) actions.autoAction(connected)
                else actions.refreshAether(row.guid, true, cardBounds)
            },
        )
        return
    }
    val density = LocalDensity.current
    val shake = if (rebuilding) {
        rememberInfiniteTransition(label = "Profile rebuilding").animateFloat(
            initialValue = 0f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(keyframes {
                durationMillis = 720
                0f at 0
                1.8f at 90
                -1.8f at 180
                1.6f at 270
                -1.6f at 360
                1.8f at 450
                -1.8f at 540
                0f at 720
            }),
            label = "Continuous card shake",
        )
    } else null
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (doubleColumnDisplay) 3.dp else 0.dp, vertical = 3.dp)
            .height(IntrinsicSize.Min)
            .onGloballyPositioned { cardBounds = it.boundsInRoot() }
            .graphicsLayer {
                val displacement = shake?.value ?: 0f
                translationX = with(density) { displacement.dp.toPx() }
                rotationZ = displacement * 0.14f
            }
            .clip(shape)
            .background(cardColor)
            .border(0.75.dp, outline, shape)
            .semantics {
                if (selectedStateDescription != null) {
                    stateDescription = selectedStateDescription
                }
            }
            .clickable(enabled = actions.refreshingAetherGuid != row.guid) {
                if (isAutoSelect) actions.refreshAether(row.guid, true, cardBounds)
                else actions.select(row.guid)
            }
    ) {
        if (connected) ConnectedCardWaves(Modifier.matchParentSize())
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 10.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ServerCardTitle(row.remarks, Modifier.weight(1f))
                val isAether = row.profile.configType == EConfigType.AETHER
                if (canRefreshAether) {
                    val refreshLabel = stringResource(R.string.aether_action_refresh_profile)
                    IconButton(
                        onClick = { actions.refreshAether(row.guid, false, cardBounds) },
                        enabled = !actions.isPreparingAether,
                        modifier = Modifier.size(width = 48.dp, height = 36.dp)
                            .then(homeCoachAnchor(HomeCoachStep.Refresh, row.guid)),
                    ) {
                        AetherRefreshIcon(actions.refreshingAetherGuid == row.guid, refreshLabel)
                    }
                }
                if (isAutoSelect) {
                    var expanded by remember(row.guid) { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { expanded = true }, modifier = Modifier.size(36.dp)) {
                            Icon(painterResource(R.drawable.ic_more_vert_24dp), stringResource(R.string.acc_more), Modifier.size(24.dp))
                        }
                        androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            row.profile.proxyChainMembers().forEach { member ->
                                androidx.compose.material3.DropdownMenuItem(text = { Text(member) }, onClick = { expanded = false })
                            }
                        }
                    }
                } else if (row.profile.isManagedTlsRestricted() || (!isFreeProfile && (doubleColumnDisplay || isAether))) {
                    IconButton(onClick = { actions.more(row.guid, row.profile) }, Modifier.size(36.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_more_vert_24dp),
                            stringResource(R.string.acc_more),
                            Modifier.size(24.dp)
                        )
                    }
                } else if (!isFreeProfile) {
                    if (!row.profile.configType.isComplexType()) IconButton(
                        onClick = { actions.share(row.guid, row.profile) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_share_24dp),
                            stringResource(R.string.title_configuration_share),
                            Modifier.size(24.dp)
                        )
                    }
                    IconButton(onClick = { actions.edit(row.guid, row.profile) }, Modifier.size(36.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_edit_24dp),
                            stringResource(R.string.acc_edit),
                            Modifier.size(24.dp)
                        )
                    }
                    IconButton(onClick = { actions.remove(row.guid, row.remarks) }, Modifier.size(36.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_delete_24dp),
                            stringResource(R.string.acc_delete),
                            Modifier.size(24.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                Modifier.fillMaxWidth().padding(end = if (canRefreshAether) 84.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (row.subscriptionBadge.isNotBlank()) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)), Alignment.Center
                    ) {
                        Text(row.subscriptionBadge.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Box(Modifier.weight(1f).height(20.dp), contentAlignment = Alignment.CenterStart) {
                    if (row.hasEndpoint) HiddenEndpoint()
                }
            }
            Spacer(modifier = Modifier.height(3.dp))
            val hasSubscriptionName = row.previewSubscriptionName.isNotBlank()
            Row(
                Modifier.fillMaxWidth().padding(end = if (canRefreshAether || hasSubscriptionName) 84.dp else 0.dp),
                horizontalArrangement = if (hasSubscriptionName) Arrangement.Start else Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (row.guid.startsWith("_andro_all_preview:")) "Auto select"
                    else row.typeDescription,
                    modifier = if (hasSubscriptionName) Modifier.fillMaxWidth(.48f) else Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (hasSubscriptionName) {
                    Spacer(Modifier.width(6.dp))
                    Text("│", color = colors.primary.copy(alpha = .55f), maxLines = 1)
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        ProGlowText(row.previewSubscriptionName, compact = true)
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                if (endpointRefreshResult != null && !actions.compactUpdateResult) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (endpointRefreshResult) StarredDelayResult(updated = true, background = cardColor) else FailedDelayResult()
                        Text(
                            stringResource(if (endpointRefreshResult) R.string.aether_endpoint_updated else R.string.aether_endpoint_error),
                            fontSize = 10.sp,
                            color = if (endpointRefreshResult) colors.primary else colors.error,
                            maxLines = 1,
                        )
                    }
                } else if (endpointRefreshResult == null && showStarredResult) {
                    if (row.testDelayMillis > 0L) StarredDelayResult()
                    else if (row.testDelayMillis < 0L) FailedDelayResult()
                }
            }
        }
        if (actions.compactUpdateResult && endpointRefreshResult == true) {
            StarredDelayResult(
                updated = true,
                background = cardColor,
                compact = true,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 11.dp),
            )
        } else if (actions.compactUpdateResult && endpointRefreshResult == false) {
            Icon(
                painterResource(android.R.drawable.stat_notify_error),
                contentDescription = stringResource(R.string.aether_endpoint_error),
                tint = colors.error,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 13.dp).size(12.dp),
            )
        }
        if (canRefreshAether) {
            IconButton(
                onClick = {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                    actions.refreshAether(row.guid, true, cardBounds)
                },
                enabled = !actions.isPreparingAether,
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = if (isFreeProfile) 10.dp else 46.dp, bottom = 4.dp)
                    .size(width = 48.dp, height = 36.dp)
                    .then(homeCoachAnchor(HomeCoachStep.Bolt, row.guid)),
            ) {
                Icon(
                    painterResource(R.drawable.ic_real_delay_bolt),
                    contentDescription = stringResource(R.string.aether_action_rebuild_profile),
                    modifier = Modifier.size(23.dp),
                    tint = colors.primary.copy(alpha = if (actions.isPreparingAether && !rebuilding) 0.38f else 1f),
                )
            }
        }
    }
}

@Composable
private fun ConnectedCardWaves(modifier: Modifier) {
    val rose = MaterialTheme.colorScheme.primary
    val fromRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    val phase = rememberInfiniteTransition(label = "Connected card waves").animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(durationMillis = 4_800, easing = LinearEasing)),
        label = "Connected wave phase",
    )
    Box(modifier.drawWithCache {
        val width = minOf(size.width * .46f, 170.dp.toPx())
        val edge = if (fromRight) size.width else 0f
        val direction = if (fromRight) -1f else 1f
        val amplitude = 4.dp.toPx()
        val brush = Brush.horizontalGradient(
            0f to Color.Transparent,
            .18f to rose.copy(alpha = .38f),
            .48f to rose.copy(alpha = .60f),
            1f to Color.Transparent,
            startX = edge,
            endX = edge + direction * width,
        )
        val first = Path()
        val second = Path()
        val firstStroke = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round)
        val secondStroke = Stroke(width = 0.9.dp.toPx(), cap = StrokeCap.Round)
        onDrawBehind {
            val time = phase.value
            val middle = size.height * .64f
            first.reset()
            second.reset()
            for (index in 0..24) {
                val t = index / 24f
                val x = edge + direction * width * t
                val envelope = sin(PI.toFloat() * t) * amplitude
                val angle = t * 9f - time
                val y1 = middle + sin(angle) * envelope
                val y2 = middle + amplitude * .72f + sin(angle + 1.1f) * envelope
                if (index == 0) {
                    first.moveTo(x, y1)
                    second.moveTo(x, y2)
                } else {
                    first.lineTo(x, y1)
                    second.lineTo(x, y2)
                }
            }
            drawPath(first, brush, alpha = .68f, style = firstStroke)
            drawPath(second, brush, alpha = .37f, style = secondStroke)
        }
    })
}

/** Decorative particles independent of the hidden address and port. */
@Composable
private fun HiddenEndpoint() {
    val colors = MaterialTheme.colorScheme
    val particles = remember {
        val random = kotlin.random.Random(19)
        List(70) {
            Offset(random.nextFloat(), random.nextFloat())
        }
    }
    val phase = rememberInfiniteTransition(label = "Endpoint particles").animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(2800, easing = LinearEasing)),
        label = "Particle drift",
    )
    Canvas(Modifier.width(96.dp).height(16.dp)) {
        drawRoundRect(colors.primary.copy(alpha = .08f), cornerRadius = CornerRadius(5.dp.toPx()))
        val time = phase.value
        val inset = 3.dp.toPx()
        particles.forEachIndexed { index, particle ->
            val angle = time + index * 2.39996f
            val glow = .22f + .24f * (.5f + .5f * kotlin.math.sin(angle * 2f))
            drawCircle(
                color = colors.primary.copy(alpha = glow),
                radius = (if (index % 6 == 0) .78.dp else .46.dp).toPx(),
                center = Offset(
                    inset + particle.x * (size.width - 2 * inset) + kotlin.math.sin(angle) * 1.5.dp.toPx(),
                    inset + particle.y * (size.height - 2 * inset) + kotlin.math.cos(angle) * 1.dp.toPx(),
                ),
            )
        }
    }
}

internal suspend fun PagerState.navigateToPageOptimized(
    targetPage: Int,
    animateAdjacentPage: Boolean = true
) {
    if (pageCount <= 0) return
    val target = targetPage.coerceIn(0, pageCount - 1)
    val current = settledPage.coerceIn(0, pageCount - 1)
    if (target == current) return

    if (abs(target - current) == 1 && animateAdjacentPage) {
        animateScrollToPage(target)
    } else {
        scrollToPage(target)
    }
}





