package com.v2ray.ang.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.enums.AetherScanMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object AetherSpeedDebugAccess {
    private val _unlocked = MutableStateFlow(false)
    val unlocked = _unlocked.asStateFlow()

    fun unlock() {
        _unlocked.value = true
    }
}

@Composable
internal fun AetherSpeedCycleControls(
    settings: AetherSpeedSettings,
    enabled: Boolean = true,
    onChange: (AetherSpeedSettings.Field, String) -> Unit,
) {
    SettingsEditItem(
        title = stringResource(R.string.aether_speed_cycle_timeout),
        value = settings.cycleTimeoutSeconds.toString(),
        enabled = enabled,
        keyboardNumber = true,
        onValueChanged = { onChange(AetherSpeedSettings.Field.CYCLE, it) },
    )
    val modes = AetherSpeedSettings.scanModes
    val labels = modes.map { stringResource(if (it == AetherScanMode.IRONCLAD)
        R.string.aether_speed_ironclad else R.string.aether_speed_super_turbo) }
    val values = modes.map { it.type }
    listOf(
        Triple(AetherSpeedSettings.Field.INITIAL_SCAN, R.string.aether_speed_initial_scan, settings.initialScan),
        Triple(AetherSpeedSettings.Field.SECONDARY_SCAN, R.string.aether_speed_secondary_scan, settings.secondaryScan),
    ).forEach { (field, label, mode) ->
        SettingsListItem(
            title = stringResource(label),
            entries = labels,
            values = values,
            selectedValue = mode.type,
            enabled = enabled,
            onSelected = { onChange(field, it) },
        )
    }
    if (!BuildConfig.DEBUG) return
    val lab = settings.lab
    Text(stringResource(R.string.aether_lab_experiment_hint), style = MaterialTheme.typography.bodySmall)
    SettingsEditItem(
        title = stringResource(R.string.aether_lab_test_mask),
        value = lab.mask,
        enabled = enabled,
        onValueChanged = { onChange(AetherSpeedSettings.Field.MASK, it) },
    )
    SettingsListItem(
        title = stringResource(R.string.aether_lab_test_queue),
        entries = listOf(
            stringResource(R.string.aether_lab_queue_serial),
            stringResource(R.string.aether_lab_queue_history),
            stringResource(R.string.aether_lab_queue_prefetch),
        ),
        values = AetherSpeedSettings.queues,
        selectedValue = lab.queue,
        enabled = enabled,
        onSelected = { onChange(AetherSpeedSettings.Field.QUEUE, it) },
    )
    listOf(
        Triple(AetherSpeedSettings.Field.HISTORY_COUNT, R.string.aether_lab_history_count, lab.historyCount),
        Triple(AetherSpeedSettings.Field.REFILL_COUNT, R.string.aether_lab_refill_count, lab.refillCount),
    ).forEach { (field, label, value) ->
        SettingsEditItem(
            title = stringResource(label),
            value = value.toString(),
            enabled = enabled,
            keyboardNumber = true,
            onValueChanged = { onChange(field, it) },
        )
    }
    TextButton(onClick = { onChange(AetherSpeedSettings.Field.RESET_LAB, "") }, enabled = enabled) {
        Text(stringResource(R.string.aether_lab_reset))
    }
}
