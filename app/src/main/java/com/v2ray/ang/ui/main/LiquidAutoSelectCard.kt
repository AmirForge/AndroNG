package com.v2ray.ang.ui.main

import android.graphics.Matrix
import android.graphics.SweepGradient
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp

@Composable
internal fun LiquidAutoSelectCard(
    checked: Boolean,
    title: String, subtitle: String, enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    compactTitle: Boolean = false,
    fontFamily: FontFamily = FontFamily.Default // برای وزیرمتن، فونت خودت را بده
) {
    // ---------- انتقال بین خاموش و روشن ----------
    val t by animateFloatAsState(if (checked) 1f else 0f, tween(600), label = "on")
    val corner by animateDpAsState(
        if (checked) 34.dp else 24.dp, tween(600), label = "corner"
    )
    val borderColor by animateColorAsState(
        if (checked) Color(0x66F3C9B8) else Color(0xFFA8688A), tween(500), label = "border"
    )
    val subColor by animateColorAsState(
        if (checked) Color.White else Color(0xFFD3B4C6), tween(500), label = "sub"
    )

    // ---------- فشردن با برگشت فنری ----------
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        if (pressed) 0.97f else 1f,
        spring(dampingRatio = 0.4f, stiffness = 500f),
        label = "press"
    )

    // ---------- انیمیشن‌های همیشگی ----------
    // مقدارها فقط داخل فاز رسم خوانده می‌شوند تا recomposition اضافه نداشته باشیم
    val loop = rememberInfiniteTransition(label = "loop")

    @Composable
    fun pingPong(millis: Int, offset: Int = 0, easing: Easing = FastOutSlowInEasing) =
        loop.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(millis, easing = easing),
                repeatMode = RepeatMode.Reverse,
                initialStartOffset = StartOffset(offset, StartOffsetType.FastForward)
            ),
            label = "pingPong"
        )

    val drift1 = pingPong(7000)
    val drift2 = pingPong(9000, 3000)
    val drift3 = pingPong(11000, 6000)
    val breathe = pingPong(2000)
    val blob = pingPong(1500)
    val rimAngle = loop.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(5000, easing = LinearEasing)),
        label = "rim"
    )

    val shape = androidx.compose.foundation.shape.RoundedCornerShape(corner)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Row(
            modifier = modifier

                .fillMaxWidth()
                .height(104.dp)
                .graphicsLayer {
                    val s = pressScale * (1f + 0.018f * breathe.value * t)
                    scaleX = s
                    scaleY = s
                }
                .clip(shape)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Switch,
                    onValueChange = onCheckedChange
                )
                .drawWithContent {
                    drawCardBackground(t)
                    if (t > 0f) {
                        drawRibbons(t, drift1.value, drift2.value, drift3.value)
                        drawGlass(corner.toPx(), t)
                    }
                    drawContent()

                    val stroke = 1.5.dp.toPx()
                    val radius = CornerRadius(corner.toPx() - stroke / 2)
                    val topLeft = Offset(stroke / 2, stroke / 2)
                    val inner = Size(size.width - stroke, size.height - stroke)

                    drawRoundRect(borderColor, topLeft, inner, radius, style = Stroke(stroke))
                    if (t > 0f) {
                        drawRoundRect(
                            brush = rimBrush(size, rimAngle.value),
                            topLeft = topLeft,
                            size = inner,
                            cornerRadius = radius,
                            alpha = t,
                            style = Stroke(stroke)
                        )
                    }
                }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = title,
                    style = TextStyle(
                        color = Color(0xFFF6EAF1),
                        fontSize = if (compactTitle) 14.sp else 17.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = fontFamily,
                        shadow = Shadow(Color(0x99000000), Offset(0f, 2f), 8f)
                    )
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = subtitle,
                    style = TextStyle(color = subColor, fontSize = 12.sp, fontFamily = fontFamily)
                )
            }

            BlobButton(checked = checked, t = t, phase = { blob.value })
        }
    }
}

/** دکمه‌ی مایع با شکل متغیر */
@Composable
private fun BlobButton(checked: Boolean, t: Float, phase: () -> Float) {
    Canvas(Modifier.size(58.dp)) {
        val path = blobPath(size, 18.dp.toPx(), t, phase())

        drawPath(path, lerp(Color(0xFFEE9AC6), Color(0xB0EE9AC6), t))
        if (t > 0f) {
            drawPath(
                path,
                Brush.linearGradient(
                    0f to Color.White,
                    0.45f to Color(0x22FFFFFF),
                    1f to Color(0x88FFFFFF)
                ),
                alpha = t,
                style = Stroke(1.5.dp.toPx())
            )
        }

        // آیکن‌ها در فضای 24 در 24، با عرض 26dp
        val unit = 26.dp.toPx() / 24f
        val start = (size.width - 26.dp.toPx()) / 2
        val iconColor = lerp(Color(0xFF47203A), Color.White, t)

        withTransform({
            translate(start, start)
            scale(unit, unit, pivot = Offset.Zero)
        }) {
            if (checked) {
                drawRoundRect(iconColor, Offset(5f, 5f), Size(14f, 14f), CornerRadius(3f))
            } else {
                val play = Path().apply {
                    moveTo(7f, 4f)
                    lineTo(20f, 12f)
                    lineTo(7f, 20f)
                    close()
                }
                drawPath(play, iconColor)
            }
        }
    }
}

