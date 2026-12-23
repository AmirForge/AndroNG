package com.v2ray.ang.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.handler.ControlPanelBanner
import com.v2ray.ang.handler.ControlPanelUpdate

@Composable
internal fun ControlPanelBannerCard(
    banner: ControlPanelBanner,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val image = remember(banner.image) { banner.image.asImageBitmap() }
    val imageOnly = banner.title.isBlank() && banner.text.isBlank()
    val action = banner.url?.let { url ->
        Modifier.clickable(role = Role.Button) { onAction(MainAction.OpenSubscriptionLink(url)) }
    } ?: Modifier
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
        border = BorderStroke(0.75.dp, colors.primary.copy(alpha = 0.58f)),
    ) {
        Box(
            modifier = action.fillMaxWidth().heightIn(min = 104.dp),
            contentAlignment = AbsoluteAlignment.CenterRight,
        ) {
            Image(
                bitmap = image,
                contentDescription = if (imageOnly) stringResource(R.string.control_panel_sponsored) else null,
                modifier = if (imageOnly) Modifier.fillMaxWidth().height(104.dp)
                    else Modifier.matchParentSize(),
                alignment = if (imageOnly) Alignment.Center else AbsoluteAlignment.CenterLeft,
                contentScale = if (imageOnly) ContentScale.Fit else ContentScale.Crop,
            )
            if (!imageOnly) {
                val shade = Color(0xFF211520)
                Box(
                    Modifier.matchParentSize().background(
                        Brush.horizontalGradient(
                            0f to Color.Transparent,
                            0.30f to shade.copy(alpha = 0.28f),
                            0.53f to shade.copy(alpha = 0.90f),
                            1f to shade,
                        )
                    )
                )
                Column(
                    modifier = Modifier.fillMaxWidth(0.65f).padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(R.string.control_panel_sponsored),
                        color = Color(0xFFF0B7D2),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Right,
                    )
                    if (banner.title.isNotBlank()) {
                        Text(
                            banner.title,
                            color = Color(0xFFFFEFF6),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Right,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (banner.text.isNotBlank()) {
                        Text(
                            banner.text,
                            color = Color(0xFFF0CEE1),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Right,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ControlPanelUpdateDialog(update: ControlPanelUpdate, onAction: (MainAction) -> Unit) {
    val dismiss = { onAction(MainAction.DismissControlPanelUpdate(update.versionCode)) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(update.title.ifBlank { stringResource(R.string.update_new_version_found, update.versionCode) })
        },
        text = if (update.text.isBlank()) null else ({ Text(update.text) }),
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                onAction(MainAction.OpenSubscriptionLink(update.url))
            }) { Text(stringResource(R.string.update_now)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
