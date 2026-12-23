package com.v2ray.ang.ui.main

import android.view.Window
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.core.view.WindowCompat
import com.v2ray.ang.R
import kotlin.math.PI
import kotlin.math.cos

@Composable
internal fun AndromedaLaunchArtwork(window: Window) {
    val fade = remember { Animatable(0f) }
    LaunchedEffect(Unit) { fade.animateTo(1f, tween(240)) }
    val twinkle = rememberInfiniteTransition(label = "Splash stars").animateFloat(
        0f, 1f, infiniteRepeatable(tween(2200)), label = "Star phase",
    )

    DisposableEffect(window) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val lightStatus = bars.isAppearanceLightStatusBars
        val lightNavigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        onDispose {
            bars.isAppearanceLightStatusBars = lightStatus
            bars.isAppearanceLightNavigationBars = lightNavigation
        }
    }

    Box(
        Modifier.fillMaxSize()
            .background(colorResource(R.color.andro_launch_background))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            },
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }, contentAlignment = Alignment.Center) {
            val artwork = painterResource(R.drawable.andro_launch_andromeda)
            Image(artwork, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            Canvas(Modifier.matchParentSize()) {
                val source = artwork.intrinsicSize
                val scale = ContentScale.Fit.computeScaleFactor(source, size)
                val width = source.width * scale.scaleX
                val height = source.height * scale.scaleY
                val left = (size.width - width) / 2f
                val top = (size.height - height) / 2f
                val stars = listOf(Offset(.23f, .22f), Offset(.78f, .30f), Offset(.79f, .75f), Offset(.17f, .61f), Offset(.65f, .83f), Offset(.68f, .15f))
                stars.forEachIndexed { index, star ->
                    val pulse = (1f - cos((twinkle.value + index * .37f) * 2f * PI.toFloat())) / 2f
                    val center = Offset(left + star.x * width, top + star.y * height)
                    drawCircle(Color(0xFFE7ADD1).copy(alpha = pulse * .17f), radius = width * .009f, center = center)
                    drawCircle(Color(0xFFF7DCEB).copy(alpha = .22f + pulse * .70f), radius = width * (.0018f + pulse * .0014f),
                        center = Offset(left + star.x * width, top + star.y * height))
                }
            }
        }
    }
}