/** معادل border-radius درصدی CSS: برای هر گوشه شعاع افقی و عمودی جدا */
private fun blobPath(size: Size, restRadius: Float, t: Float, phase: Float): Path {
    // ترتیب: بالا-چپ، بالا-راست، پایین-راست، پایین-چپ
    val ax = floatArrayOf(.42f, .58f, .55f, .45f)
    val ay = floatArrayOf(.50f, .45f, .55f, .50f)
    val bx = floatArrayOf(.58f, .42f, .43f, .57f)
    val by = floatArrayOf(.45f, .57f, .43f, .55f)

    val rx = FloatArray(4) { lerp(restRadius, lerp(ax[it], bx[it], phase) * size.width, t) }
    val ry = FloatArray(4) { lerp(restRadius, lerp(ay[it], by[it], phase) * size.height, t) }
    val w = size.width
    val h = size.height

    return Path().apply {
        arcTo(Rect(0f, 0f, 2 * rx[0], 2 * ry[0]), 180f, 90f, false)
        arcTo(Rect(w - 2 * rx[1], 0f, w, 2 * ry[1]), 270f, 90f, false)
        arcTo(Rect(w - 2 * rx[2], h - 2 * ry[2], w, h), 0f, 90f, false)
        arcTo(Rect(0f, h - 2 * ry[3], 2 * rx[3], h), 90f, 90f, false)
        close()
    }
}

private fun DrawScope.drawCardBackground(t: Float) {
    drawRect(Color(0xFF4C3044))
    if (t > 0f) {
        drawRect(
            Brush.linearGradient(
                0f to Color(0xFF2A0F1F),
                0.55f to Color(0xFF4A1D38),
                1f to Color(0xFF1D0D24)
            ),
            alpha = t
        )
    }
}

/** سه نوار ابریشمی. محو بودن با گرادیان شعاعی ساخته شده، پس روی همه‌ی نسخه‌ها کار می‌کند */
private fun DrawScope.drawRibbons(t: Float, p1: Float, p2: Float, p3: Float) {
    fun ribbon(top: Float, height: Float, core: Color, edge: Color, p: Float, alpha: Float) {
        val width = size.width * 1.5f
        val center = Offset(size.width / 2, (top + height / 2).dp.toPx())
        val squash = (height + 52f).dp.toPx() / width

        withTransform({
            rotate(-14f, center)
            translate(this@drawRibbons.run { 70.dp.toPx() } * p, this@drawRibbons.run { 35.dp.toPx() } * p)
            scale(1f + 0.3f * p, (1f + 0.3f * p) * squash, center)
        }) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to core.copy(alpha = 0.75f),
                    0.45f to edge.copy(alpha = 0.7f),
                    1f to edge.copy(alpha = 0f),
                    center = center,
                    radius = width / 2
                ),
                radius = width / 2,
                center = center,
                alpha = alpha * t
            )
        }
    }

    ribbon(-6f, 44f, Color(0xFFF0A8C8), Color(0xFFB83F7C), p1, 0.6f)
    ribbon(46f, 44f, Color(0xFFA8507F), Color(0xFF6A3290), p2, 0.6f)
    ribbon(82f, 22f, Color(0xFFFFF0E0), Color(0xFFE8B89A), p3, 0.3f)
}

/** لایه‌ی شیشه و بازتاب لبه‌ها */
private fun DrawScope.drawGlass(radius: Float, t: Float) {
    drawRect(
        Brush.linearGradient(
            0f to Color(0x14FFFFFF),
            0.45f to Color(0x401A0E16),
            1f to Color(0x0AFFFFFF),
            start = Offset(size.width * 0.35f, 0f),
            end = Offset(size.width * 0.65f, size.height)
        ),
        alpha = t
    )

    val inset = 2.dp.toPx()
    drawRoundRect(
        brush = Brush.linearGradient(
            0f to Color(0x80FFFFFF),
            0.5f to Color(0x10FFFFFF),
            1f to Color(0x40FFFFFF)
        ),
        topLeft = Offset(inset, inset),
        size = Size(size.width - 2 * inset, size.height - 2 * inset),
        cornerRadius = CornerRadius(radius - inset),
        alpha = t,
        style = Stroke(1.dp.toPx())
    )
}

/** نور چرخان دور لبه، معادل conic-gradient */
private fun rimBrush(size: Size, angle: Float): ShaderBrush {
    val clear = 0x00FFFFFF
    val shader = SweepGradient(
        size.width / 2,
        size.height / 2,
        intArrayOf(clear, 0xFFFFFFFF.toInt(), clear, clear, 0xFFFFD0EA.toInt(), clear, clear),
        floatArrayOf(0f, .12f, .30f, .50f, .62f, .80f, 1f)
    )
    shader.setLocalMatrix(
        Matrix().apply { setRotate(angle - 90f, size.width / 2, size.height / 2) }
    )
    return ShaderBrush(shader)
}



