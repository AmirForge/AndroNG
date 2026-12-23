package com.v2ray.ang.ui.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R

private val KNOB_SIZE = 48.dp
private val BAR_MAX_WIDTH = 480.dp
private const val TEXT_MAX_SP = 14f
private const val TEXT_MIN_SP = 10f
private const val TEXT_LINE_HEIGHT_FACTOR = 1.3f

/**
 * Connection status bar: a rounded track with the status message and the round connect button.
 *
 * The button always sits on the physical right edge, in left-to-right and right-to-left languages
 * alike. The message follows the locale. Tapping the track tests the current connection. On wide
 * screens the bar is capped at [BAR_MAX_WIDTH] and centered.
 */
@Composable
fun MainBottomBar(
    displayText: String,
    status: MainStatus,
    scanningList: Boolean,
    isRunning: Boolean,
    animateStars: Boolean,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    canConnect: Boolean = true,
    dnsProgress: Boolean = false,
    pingEnabled: Boolean = true,
) {
    val textLayoutDirection = LocalLayoutDirection.current
    val checking = isRunning && !scanningList && (
        status == MainStatus.Testing || (status is MainStatus.ConnectionTest && status.result.delayPending)
    )
    val showImmediately = checking || status is MainStatus.ConnectionTest

    // The track is tall enough for two lines of text at the largest size (at the current font scale), so
    // its height is the same whether the message takes one line or two, in every language.
    val twoLinesHeight = with(LocalDensity.current) {
        (TEXT_MAX_SP * TEXT_LINE_HEIGHT_FACTOR * 2).sp.toDp()
    }
    val trackHeight = maxOf(KNOB_SIZE + 12.dp, twoLinesHeight + 16.dp)
    val knobInset = (trackHeight - KNOB_SIZE) / 2
    val colors = MaterialTheme.colorScheme
    val trackShape = RoundedCornerShape(22.dp)

    Box(
        modifier = modifier
            // On wide screens (tablets, landscape) the bar keeps a phone-like width and stays centered
            // instead of stretching across the whole screen.
            .widthIn(max = BAR_MAX_WIDTH)
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp)
    ) {
        // Forced left-to-right so that the button stays on the physical right edge in every language;
        // the message below gets the real layout direction back.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
            ) {
                // The clipped layer is separate from the button so its shadow is never cut off.
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .shadow(elevation = 4.dp, shape = trackShape)
                        .clip(trackShape)
                        .background(Brush.horizontalGradient(listOf(colors.surfaceContainerHighest, colors.primaryContainer)))
                        .border(0.75.dp, colors.primary.copy(alpha = 0.58f), trackShape)
                        .semantics { contentDescription = displayText }
                        .then(if (dnsProgress || !pingEnabled) Modifier else Modifier.clickable(
                            onClickLabel = stringResource(R.string.connection_test_pending),
                        ) { onAction(MainAction.TestCurrentServer) })
                )
                CompositionLocalProvider(LocalLayoutDirection provides textLayoutDirection) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxWidth()
                            // Room for the button on the right; absolute so it does not flip with the language.
                            .absolutePadding(left = 20.dp, right = KNOB_SIZE + knobInset + 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        // At most two lines of a fixed line height, shrinking the font if needed, so a longer
                        // message (for example a ping result in Persian) never makes the bar taller.
                        Crossfade(
                            displayText,
                            animationSpec = if (showImmediately) snap() else tween(180),
                            label = "Connection status",
                        ) { message ->
                            var fontSizeSp by remember(message) { mutableFloatStateOf(TEXT_MAX_SP) }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (checking) {
                                    Box(Modifier.size(6.dp).background(colors.primary, CircleShape))
                                }
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = fontSizeSp.sp,
                                        lineHeight = (fontSizeSp * TEXT_LINE_HEIGHT_FACTOR).sp,
                                        lineHeightStyle = LineHeightStyle(
                                            alignment = LineHeightStyle.Alignment.Center,
                                            trim = LineHeightStyle.Trim.None,
                                        ),
                                    ),
                                    textAlign = TextAlign.Start,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    onTextLayout = { layout ->
                                        if (layout.hasVisualOverflow && fontSizeSp > TEXT_MIN_SP) {
                                            fontSizeSp = (fontSizeSp - 1f).coerceAtLeast(TEXT_MIN_SP)
                                        }
                                    },
                                    modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                                )
                            }
                        }
                    }
                }
                if (animateStars && !checking) {
                    ConnectionEmbers(
                        centerFromRight = knobInset + KNOB_SIZE / 2,
                        buttonRadius = KNOB_SIZE / 2,
                        modifier = Modifier.matchParentSize(),
                        fullTrack = dnsProgress,
                    )
                }
                val enabled = isRunning || canConnect
                FloatingActionButton(
                    onClick = { if (enabled) onAction(MainAction.ToggleService) },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = knobInset)
                        .size(KNOB_SIZE)
                        .semantics { if (!enabled) disabled() },
                    shape = CircleShape,
                    containerColor = if (enabled) colors.primary else colors.surfaceVariant,
                    contentColor = colors.onPrimary,
                ) {
                    Icon(
                        painter = if (isRunning) painterResource(R.drawable.ic_stop_24dp)
                        else painterResource(R.drawable.ic_play_24dp),
                        contentDescription = stringResource(
                            if (isRunning) R.string.acc_stop else R.string.acc_start
                        ),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    }
}

