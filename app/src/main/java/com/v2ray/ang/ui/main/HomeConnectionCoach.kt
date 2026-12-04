package com.v2ray.ang.ui.main

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.blur
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.v2ray.ang.R
import kotlin.math.roundToInt

internal enum class HomeCoachStep(@DrawableRes val icon: Int, @StringRes val title: Int, @StringRes val body: Int) {
    Radar(R.drawable.ic_endpoint_batch_refresh, R.string.home_coach_radar_title, R.string.home_coach_radar_body),
    Refresh(R.drawable.ic_refresh_24dp, R.string.home_coach_refresh_title, R.string.home_coach_refresh_body),
    Bolt(R.drawable.ic_real_delay_bolt, R.string.home_coach_bolt_title, R.string.home_coach_bolt_body),
}

internal class HomeCoachAnchors {
    private val bounds = mutableStateMapOf<Pair<HomeCoachStep, String>, Rect>()

    fun set(step: HomeCoachStep, guid: String, rect: Rect) {
        bounds[step to guid] = rect
    }

    fun remove(step: HomeCoachStep, guid: String) {
        bounds.remove(step to guid)
    }

    fun find(step: HomeCoachStep, guid: String = ""): Rect? =
        bounds[step to guid]?.takeIf { it.width > 0 && it.height > 0 }

    fun firstConfig(): String? = bounds.keys.asSequence()
        .filter { it.first == HomeCoachStep.Refresh && find(HomeCoachStep.Bolt, it.second) != null }
        .mapNotNull { (_, guid) -> find(HomeCoachStep.Refresh, guid)?.let { guid to it } }
        .minByOrNull { (_, rect) -> rect.top }?.first
}

internal val LocalHomeCoachAnchors = compositionLocalOf<HomeCoachAnchors?> { null }

@Composable
internal fun homeCoachAnchor(step: HomeCoachStep, guid: String = ""): Modifier {
    val anchors = LocalHomeCoachAnchors.current ?: return Modifier
    DisposableEffect(anchors, step, guid) {
        onDispose { anchors.remove(step, guid) }
    }
    return Modifier.onGloballyPositioned {
        val visible = it.boundsInRoot()
        if (visible.width >= it.size.width * .75f && visible.height >= it.size.height * .75f) {
            anchors.set(step, guid, visible)
        } else {
            anchors.remove(step, guid)
        }
    }
}

@Composable
internal fun HomeCoachLayer(
    anchors: HomeCoachAnchors?,
    step: HomeCoachStep?,
    target: Rect?,
    panelOpen: Boolean,
    onSkip: () -> Unit,
    onNext: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        val backdrop = if (step == null) Modifier else {
            Modifier.clearAndSetSemantics {}
                .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(6.dp) else Modifier)
        }
        CompositionLocalProvider(LocalHomeCoachAnchors provides anchors) {
            content(backdrop)
        }
        if (step != null && !panelOpen) {
            HomeConnectionCoach(step, target, origin, onSkip, onNext)
        }
    }
}

