package com.v2ray.ang.ui.main

import android.app.TimePickerDialog
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.soar.DnsTunnelEngine
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.enums.AetherScanMode
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RadarScanSheet(
    schedule: AetherRouteRefresh,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
    canSwitchRoute: Boolean = false,
    dnsBridgeEnabled: Boolean = false,
    dnsBridgeLoading: Boolean = false,
    dnsBridgeEngines: List<DnsTunnelEngine> = emptyList(),
    dnsBridgeEngine: DnsTunnelEngine? = null,
    dnsBridgeResolverCount: Int = 0,
    dnsConnectionActive: Boolean = false,
    onCoachNext: (() -> Unit)? = null,
    onCoachSkip: () -> Unit = onDismiss,
) {
    val colors = MaterialTheme.colorScheme
    val coaching = onCoachNext != null
    var coachPage by rememberSaveable { mutableIntStateOf(0) }
    val coachTargets = RadarCoachTarget.entries.filter { BuildConfig.DEBUG || it != RadarCoachTarget.TURBO }
    val coachTarget = coachTargets[coachPage.coerceAtMost(coachTargets.lastIndex)].takeIf { coaching }
    var showIpv6Help by rememberSaveable { mutableStateOf(false) }
    var showDnsBridgeWarning by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = lerp(colors.surfaceContainerLowest, colors.primaryContainer, .12f),
        contentColor = colors.onSurface,
        scrimColor = colors.scrim.copy(alpha = if (coaching) .43f else .64f),
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = false,
            isAppearanceLightNavigationBars = false,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadarIcon(R.drawable.ic_endpoint_batch_refresh)
                Text(
                    stringResource(R.string.aether_radar_title),
                    Modifier.weight(1f).semantics { heading() },
                    color = colors.onSurface,
                    style = MaterialTheme.typography.headlineSmall,
                )
                IconButton(onClick = onDismiss) {
                    Icon(painterResource(R.drawable.ic_close_24dp), stringResource(android.R.string.cancel))
                }
            }

            Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                val ipv6Label = stringResource(R.string.aether_scan_ipv6_only)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).radarCoachBackdrop(coaching),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            ipv6Label,
                            Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                            style = MaterialTheme.typography.titleSmall,
                        )
                        IconButton(onClick = { showIpv6Help = !showIpv6Help }, enabled = !coaching) {
                            Icon(
                                painterResource(R.drawable.ic_help_outline_24dp),
                                stringResource(R.string.aether_radar_ipv6_help),
                                modifier = Modifier.size(19.dp),
                                tint = colors.primary,
                            )
                        }
                    }
                    Switch(
                        checked = schedule.ipv6Only,
                        onCheckedChange = { onAction(MainAction.SetRadarIpv6Only(it)) },
                        enabled = !coaching,
                        modifier = Modifier.semantics { contentDescription = ipv6Label },
                    )
                }
                Text(
                    stringResource(R.string.aether_radar_ipv6_speed_warning),
                    Modifier.padding(bottom = 10.dp).radarCoachBackdrop(coaching),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                )
                AnimatedVisibility(showIpv6Help && !coaching) {
                    Text(
                        stringResource(R.string.aether_radar_ipv6_help),
                        Modifier.padding(bottom = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                HorizontalDivider(color = colors.outlineVariant)
                RadarGuideTarget(RadarCoachTarget.REFRESH, coachTarget) {
                    RadarToggle(
                        label = stringResource(R.string.aether_radar_auto_refresh),
                        checked = schedule.enabled || coaching,
                        onChange = if (coaching) null
                        else ({ onAction(MainAction.EnableRouteRefresh(it)) }),
                    )
                }
                AnimatedVisibility(schedule.enabled && !coaching) {
                    Column {
                        RadarSchedule(schedule, Modifier.padding(top = 4.dp), true, onAction)
                        if (BuildConfig.DEBUG) DebugRadarSchedule(schedule, onAction)
                    }
                }
            }

            if (!coaching) {
                val label = stringResource(R.string.dns_bridge_title)
                HorizontalDivider(color = colors.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(
                            value = dnsBridgeEnabled,
                            role = Role.Checkbox,
                            enabled = !dnsBridgeLoading,
                            onValueChange = { enabled ->
                                if (enabled) showDnsBridgeWarning = true
                                else onAction(MainAction.SetDnsBridgeEnabled(false))
                            },
                        )
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_dns_bridge_satellite), contentDescription = null,
                        tint = colors.primary, modifier = Modifier.size(24.dp))
                    Text(label, Modifier.weight(1f), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium)
                    Checkbox(checked = dnsBridgeEnabled, onCheckedChange = null, enabled = !dnsBridgeLoading)
                }
                if (dnsBridgeLoading) {
                    Text(stringResource(R.string.dns_bridge_checking), style = MaterialTheme.typography.bodySmall)
                }
                AnimatedVisibility(dnsBridgeEnabled && dnsBridgeEngine != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surfaceContainerHigh,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                    ) {
                        Column(Modifier.padding(4.dp).selectableGroup()) {
                            listOf(DnsTunnelEngine.SOAR, DnsTunnelEngine.COTTEN, DnsTunnelEngine.STORM).forEach { engine ->
                                val selected = engine == dnsBridgeEngine
                                val available = engine in dnsBridgeEngines
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (selected) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                                        .selectable(selected, enabled = available && !dnsConnectionActive, role = Role.RadioButton) {
                                            onAction(MainAction.SelectDnsBridgeEngine(engine))
                                        }.padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(dnsBridgeEngineLabel(engine), Modifier.weight(1f),
                                        color = colors.onSurface.copy(alpha = if (available) 1f else .38f),
                                        style = MaterialTheme.typography.bodyMedium)
                                    if (selected) Icon(painterResource(R.drawable.ic_fab_check), contentDescription = null,
                                        tint = colors.primary, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
                if (dnsBridgeEnabled && dnsBridgeResolverCount > 0) {
                    Text(stringResource(R.string.dns_bridge_resolver_count, dnsBridgeResolverCount),
                        Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
                if (showDnsBridgeWarning) {
                    AlertDialog(
                        onDismissRequest = { showDnsBridgeWarning = false },
                        title = { Text(label) },
                        text = { Text(stringResource(R.string.dns_bridge_warning)) },
                        confirmButton = {
                            TextButton(onClick = {
                                showDnsBridgeWarning = false
                                onAction(MainAction.SetDnsBridgeEnabled(true))
                            }) { Text(stringResource(android.R.string.ok)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showDnsBridgeWarning = false }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        },
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (BuildConfig.DEBUG && !coaching) {
                    OutlinedButton(
                        enabled = !dnsConnectionActive,
                        onClick = {
                            onAction(MainAction.RunHighestUpload)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.debug_highest_upload_run))
                    }
                    OutlinedButton(
                        enabled = canSwitchRoute,
                        onClick = {
                            onAction(MainAction.SwitchAetherRoute)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.aether_radar_switch_route))
                    }
                }
                if (BuildConfig.DEBUG) RadarGuideTarget(RadarCoachTarget.TURBO, coachTarget) {
                    RadarScanOption(
                        stringResource(R.string.aether_radar_fast),
                        stringResource(R.string.aether_radar_fast_description,
                            AetherSpeedSettings.radarTimeoutSeconds(verified = false)).takeUnless { coaching },
                        R.drawable.ic_real_delay_bolt,
                        primary = true,
                        enabled = !coaching && !dnsConnectionActive,
                    ) {
                        onDismiss()
                        onAction(MainAction.ScanAllAetherEndpoints(AetherScanMode.TURBO, schedule.ipv6Only))
                    }
                }
                RadarGuideTarget(RadarCoachTarget.VERIFIED, coachTarget) {
                    RadarScanOption(
                        stringResource(R.string.aether_radar_ranked),
                        stringResource(R.string.aether_radar_fast_description,
                            AetherSpeedSettings.radarTimeoutSeconds(verified = true)).takeUnless { coaching },
                        if (BuildConfig.DEBUG) R.drawable.ic_fab_check else R.drawable.ic_real_delay_bolt,
                        primary = !BuildConfig.DEBUG,
                        enabled = !coaching && !dnsConnectionActive,
                    ) {
                        onDismiss()
                        onAction(MainAction.ScanAllAetherEndpoints(AetherScanMode.IRONCLAD, schedule.ipv6Only))
                    }
                }
            }
            if (onCoachNext != null) {
                HomeCoachButtons(R.string.home_coach_next, onSkip = onCoachSkip) {
                    if (coachPage >= coachTargets.lastIndex) onCoachNext()
                    else coachPage++
                }
            }
        }
    }
}

@Composable
private fun RadarToggle(label: String, checked: Boolean, onChange: ((Boolean) -> Unit)?) {
    val toggle = if (onChange != null) Modifier.toggleable(checked, role = Role.Switch, onValueChange = onChange) else Modifier
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .then(toggle)
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(checked = checked, onCheckedChange = null)
    }
}

private fun dnsBridgeEngineLabel(engine: DnsTunnelEngine): String = when (engine) {
    DnsTunnelEngine.SOAR -> "SOAR"
    DnsTunnelEngine.STORM -> "Master"
    DnsTunnelEngine.COTTEN -> "Cotton"
}

private enum class RadarCoachTarget(@StringRes val note: Int) {
    REFRESH(R.string.home_coach_auto_body),
    TURBO(R.string.home_coach_turbo_body),
    VERIFIED(R.string.home_coach_verified_body),
}

private fun Modifier.radarCoachBackdrop(inactive: Boolean): Modifier {
    if (!inactive) return this
    val blur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(5.dp) else Modifier
    return then(blur).alpha(.30f).clearAndSetSemantics {}
}

@Composable
private fun RadarGuideTarget(target: RadarCoachTarget, activeTarget: RadarCoachTarget?, content: @Composable () -> Unit) {
    if (activeTarget == null) {
        content()
        return
    }

    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().radarCoachBackdrop(target != activeTarget)) {
            content()
        }
        AnimatedVisibility(target == activeTarget, enter = fadeIn(tween(160)), exit = ExitTransition.None) {
            Column {
                Canvas(Modifier.fillMaxWidth().height(32.dp)) {
                    val end = (target == RadarCoachTarget.REFRESH) != rtl
                    val inset = 25.dp.toPx()
                    val x = if (end) size.width - inset else inset
                    val bend = if (end) -17.dp.toPx() else 17.dp.toPx()
                    drawGuideArrow(Offset(x + bend, size.height - 2.dp.toPx()), Offset(x, 2.dp.toPx()), colors.primary)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerHigh,
                    contentColor = colors.onSurface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Text(
                        stringResource(target.note),
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        color = colors.onSurface,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun DebugRadarSchedule(schedule: AetherRouteRefresh, onAction: (MainAction) -> Unit) {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(schedule) {
        while (true) {
            now = System.currentTimeMillis()
            delay((schedule.nextDue(now) - now).coerceIn(250L, 15_000L))
        }
    }
    val zone = ZoneId.systemDefault()
    val due = schedule.nextDue(now)
    val localDue = Instant.ofEpochMilli(due).atZone(zone)
    val time = android.text.format.DateFormat.getTimeFormat(context).format(Date(due))
    val shown = if (localDue.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) time
        else android.text.format.DateFormat.getDateFormat(context).format(Date(due)) + " · " + time
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedButton(onClick = {
            val start = Instant.ofEpochMilli(System.currentTimeMillis() + 120_000L).atZone(zone)
            val selected = schedule.pendingDebugDue(System.currentTimeMillis())?.let {
                Instant.ofEpochMilli(it).atZone(zone)
            } ?: start
            TimePickerDialog(context, { _, hour, minute ->
                onAction(MainAction.SetDebugRouteRefreshTime(hour, minute))
            }, selected.hour, selected.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
        }) {
            Text(stringResource(R.string.aether_radar_debug_pick_time))
        }
        Text(stringResource(R.string.aether_radar_next_refresh, shown), color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun RadarSchedule(schedule: AetherRouteRefresh, modifier: Modifier, editable: Boolean, onAction: (MainAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(schedule.anchorMs, schedule.intervalMinutes) {
        while (true) {
            now = System.currentTimeMillis()
            val untilNext = schedule.nextDue(now) - now
            delay(untilNext.coerceIn(250L, 60_000L))
        }
    }
    val minutes = schedule.intervalMinutes
    val duration = if (minutes % 60 == 0) {
        remember(minutes, configuration) {
            android.icu.text.MeasureFormat.getInstance(
                configuration.locales[0], android.icu.text.MeasureFormat.FormatWidth.SHORT,
            ).format(android.icu.util.Measure(minutes / 60, android.icu.util.MeasureUnit.HOUR))
        }
    } else stringResource(R.string.aether_radar_interval, minutes)
    val next = remember(schedule, now, configuration) {
        android.text.format.DateFormat.getTimeFormat(context).format(Date(schedule.nextDue(now)))
    }
    Surface(
        modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .55f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadarStep("−", stringResource(R.string.aether_radar_interval_less), editable && minutes > AetherRouteRefresh.MIN_MINUTES) {
                onAction(MainAction.ChangeRouteRefreshInterval(-1))
            }
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    duration,
                    style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    stringResource(R.string.aether_radar_next_refresh, next),
                    color = colors.primary,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                )
            }
            RadarStep("+", stringResource(R.string.aether_radar_interval_more), editable && minutes < AetherRouteRefresh.MAX_MINUTES) {
                onAction(MainAction.ChangeRouteRefreshInterval(1))
            }
        }
    }
}

@Composable
private fun RadarStep(symbol: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Text(symbol, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun RadarScanOption(
    title: String,
    details: String?,
    @DrawableRes icon: Int,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (primary) colors.primary else colors.surfaceContainer,
        contentColor = if (primary) colors.onPrimary else colors.onSurface,
        border = if (primary) null else BorderStroke(1.dp, lerp(colors.outlineVariant, colors.primary, .40f)),
    ) {
        Row(
            Modifier.heightIn(min = 62.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), null, Modifier.size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (details != null) {
                    Text(
                        details,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (primary) colors.onPrimary else colors.onSurfaceVariant,
                    )
                }
            }
            if (enabled) {
                Icon(
                    painterResource(R.drawable.ic_arrow_back_24dp),
                    null,
                    Modifier.size(20.dp).rotate(if (rtl) 0f else 180f),
                )
            }
        }
    }
}

@Composable
private fun RadarIcon(@DrawableRes icon: Int) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = colors.secondaryContainer) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(icon), contentDescription = null, modifier = Modifier.size(21.dp),
                tint = colors.onSecondaryContainer,
            )
        }
    }
}
