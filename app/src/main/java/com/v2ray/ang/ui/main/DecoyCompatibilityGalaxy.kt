package com.v2ray.ang.ui.main

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

private data class CompatibilityStar(
    val arm: Int, val distance: Float, val spread: Float,
    val radius: Float, val alpha: Float, val phase: Float,
)

@Composable
internal fun DecoyCompatibilityGalaxy(modifier: Modifier = Modifier) {
    val turn = (2 * PI).toFloat()
    val stars = remember {
        val random = Random(171)
        List(360) { index ->
            CompatibilityStar(
                index % 3, .12f + random.nextFloat().pow(1.18f) * .88f,
                (random.nextFloat() - .5f) * 1.03f, .20f + random.nextFloat().pow(2.8f) * 1.22f,
                .16f + random.nextFloat() * .72f, random.nextFloat() * turn,
            )
        }
    }
    val time = produceState(0f) {
        val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (scale <= 0f) {
            value = 5f
            return@produceState
        }
        var previous = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            value += ((now - previous) / 1_000_000_000f).coerceIn(0f, .045f) / scale
            previous = now
        }
    }
    val rose = MaterialTheme.colorScheme.primary
    val violet = Color(0xFF9C7BC8)
    val starlight = lerp(rose, MaterialTheme.colorScheme.onSurface, .72f)
    Canvas(modifier) {
        val seconds = time.value
        val progress = ((seconds - .35f) / 2.1f).coerceIn(0f, 1f)
        val collapse = progress * progress * (3f - 2f * progress)
        val spin = seconds * .14f + collapse * 1.12f
        val dim = 1f - collapse * .42f
        val nucleus = Offset(size.width * .54f, size.height * .51f)
        val unit = minOf(size.width / 448f, size.height / 228f)
        if (unit <= 0f) return@Canvas
        fun project(radius: Float, angle: Float): Offset {
            val x = radius * cos(angle)
            val y = radius * sin(angle)
            return nucleus + Offset(191f * x, 56f * y - 29f * x) * unit
        }
        fun glow(radius: Float, inner: Color, middle: Color) {
            val r = radius * unit
            drawCircle(
                Brush.radialGradient(0f to inner, .47f to middle, 1f to Color.Transparent, center = nucleus, radius = r),
                r, nucleus,
            )
        }

        glow(134f, rose.copy(alpha = .17f), violet.copy(alpha = .08f))
        for (arm in 0..2) {
            val tint = if (arm == 1) violet else rose
            for (index in 1..64) {
                val r = .11f + index * .0136f
                val end = r + .0136f
                val offset = arm * turn / 3f + spin
                val from = project(r, offset + 4.8f * r)
                val to = project(end, offset + 4.8f * end)
                val fade = sin(PI.toFloat() * index / 66f) * dim
                drawLine(tint, from, to, strokeWidth = unit * 6f, alpha = fade * .036f)
                drawLine(tint, from, to, strokeWidth = unit * .65f, alpha = fade * .29f)
            }
        }
        stars.forEachIndexed { index, star ->
            val radius = star.distance - collapse * .105f * (1f - star.distance)
            val angle = star.arm * turn / 3f + 4.8f * radius + star.spread + spin + (1f - radius) * seconds * .11f
            val point = project(radius, angle)
            val brightness = star.alpha * (.76f + .24f * sin(star.phase + seconds * (.8f + radius))) * dim
            if (index % 31 == 0) {
                drawLine(starlight, point - Offset(3f * unit, 0f), point + Offset(3f * unit, 0f), unit * .48f, alpha = brightness)
                drawLine(starlight, point - Offset(0f, 2.6f * unit), point + Offset(0f, 2.6f * unit), unit * .48f, alpha = brightness)
            }
            drawCircle(starlight, star.radius * unit, point, alpha = brightness)
        }
        glow(42f, starlight, rose.copy(alpha = .23f))
        if (collapse > 0f) {
            val radius = 18.5f * unit * collapse
            drawCircle(Color(0xFF100D15), radius, nucleus, alpha = collapse)
            drawArc(
                starlight, 203f, 111f, false, nucleus - Offset(radius, radius), Size(2 * radius, 2 * radius),
                alpha = collapse * .65f, style = Stroke(unit * .8f),
            )
            rotate(-9f, nucleus) {
                val ring = Size(82f * unit, 15.2f * unit)
                drawArc(
                    rose, 14f, 151f, false, nucleus - Offset(ring.width / 2f, ring.height / 2f), ring,
                    alpha = collapse * .69f, style = Stroke(unit * .7f),
                )
            }
        }
    }
}
