package com.v2ray.ang.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.dto.AetherRouteDiagnostics

@Composable
internal fun ConnectionDiagnosticsCard(
    diagnostics: AetherRouteDiagnostics,
    showDetails: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val operatorName = diagnostics.operatorName
    val asn = diagnostics.asn
    val networkLabel = when {
        operatorName != null && asn != null -> stringResource(R.string.connection_diagnostics_network_and_asn, operatorName, asn)
        operatorName != null -> operatorName
        asn != null -> stringResource(R.string.connection_diagnostics_asn, asn)
        else -> stringResource(R.string.connection_diagnostics_unknown_network)
    }
    val routeLabel = when (diagnostics.source) {
        AetherRouteDiagnostics.Source.UNKNOWN -> null
        AetherRouteDiagnostics.Source.STORED -> stringResource(R.string.connection_diagnostics_saved)
        AetherRouteDiagnostics.Source.NORMAL -> stringResource(R.string.connection_diagnostics_standard)
        AetherRouteDiagnostics.Source.FALLBACK -> stringResource(R.string.connection_diagnostics_fallback)
    }
    val verifiedMillis = diagnostics.verifiedMillis
    val verificationLabel = when (diagnostics.outcome) {
        AetherRouteDiagnostics.Outcome.PENDING -> null
        AetherRouteDiagnostics.Outcome.PASSED -> if (verifiedMillis == null) {
            stringResource(R.string.connection_diagnostics_verified)
        } else {
            stringResource(R.string.connection_diagnostics_verified_with_time, verifiedMillis)
        }
        AetherRouteDiagnostics.Outcome.FAILED -> stringResource(R.string.connection_diagnostics_failed)
    }
    Surface(
        modifier = modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 16.dp),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (showDetails) {
                Text(stringResource(R.string.connection_diagnostics_title), style = MaterialTheme.typography.labelMedium)
            }
            DiagnosticsRow(stringResource(R.string.connection_diagnostics_network), networkLabel)
            if (showDetails && routeLabel != null) DiagnosticsRow(stringResource(R.string.connection_diagnostics_route), routeLabel)
            if (showDetails && verificationLabel != null) {
                Text(verificationLabel, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun DiagnosticsRow(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall)
    }
}
