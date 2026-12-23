package com.v2ray.ang.ui.main

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private data class ProStatusText(
    val isPro: Boolean,
    val title: String,
    val detail: String?,
)

@Composable
internal fun HeaderProButton(
    proGroup: Boolean,
    expiresAt: Long,
    expired: Boolean,
    actionOpen: Boolean,
    modifier: Modifier = Modifier,
    unavailable: Boolean = false,
    onClick: () -> Unit,
) {
    val titleInk = Color(0xFFF6E8EE)
    val roseInk = Color(0xFFE6A5BF)
    var now by remember(expiresAt) { mutableLongStateOf(System.currentTimeMillis() / 1_000) }
    LaunchedEffect(proGroup, expiresAt) {
        while (proGroup && expiresAt > now) {
            val secondsToChange = (expiresAt - now - 1) % 86_400 + 1
            delay(secondsToChange * 1_000)
            now = System.currentTimeMillis() / 1_000
        }
    }
    val days = ((expiresAt - now).coerceAtLeast(0) + 86_399) / 86_400
    val detail = when {
        !proGroup || unavailable -> null
        expired || (expiresAt > 0 && days == 0L) -> stringResource(R.string.subscription_expired_header)
        expiresAt > 0 -> {
            val count = days.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            pluralStringResource(R.plurals.home_pro_days_left, count, count)
        }
        else -> null
    }
    val title = stringResource(when {
        unavailable -> R.string.decoy_compatibility_unsupported
        proGroup -> R.string.home_pro_info
        else -> R.string.home_pro_code
    })
    val status = ProStatusText(proGroup, title, detail)
    val accessibleLabel = listOfNotNull(title, detail).joinToString(" · ")
    val density = LocalDensity.current
    val titleStyle = MaterialTheme.typography.labelMedium.copy(
        fontSize = if (unavailable) 11.sp else 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold,
    )
    val detailStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Medium,
    )
    val textMeasurer = rememberTextMeasurer()
    fun measureLine(text: String, style: TextStyle): Int =
        textMeasurer.measure(text, style, maxLines = 1).size.width
    val targetWidth = remember(title, detail, unavailable, density, titleStyle, detailStyle, textMeasurer) {
        val titleWidth = measureLine(title, titleStyle)
        val detailWidth = detail?.let { measureLine(it, detailStyle) } ?: 0
        with(density) { (titleWidth + detailWidth).toDp() + if (unavailable) 24.dp else if (detail == null) 45.dp else 60.dp }
    }
    val width by animateDpAsState(
        targetWidth.coerceAtLeast(84.dp),
        tween(430, delayMillis = 85, easing = FastOutSlowInEasing),
        label = "Pro status width",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val actionDepth by animateFloatAsState(
        if (pressed || actionOpen) 1f else 0f,
        spring(dampingRatio = .82f, stiffness = 380f),
        label = "Pro button press depth",
    )
    var previousProGroup by remember { mutableStateOf(proGroup) }
    val tabDepth = remember { Animatable(0f) }
    LaunchedEffect(proGroup) {
        if (previousProGroup != proGroup) {
            previousProGroup = proGroup
            tabDepth.animateTo(.82f, tween(135, easing = FastOutSlowInEasing))
            tabDepth.animateTo(.76f, tween(175))
            tabDepth.animateTo(0f, spring(dampingRatio = .72f, stiffness = 320f))
        }
    }
    val arrowRotation by animateFloatAsState(
        if (actionOpen) 180f else 0f,
        spring(dampingRatio = .82f, stiffness = 380f),
        label = "Pro panel arrow rotation",
    )
    val blur = remember(density) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            List(9) { step ->
                if (step == 0) null
                else with(density) { (step / 2f).dp.toPx() }.let { radius ->
                    BlurEffect(radius, radius, TileMode.Decal)
                }
            }
        } else emptyList()
    }
    Box(
        modifier.width(width).heightIn(min = 48.dp)
            .semantics { contentDescription = accessibleLabel }
            .then(if (unavailable) Modifier else Modifier.clickable(
                interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick,
            )),
        contentAlignment = Alignment.CenterStart,
    ) {
        Surface(
            modifier = Modifier.width(width).height(HomeHeaderButtonHeight).graphicsLayer {
                val inset = actionDepth.coerceIn(0f, 1f)
                val tabPress = tabDepth.value.coerceIn(0f, 1f)
                val scale = 1f - .042f * inset - .013f * tabPress * (1f - inset)
                scaleX = scale
                scaleY = scale
                translationY = 1.5.dp.toPx() * inset + .5.dp.toPx() * tabPress * (1f - inset)
                shape = HomeHeaderButtonShape
                clip = true
                shadowElevation = 4.dp.toPx() * (1f - inset)
            }.drawWithCache {
                val face = Brush.verticalGradient(
                    0f to Color(0xFF724157).copy(alpha = .95f),
                    .20f to Color(0xFF56293E).copy(alpha = .93f),
                    .58f to Color(0xFF441C34).copy(alpha = .94f),
                    1f to Color(0xFF54243A).copy(alpha = .93f),
                    endY = size.height,
                )
                val rim = Brush.linearGradient(
                    listOf(Color(0xFFC198AA), Color(0xFF936176), Color(0xFF704258)),
                    end = Offset(size.width, size.height),
                )
                val insetShade = Brush.verticalGradient(
                    0f to Color(0xFF321124).copy(alpha = .91f),
                    .32f to Color(0xFF3A172D).copy(alpha = .68f),
                    .72f to Color.Transparent,
                    1f to Color(0xFFBE88A0).copy(alpha = .12f),
                    endY = size.height,
                )
                val radius = CornerRadius(HomeHeaderButtonRadius.toPx())
                val stroke = .55.dp.toPx()
                val rimRadius = CornerRadius((radius.x - stroke / 2f).coerceAtLeast(0f))
                val rimSize = Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f))
                onDrawBehind {
                    val inset = actionDepth.coerceIn(0f, 1f)
                    drawRoundRect(face, cornerRadius = radius)
                    drawRoundRect(insetShade, cornerRadius = radius, alpha = inset)
                    drawRoundRect(rim, topLeft = Offset(stroke / 2f, stroke / 2f), size = rimSize,
                        cornerRadius = rimRadius, alpha = 1f - .5f * inset, style = Stroke(stroke))
                }
            },
            shape = HomeHeaderButtonShape,
            color = Color.Transparent,
        ) {
            AnimatedContent(
                targetState = status,
                contentKey = { it.isPro },
                modifier = Modifier.clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
                transitionSpec = { (EnterTransition.None togetherWith ExitTransition.None).using(null) },
                label = "Pro status text",
            ) { displayed ->
                val appearance by transition.animateFloat(
                    transitionSpec = {
                        if (targetState == EnterExitState.Visible) tween(250, delayMillis = 190, easing = FastOutSlowInEasing)
                        else tween(175, easing = FastOutSlowInEasing)
                    },
                    label = "Pro label appearance",
                ) { if (it == EnterExitState.Visible) 1f else 0f }
                Row(
                    Modifier.graphicsLayer {
                        alpha = appearance
                        scaleX = .86f + .14f * appearance
                        scaleY = scaleX
                        renderEffect = blur.getOrNull(((1f - appearance) * 8).roundToInt())
                    }.padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(displayed.title, style = titleStyle, color = titleInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    displayed.detail?.let {
                        Canvas(Modifier.width(1.dp).height(13.dp)) {
                            drawLine(titleInk.copy(alpha = .27f), Offset(center.x, 0f), Offset(center.x, size.height), .5.dp.toPx())
                        }
                        Text(
                            it, modifier = Modifier.weight(1f, fill = false), style = detailStyle,
                            color = roseInk, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!unavailable) Spacer(Modifier.size(14.dp).graphicsLayer { rotationZ = arrowRotation }.drawWithCache {
                        val chevron = Path().apply {
                            moveTo(size.width * .05f, size.height * .25f)
                            lineTo(size.width * .49f, size.height * .55f)
                            lineTo(size.width * .95f, size.height * .25f)
                            lineTo(size.width * .49f, size.height * .66f)
                            close()
                        }
                        val accent = Path().apply {
                            moveTo(size.width * .52f, size.height * .72f)
                            lineTo(size.width * .93f, size.height * .43f)
                            lineTo(size.width * .53f, size.height * .78f)
                            close()
                        }
                        onDrawBehind {
                            drawPath(chevron, titleInk.copy(alpha = .9f))
                            drawPath(accent, roseInk.copy(alpha = .85f))
                        }
                    })
                }
            }
        }
    }
}

