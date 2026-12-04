package com.v2ray.ang.ui.main

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp

@Composable
internal fun ServerCardTitle(title: String, modifier: Modifier = Modifier) {
    var availableWidth by remember { mutableIntStateOf(0) }
    val textMeasurer = rememberTextMeasurer()
    val originalStyle = MaterialTheme.typography.bodyLarge
    val line = remember(title, originalStyle, textMeasurer) {
        textMeasurer.measure(title, originalStyle, softWrap = false, maxLines = 1)
    }
    val style = remember(title, availableWidth, line, originalStyle, textMeasurer) {
        if (availableWidth <= 0 || line.size.width <= availableWidth) {
            originalStyle
        } else {
            val maxSize = originalStyle.fontSize.value
            val minSize = minOf(12f, maxSize)
            var low = minSize
            var high = maxSize
            repeat(5) {
                val candidate = (low + high) / 2f
                val measured = textMeasurer.measure(
                    title, originalStyle.copy(fontSize = candidate.sp), softWrap = false, maxLines = 1,
                )
                if (measured.size.width <= availableWidth) low = candidate else high = candidate
            }
            originalStyle.copy(fontSize = low.sp)
        }
    }
    val fits = availableWidth <= 0 || remember(title, style, textMeasurer) {
        textMeasurer.measure(title, style, softWrap = false, maxLines = 1)
    }.size.width <= availableWidth

    Box(modifier.onSizeChanged { availableWidth = it.width }.clipToBounds(), contentAlignment = Alignment.CenterStart) {
        if (fits) {
            Text(title, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        } else key(title) {
            val scroll = rememberScrollState()
            val direction = if (line.getParagraphDirection(0) == ResolvedTextDirection.Rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Text(
                    title,
                    modifier = Modifier
                        .drawWithContent { if (scroll.value != 0) drawContent() }
                        .horizontalScroll(scroll),
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    title,
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {}
                        .drawWithContent { if (scroll.value == 0) drawContent() },
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
