package com.v2ray.ang.ui.main

import androidx.activity.viewModels
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.ui.base.BaseComponentActivity
import java.util.Locale
import kotlin.math.roundToInt

class UploadLabActivity : BaseComponentActivity() {
    private val model: UploadLabModel by viewModels()

    @Composable
    override fun ScreenContent() {
        val state by model.state.collectAsStateWithLifecycle()
        val background by model.backgroundStatus.collectAsStateWithLifecycle()
        val group = state.groups.getOrNull(state.selected)
        var open by remember { mutableStateOf(false) }
        var size by rememberSaveable { mutableStateOf("25") }
        var connect by rememberSaveable { mutableStateOf("5") }
        var first by rememberSaveable { mutableStateOf("5") }
        var timeout by rememberSaveable { mutableStateOf("8") }
        var repeats by rememberSaveable { mutableStateOf("1") }
        var pingUrl by rememberSaveable { mutableStateOf("https://speed.cloudflare.com/__down?bytes=0") }
        var uploadUrl by rememberSaveable { mutableStateOf("https://speed.cloudflare.com/__up") }
        var pingStatus by rememberSaveable { mutableStateOf("200") }
        LaunchedEffect(group?.id,group?.plan) {
            if (group != null && HighestUpload.isPanelAll(group.id)) {
                val settings = group.plan.options
                size = settings.kib.toString()
                connect = settings.connect.toString()
                first = settings.first.toString()
                timeout = settings.upload.toString()
                repeats = settings.repeats.toString()
                pingUrl = settings.pingUrl
                uploadUrl = settings.uploadUrl
                pingStatus = settings.pingStatus.toString()
            }
        }
        val opts = LabOptions(size.number(), connect.number(), first.number(), timeout.number(), repeats.number(),
            pingUrl.trim(), uploadUrl.trim(), pingStatus.number())
        val validUrls = opts.pingUrl.toHttpUrlOrNull() != null &&
            opts.uploadUrl.toHttpUrlOrNull()?.isHttps == true && opts.pingStatus in 200..299
        val valid = validUrls && opts.kib in 1..16384 && opts.connect in 1..120 && opts.first in 1..120 &&
            opts.upload in 1..300 && opts.repeats in 1..5
        var routes by rememberSaveable { mutableStateOf("") }
        var manualJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        val manualResults = remember { mutableStateListOf<String>() }
        val scope = rememberCoroutineScope()
        val top = state.rows.firstOrNull()?.let { if (state.highest) it.rate else it.quality } ?: 0.0
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding().imePadding().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Upload Lab", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = { finish() }) { Text("Close") }
                }
                Text(state.message, maxLines = 4)
                if (state.total > 0) Text("${state.progress} / ${state.total}")
                if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Button(onClick = model::stop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.rows.isNotEmpty()) item {
                        Text(if (state.highest) "Highest Upload · median Mbps" else "Median Mbps × success rate · best = 100")
                    }
                    items(state.rows, key = { it.name }) { row ->
                        val metric = if (state.highest) row.rate else row.quality
                        val score = if (top > 0) (100 * metric / top).roundToInt() else 0
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text(row.name, style = MaterialTheme.typography.titleMedium)
                                if (row === state.rows.firstOrNull() && top > 0) Text(if (state.busy || state.progress < state.total) "Leading" else "Best",
                                    color = MaterialTheme.colorScheme.primary)
                                Text("$score/100 · ${row.samples.size}/${row.attempts} successful")
                                if (row.samples.isNotEmpty()) Text("Median %.3f Mbps".format(Locale.US, row.rate))
                                row.samples.forEach { s ->
                                    if (s.recovery.isNotEmpty()) Text("Recovered after ${s.recovery}")
                                    Text("%.3f Mbps · Connect %d ms · Start %d ms · Upload %d ms".format(
                                        Locale.US, s.rate, s.ping, s.start, s.elapsed), style = MaterialTheme.typography.bodySmall)
                                }
                                if (row.error.isNotEmpty()) Text(row.error, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    item {
                        Text("Manual DNS routes", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(routes, { routes = it }, Modifier.fillMaxWidth(),
                            label = { Text("Hostnames, one per line") }, enabled = manualJob == null, minLines = 3)
                        Button(onClick = {
                            if (manualJob != null) {
                                manualJob?.cancel()
                            } else {
                                val network = labNetwork()
                                val host = Regex("(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
                                val names = routes.lineSequence().map { it.trim().trimEnd('.').lowercase(Locale.ROOT) }
                                    .filter { it.isNotEmpty() }.distinct().toList()
                                manualResults.clear()
                                if (network == null || names.isEmpty() || names.size > 100 || names.any { !host.matches(it) }) {
                                    manualResults.add("Turn off VPN and enter 1 to 100 valid hostnames.")
                                } else {
                                    manualJob = scope.launch {
                                        try {
                                            val resolved = resolveManualRoutes(network, names) { line ->
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { manualResults.add(line) }
                                            }
                                            if (labNetwork() == network) model.start(opts, resolved)
                                            else manualResults.add("Network changed. Run again.")
                                        } finally {
                                            manualJob = null
                                        }
                                    }
                                }
                            }
                        }, enabled = manualJob != null || (!state.busy && valid && group?.profiles?.size == 1)) {
                            Text(if (manualJob == null) "Test all IPs in list" else "Stop DNS lookup")
                        }
                    }
                    if (manualResults.isNotEmpty()) item {
                        Text("DNS results. Upload results are listed by IP below.")
                    }
                    items(manualResults) { Text(it) }
                    if (!state.busy) item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row {
                                Box(Modifier.weight(1f)) {
                                    OutlinedButton(onClick = { open = true }, enabled = group != null && manualJob == null) {
                                        Text(group?.let { "${it.name} (${it.profiles.size}) ▾" } ?: "Subscription")
                                    }
                                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                                        state.groups.forEachIndexed { index, g ->
                                            DropdownMenuItem(text = { Text("${g.name} (${g.profiles.size})") },
                                                onClick = { model.select(index); open = false })
                                        }
                                    }
                                }
                                TextButton(onClick = model::reload, enabled = !state.loading && manualJob == null) { Text("Reload") }
                            }
                            Text("VPN off · Saved VLESS TLS profiles only · Cloudflare")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Field("Upload KiB", size) { size = it }
                                Field("Repeats", repeats) { repeats = it }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Field("Connect s", connect) { connect = it }
                                Field("Upload start (s)", first) { first = it }
                            }
                            Row { Field("Upload timeout (seconds)", timeout) { timeout = it } }
                            OutlinedTextField(pingUrl, { pingUrl = it }, Modifier.fillMaxWidth(),
                                label = { Text("Ping URL (GET)") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                            Row { Field("Expected ping status", pingStatus) { pingStatus = it } }
                            OutlinedTextField(uploadUrl, { uploadUrl = it }, Modifier.fillMaxWidth(),
                                label = { Text("Upload HTTPS URL (POST)") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                            if (!validUrls) Text("Enter a valid ping URL, an HTTPS upload URL and a 2xx ping status.")
                            Text("One recovery attempt for a dropped connection. Only the default Cloudflare test can resend data.")
                            if (!valid) Text("1–16384 KiB · 1–5 repeats · Connect/first 1–120 s · Upload 1–300 s")
                            if (valid && group != null && routes.isBlank()) {
                                val mb = group.profiles.size * opts.kib.toDouble() * opts.repeats / 1024
                                Text("Base payload: %.2f MiB + overhead".format(Locale.US, mb))
                            }
                            if (routes.isNotBlank()) Text("Use Test all IPs in list above.")
                            if (group != null && HighestUpload.isPanelAll(group.id) && routes.isBlank()) {
                                Text("Automatic upload - every ${group.plan.hours} h - panel settings")
                                Text("Uses mobile data even when the app is closed. Notifications must be enabled.")
                                if (!group.plan.enabled) Text("Paused by panel")
                                OutlinedButton(onClick = { model.schedule(!group.auto) },
                                    enabled = group.auto || group.plan.enabled, modifier = Modifier.fillMaxWidth()) {
                                    Text(if (group.auto) "Turn off automatic uploads" else "Enable automatic uploads")
                                }
                                if (background.isNotBlank()) Text(background)
                                OutlinedButton(onClick = { model.background(group.id,opts) },
                                    enabled = valid && manualJob == null, modifier = Modifier.fillMaxWidth()) {
                                    Text("Run once in background")
                                }
                                TextButton(onClick = { model.background(group.id,null) }) { Text("Stop one-time test") }
                                Text("Highest Upload tests each eligible IP on this network. Data use grows with the IP count.")
                                Button(onClick = { model.start(opts, highest = true) },
                                    enabled = valid && manualJob == null,
                                    modifier = Modifier.fillMaxWidth()) { Text("Highest Upload · Subscription DNS") }
                            }
                            Button(onClick = { model.start(opts) }, enabled = group != null && valid && manualJob == null && routes.isBlank(),
                                modifier = Modifier.fillMaxWidth()) { Text("Test saved profiles only") }
                        }
                    }

                }
            }
        }
    }

    private fun String.number() = toIntOrNull() ?: 0

    @Composable
    private fun RowScope.Field(label: String, value: String, change: (String) -> Unit) {
        OutlinedTextField(value, { if (it.length <= 5 && it.all(Char::isDigit)) change(it) },
            modifier = Modifier.weight(1f), label = { Text(label) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
}



