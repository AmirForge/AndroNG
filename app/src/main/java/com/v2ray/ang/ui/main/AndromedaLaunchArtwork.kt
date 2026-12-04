package com.v2ray.ang.ui.main

import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.view.Window
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import com.v2ray.ang.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

@Composable
internal fun AndromedaLaunchArtwork(window: Window, onFinished: () -> Unit) {
    val resources = LocalContext.current.resources
    val finish by rememberUpdatedState(onFinished)
    var artwork by remember { mutableStateOf<AnimatedImageDrawable?>(null) }
    BackHandler { finish() }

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

    LaunchedEffect(resources) {
        artwork = withTimeoutOrNull(450L) {
            withContext(Dispatchers.IO) {
                try {
                    ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(resources, R.drawable.andro_launch_galaxy),
                    ) as? AnimatedImageDrawable
                } catch (_: IOException) {
                    null
                }
            }
        }
        if (artwork != null) delay(1_750L)
        finish()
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
        val animation = artwork
        if (animation != null) {
            AndroidView(
                factory = { context ->
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageDrawable(animation)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            DisposableEffect(animation) {
                val callback = object : Animatable2.AnimationCallback() {
                    override fun onAnimationEnd(drawable: Drawable?) {
                        finish()
                    }
                }
                animation.repeatCount = 0
                animation.registerAnimationCallback(callback)
                animation.start()
                onDispose {
                    animation.unregisterAnimationCallback(callback)
                    animation.stop()
                }
            }
        }
    }
}
