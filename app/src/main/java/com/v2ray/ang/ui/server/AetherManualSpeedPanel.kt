package com.v2ray.ang.ui.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.AetherRegistrationMode
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.ui.compose.SettingsEditItem
import com.v2ray.ang.ui.compose.AetherSpeedCycleControls
import com.v2ray.ang.ui.compose.FormDropdownField

@Composable
internal fun AetherManualSpeedPanel(
    state: AetherManualSpeedTest,
    enabled: Boolean,
    canSelect: Boolean,
    showRegistrationModes: Boolean,
    onRegistration: (AetherRegistrationMode?) -> Unit,
    onSetting: (AetherSpeedSettings.Field, String) -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onSelect: (AetherScanResult) -> Unit,
) {
    val settings = state.settings
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            stringResource(R.string.aether_speed_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp),
        )
        Text(
            stringResource(R.string.aether_speed_count_hint),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        if (BuildConfig.DEBUG && showRegistrationModes) {
            val modes = mapOf(
                stringResource(R.string.aether_experiment_ordinary) to null,
                stringResource(R.string.aether_experiment_warp_plus) to AetherRegistrationMode.WARP_PLUS,
                stringResource(R.string.aether_experiment_zero_trust) to AetherRegistrationMode.ZERO_TRUST,
            )
            FormDropdownField(
                label = stringResource(R.string.aether_experiment_scan_identity),
                value = modes.entries.first { it.value == state.registrationMode }.key,
                options = modes.keys.toList(),
                onValueChange = { onRegistration(modes[it]) },
                editable = false,
                enabled = !state.running,
                supportingText = if (state.registrationMode != null) stringResource(R.string.aether_experiment_scan_reported) else null,
            )
        }
        listOf(
            Triple(AetherSpeedSettings.Field.DOWNLOAD, R.string.aether_speed_download_kb, settings.downloadKb),
            Triple(AetherSpeedSettings.Field.UPLOAD, R.string.aether_speed_upload_kb, settings.uploadKb),
            Triple(AetherSpeedSettings.Field.PING, R.string.aether_speed_ping_limit, settings.maxPingMs),
            Triple(AetherSpeedSettings.Field.CONNECT, R.string.aether_speed_connect_timeout, settings.connectTimeoutSeconds),
            Triple(AetherSpeedSettings.Field.TIMEOUT, R.string.aether_speed_timeout, settings.timeoutSeconds),
            Triple(AetherSpeedSettings.Field.FIRST_BYTE, R.string.aether_speed_first_byte, settings.firstByteTimeoutSeconds),
        ).forEach { (field, label, value) ->
            SettingsEditItem(
                title = stringResource(label),
                value = value.toString(),
                enabled = !state.running,
                keyboardNumber = true,
                onValueChanged = { onSetting(field, it) },
            )
        }
        AetherSpeedCycleControls(settings, enabled = !state.running, onChange = onSetting)
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRun, enabled = enabled && !state.running) {
                Text(stringResource(if (state.running) R.string.aether_speed_running else R.string.aether_speed_run))
            }
            if (state.running) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
            }
        }
        if (state.profile != null && state.results.isEmpty()) {
            val message = if (state.registrationMissing) R.string.aether_experiment_scan_missing else R.string.aether_speed_no_results
            Text(stringResource(message), Modifier.padding(16.dp))
        }
        state.results.forEachIndexed { index, result ->
            val id = AetherScanner.encode(result.route)
            key(id) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(id, style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Ltr))
                    result.points?.let { points ->
                        val label = stringResource(R.string.aether_speed_points, points)
                        val medal = listOf("🥇", "🥈", "🥉").getOrNull(index)
                        Text(
                            if (medal == null) label else stringResource(R.string.aether_speed_medal, medal, label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    val sample = result.sample
                    sample.connectionMs?.let { elapsed ->
                        Text(stringResource(R.string.aether_speed_connect_ms, elapsed))
                    }
                    val empty = stringResource(R.string.aether_speed_unavailable)
                    val ping = sample.pingMs?.let { stringResource(R.string.aether_speed_ms, it) } ?: empty
                    val download = sample.downloadMbps?.let { stringResource(R.string.aether_speed_mbps, it) } ?: empty
                    val upload = sample.uploadMbps?.let { stringResource(R.string.aether_speed_mbps, it) } ?: empty
                    Text(stringResource(R.string.aether_speed_metrics, ping, download, upload))
                    if (BuildConfig.DEBUG) {
                        val instagramStatus = when (sample.instagramPassed) {
                            true -> R.string.aether_speed_instagram_pass
                            false -> R.string.aether_speed_instagram_fail
                            null -> R.string.aether_speed_instagram_skipped
                        }
                        Text(stringResource(instagramStatus), style = MaterialTheme.typography.bodySmall)
                    }
                    if (settings.maxPingMs > 0 && (sample.pingMs ?: 0L) > settings.maxPingMs) {
                        Text(stringResource(R.string.aether_speed_over_ping_limit),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (sample.downloadMbps == null) {
                        val httpError = sample.downloadHttpError
                        Text(
                            when {
                                sample.tunnelUnavailable -> stringResource(R.string.aether_speed_tunnel_unavailable)
                                httpError != null -> stringResource(R.string.connection_test_error_status_code, httpError)
                                else -> stringResource(R.string.aether_speed_no_sample)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (canSelect && (sample.downloadMbps != null || result.scanFallback)) {
                        TextButton(onClick = { onSelect(result.route) }) {
                            Text(stringResource(R.string.aether_speed_use_endpoint))
                        }
                    }
                }
            }
        }
    }
}
