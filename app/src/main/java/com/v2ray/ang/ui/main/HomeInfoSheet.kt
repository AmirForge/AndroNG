package com.v2ray.ang.ui.main

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import kotlinx.coroutines.delay
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProInfoSheet(
    subscriptionName: String?,
    usage: SubscriptionUsageInfo?,
    schedule: AetherRouteRefresh?,
    nextSubscriptionUpdateAt: Long?,
    decoyUsage: com.v2ray.ang.handler.DecoyDailyUsage?,
    onDismiss: () -> Unit,
    onReport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val expiresAt = usage?.expire ?: 0L
    var now by remember(expiresAt) { mutableLongStateOf(System.currentTimeMillis() / 1_000L) }
    LaunchedEffect(expiresAt) {
        while (expiresAt > now) {
            delay(((expiresAt - now - 1) % 86_400L + 1) * 1_000L)
            now = System.currentTimeMillis() / 1_000L
        }
    }
    val expired = expiresAt in 1L..now
    val status = when {
        expired -> stringResource(R.string.subscription_expired_header)
        expiresAt > 0 -> {
            val days = ((expiresAt - now + 86_399L) / 86_400L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            pluralStringResource(R.plurals.home_pro_days_left, days, days)
        }
        else -> null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = lerp(colors.surfaceContainerLowest, colors.primaryContainer, .12f),
        contentColor = colors.onSurface,
        scrimColor = colors.scrim.copy(alpha = .64f),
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.home_pro_info),
                        Modifier.weight(1f).semantics { heading() },
                        color = colors.onSurface,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(painterResource(R.drawable.ic_close_24dp), stringResource(android.R.string.cancel))
                    }
                }
                ProSubscriptionIdentity(subscriptionName, status)
            }
            when {
                usage == null -> Text(stringResource(R.string.usage_no_data), color = colors.onSurfaceVariant)
                !expired -> ProUsageCard(usage)
            }
            if (!expired && decoyUsage != null && decoyUsage.limit > 0) {
                val numbers = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
                Text(
                    stringResource(R.string.decoy_daily_usage,
                        numbers.format(decoyUsage.used / 1e9), numbers.format(decoyUsage.limit / 1e9)),
                    style = MaterialTheme.typography.bodySmall,
                )
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { (decoyUsage.used.toDouble() / decoyUsage.limit).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (decoyUsage.reached) {
                    Text(stringResource(R.string.decoy_daily_reached),
                        style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
            }
            ProSchedule(schedule, nextSubscriptionUpdateAt)
            Button(
                onClick = onReport,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                shape = CircleShape,
            ) {
                Text(
                    stringResource(R.string.usage_report),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                ProReportArrow(Modifier.padding(start = 12.dp).size(20.dp))
            }
        }
    }
}

@Composable
private fun ProSubscriptionIdentity(name: String?, status: String?) {
    val colors = MaterialTheme.colorScheme
    if (name.isNullOrBlank() && status == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!name.isNullOrBlank()) {
            Box(
                Modifier.size(32.dp).background(colors.primaryContainer.copy(alpha = .65f), RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_subscriptions_24dp), null, Modifier.size(18.dp), tint = colors.primary)
            }
            Text(
                name,
                Modifier.weight(1f, fill = false),
                color = colors.primary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (status != null) {
            if (!name.isNullOrBlank()) {
                Box(Modifier.size(1.dp, 16.dp).background(colors.outlineVariant))
            }
            Text(status, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ProUsageCard(usage: SubscriptionUsageInfo) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val remaining = if (usage.total > 0) {
        Formatter.formatFileSize(context, (usage.total - usage.used).coerceAtLeast(0L))
    } else {
        stringResource(R.string.usage_no_limit)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = lerp(colors.surfaceContainer, colors.primaryContainer, .28f),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, lerp(colors.outlineVariant, colors.primary, .25f)),
    ) {
        BoxWithConstraints(
            Modifier.drawWithCache {
                val glow = Brush.radialGradient(
                    listOf(colors.primary.copy(alpha = .18f), Color.Transparent),
                    center = Offset(if (rtl) 0f else size.width, 0f),
                    radius = size.width * .72f,
                )
                onDrawBehind { drawRect(glow) }
            }.padding(16.dp),
        ) {
            val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val compact = maxWidth < 216.dp * fontScale
            val remainingLabel = stringResource(R.string.usage_remaining)
            val cycleLabel = stringResource(R.string.usage_period_total)
            val cycleUsage = Formatter.formatFileSize(context, usage.used)
            val heroStyle = (if (usage.total > 0) MaterialTheme.typography.headlineLarge
                else MaterialTheme.typography.titleLarge).copy(fontWeight = FontWeight.Bold)
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (compact) {
                    ProMetric(remainingLabel, remaining, valueStyle = heroStyle)
                    ProMetric(cycleLabel, cycleUsage)
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProMetric(remainingLabel, remaining, Modifier.weight(1.55f), heroStyle)
                        Box(Modifier.size(1.dp, 38.dp).background(colors.outlineVariant))
                        ProMetric(cycleLabel, cycleUsage, Modifier.weight(1f))
                    }
                }
                if (usage.total > 0) {
                    ProUsageProgress((usage.used.toDouble() / usage.total).coerceIn(0.0, 1.0).toFloat())
                } else {
                    HorizontalDivider(color = colors.outlineVariant)
                }
                val download = Formatter.formatFileSize(context, usage.download)
                val upload = Formatter.formatFileSize(context, usage.upload)
                if (compact) {
                    ProTransferMetric(stringResource(R.string.home_pro_download), download, upload = false)
                    ProTransferMetric(stringResource(R.string.home_pro_upload), upload, upload = true)
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProTransferMetric(stringResource(R.string.home_pro_download), download, false, Modifier.weight(1f))
                        Box(Modifier.size(1.dp, 34.dp).background(colors.outlineVariant))
                        ProTransferMetric(stringResource(R.string.home_pro_upload), upload, true, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProUsageProgress(progress: Float) {
    val colors = MaterialTheme.colorScheme
    val animatedProgress by animateFloatAsState(progress, tween(360), label = "Pro usage")
    Box(
        Modifier.fillMaxWidth().height(5.dp)
            .progressSemantics(progress)
            .background(colors.outlineVariant, CircleShape),
    ) {
        if (animatedProgress > 0f) {
            Box(
                Modifier.widthIn(min = 4.dp).fillMaxWidth(animatedProgress).height(5.dp)
                    .background(colors.primary, CircleShape),
            )
        }
    }
}

@Composable
private fun ProMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueStyle: TextStyle = MaterialTheme.typography.titleLarge,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Text(value, color = MaterialTheme.colorScheme.onSurface, style = valueStyle)
    }
}

@Composable
private fun ProTransferMetric(label: String, value: String, upload: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val ink = colors.primary
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(32.dp).background(ink.copy(alpha = .12f), RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(18.dp)) {
                val width = size.width
                val height = size.height
                val tip = if (upload) .17f else .62f
                val wing = if (upload) .34f else .45f
                val path = Path().apply {
                    moveTo(width * .29f, height * wing)
                    lineTo(width * .50f, height * tip)
                    lineTo(width * .71f, height * wing)
                    moveTo(width * .50f, height * .17f)
                    lineTo(width * .50f, height * .62f)
                    moveTo(width * .15f, height * .61f)
                    lineTo(width * .15f, height * .84f)
                    lineTo(width * .85f, height * .84f)
                    lineTo(width * .85f, height * .61f)
                }
                drawPath(path, ink, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        ProMetric(label, value, Modifier.weight(1f), MaterialTheme.typography.titleMedium)
    }
}

private data class ProScheduleEvent(@StringRes val label: Int, val time: Long)

@Composable
private fun ProSchedule(schedule: AetherRouteRefresh?, subscriptionUpdateAt: Long?) {
    var nextDue by remember(schedule) { mutableLongStateOf(schedule?.nextDue(System.currentTimeMillis()) ?: 0L) }
    LaunchedEffect(schedule) {
        if (schedule == null) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            nextDue = schedule.nextDue(now)
            delay((nextDue - now).coerceIn(250L, 60_000L))
        }
    }
    val events = buildList {
        if (nextDue > 0) add(ProScheduleEvent(R.string.home_pro_next_route_refresh, nextDue))
        if (subscriptionUpdateAt != null) add(ProScheduleEvent(R.string.home_pro_scheduled_list_update, subscriptionUpdateAt))
    }.sortedBy { it.time }
    if (events.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val timeFormat = DateFormat.getTimeFormat(LocalContext.current)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(Modifier.fillMaxWidth()) {
        events.forEachIndexed { index, event ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).drawBehind {
                    val x = if (rtl) size.width - 6.dp.toPx() else 6.dp.toPx()
                    if (events.size > 1) {
                        val from = if (index == 0) center.y else 0f
                        val to = if (index == events.lastIndex) center.y else size.height
                        drawLine(colors.primary.copy(alpha = .6f), Offset(x, from), Offset(x, to), 1.dp.toPx())
                    }
                    drawCircle(colors.primary, 3.5.dp.toPx(), Offset(x, center.y))
                }.padding(start = 23.dp, top = 7.dp, bottom = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(event.label), Modifier.weight(1f),
                    color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
                Text(
                    timeFormat.format(Date(event.time)),
                    color = colors.primary,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun ProReportArrow(modifier: Modifier) {
    val ink = MaterialTheme.colorScheme.onPrimary
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier) {
        val start = size.width * if (rtl) .85f else .15f
        val tip = size.width - start
        val wing = size.width * if (rtl) .40f else .60f
        val arrow = Path().apply {
            moveTo(start, center.y)
            lineTo(tip, center.y)
            moveTo(wing, size.height * .25f)
            lineTo(tip, center.y)
            lineTo(wing, size.height * .75f)
        }
        drawPath(arrow, ink, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