@Composable
private fun HomeConnectionCoach(step: HomeCoachStep, target: Rect?, rootOrigin: Offset, onSkip: () -> Unit, onNext: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val title = stringResource(step.title)
    val openScan = stringResource(R.string.home_coach_open)
    val density = LocalDensity.current
    var noteBounds by remember { mutableStateOf(Rect.Zero) }
    BackHandler(onBack = onSkip)
    BoxWithConstraints(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        Box(
            Modifier.matchParentSize()
                .background(colors.scrim.copy(alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) .43f else .68f))
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                    }
                },
        )
        val targetCenter = target?.center?.minus(rootOrigin)
        val insets = WindowInsets.safeDrawing.asPaddingValues()
        val targetTop = insets.calculateTopPadding() + 10.dp
        val targetBottom = maxHeight - insets.calculateBottomPadding() - 10.dp
        val focusY = targetCenter?.let { with(density) { it.y.toDp() } }
        val placeAtTop = focusY != null && focusY - targetTop > targetBottom - focusY
        val noteTop = if (focusY != null && !placeAtTop) focusY + 64.dp else targetTop
        val noteBottom = if (focusY != null && placeAtTop) focusY - 64.dp else targetBottom
        val noteOffset = if (placeAtTop) noteBottom - maxHeight else noteTop
        if (targetCenter != null) {
            val center by animateOffsetAsState(targetCenter, tween(280), label = "Guide focus")
            Canvas(Modifier.matchParentSize()) {
                if (noteBounds.width > 0) {
                    val noteLeft = noteBounds.left - rootOrigin.x
                    val noteRight = noteBounds.right - rootOrigin.x
                    val inset = minOf(18.dp.toPx(), noteBounds.width / 2f)
                    val startX = (center.x + 26.dp.toPx()).coerceIn(noteLeft + inset, noteRight - inset)
                    val startY = (if (placeAtTop) noteBounds.bottom else noteBounds.top) - rootOrigin.y
                    val towardNote = if (placeAtTop) -1 else 1
                    val tip = center + Offset(0f, towardNote * 25.dp.toPx())
                    val start = Offset(startX, startY - towardNote * 4.dp.toPx())
                    if ((start.y - tip.y) * towardNote > 8.dp.toPx()) {
                        drawGuideArrow(start, tip, colors.primary)
                    }
                }
            }
            Box(
                Modifier.align(AbsoluteAlignment.TopLeft)
                    .absoluteOffset {
                        val radius = 24.dp.toPx()
                        IntOffset((center.x - radius).roundToInt(), (center.y - radius).roundToInt())
                    }
                    .size(48.dp)
                    .then(
                        if (step == HomeCoachStep.Radar) Modifier.clickable(
                            onClickLabel = openScan, onClick = onNext,
                        ).semantics { contentDescription = openScan } else Modifier,
                    )
                    .drawWithCache {
                        val radius = size.minDimension * .5f
                        val glow = Brush.radialGradient(
                            listOf(colors.primary.copy(alpha = .28f), Color.Transparent),
                            center = Offset(size.width / 2f, size.height / 2f),
                            radius = radius,
                        )
                        onDrawBehind { drawCircle(glow, radius) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    Modifier.size(40.dp),
                    shape = CircleShape,
                    color = colors.surfaceContainerHigh,
                    border = BorderStroke(1.dp, colors.primary),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CoachGlyph(step, Modifier.size(if (step == HomeCoachStep.Radar) 29.dp else 23.dp))
                    }
                }
            }
        }
        Surface(
            modifier = Modifier.align(if (placeAtTop || focusY == null) Alignment.BottomCenter else Alignment.TopCenter)
                .offset(y = if (focusY == null) targetBottom - maxHeight else noteOffset)
                .padding(horizontal = 16.dp)
                .widthIn(max = 328.dp)
                .fillMaxWidth()
                .heightIn(max = (noteBottom - noteTop).coerceAtLeast(80.dp))
                .onGloballyPositioned { noteBounds = it.boundsInRoot() },
            shape = RoundedCornerShape(22.dp),
            color = lerp(colors.surfaceContainerLowest, colors.primaryContainer, .19f),
            contentColor = colors.onSurface,
            border = BorderStroke(1.dp, colors.outlineVariant),
            shadowElevation = 5.dp,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = CircleShape, color = colors.primaryContainer) {
                        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                            CoachGlyph(step, Modifier.size(20.dp))
                        }
                    }
                    Text(stringResource(R.string.home_coach_step, step.ordinal + 1), color = colors.primary,
                        style = MaterialTheme.typography.labelLarge)
                }
                Text(title, Modifier.semantics { heading() }, color = colors.onSurface, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Text(stringResource(step.body), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                HomeCoachButtons(
                    when (step) {
                        HomeCoachStep.Radar -> R.string.home_coach_open
                        HomeCoachStep.Refresh -> R.string.home_coach_next
                        HomeCoachStep.Bolt -> R.string.home_coach_done
                    },
                    onSkip = onSkip,
                    onNext = onNext,
                )
            }
        }
    }
}

internal fun DrawScope.drawGuideArrow(start: Offset, tip: Offset, color: Color) {
    val nearTip = Offset(tip.x + (start.x - tip.x) * .1f, (start.y + tip.y) / 2f)
    val direction = tip - nearTip
    val length = direction.getDistance().coerceAtLeast(1f)
    val back = direction / length * 9.dp.toPx()
    val wing = Offset(-back.y, back.x) * .53f
    val first = tip - back + wing
    val second = tip - back - wing
    val line = Path().apply {
        moveTo(start.x, start.y)
        quadraticBezierTo(nearTip.x, nearTip.y, tip.x, tip.y)
        moveTo(first.x, first.y)
        lineTo(tip.x, tip.y)
        lineTo(second.x, second.y)
    }
    drawPath(line, color, style = Stroke(width = 1.65.dp.toPx(), cap = StrokeCap.Round))
}

@Composable
private fun CoachGlyph(step: HomeCoachStep, modifier: Modifier) {
    AsyncImage(
        model = step.icon,
        contentDescription = null,
        colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
        modifier = modifier,
    )
}

@Composable
internal fun HomeCoachButtons(@StringRes nextLabel: Int, onSkip: () -> Unit, onNext: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val next = stringResource(nextLabel)
        val skip = stringResource(R.string.home_coach_skip)
        val focus = remember { FocusRequester() }
        val primary = Modifier.focusRequester(focus).heightIn(min = 48.dp)
        if (maxWidth < 260.dp * LocalDensity.current.fontScale) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = onNext, modifier = Modifier.fillMaxWidth().then(primary)) { Text(next) }
                TextButton(onClick = onSkip, modifier = Modifier.heightIn(min = 48.dp)) { Text(skip) }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onNext, modifier = Modifier.weight(1f).then(primary)) { Text(next) }
                TextButton(onClick = onSkip, modifier = Modifier.heightIn(min = 48.dp)) { Text(skip) }
            }
        }
        LaunchedEffect(nextLabel) { focus.requestFocus() }
    }
}
