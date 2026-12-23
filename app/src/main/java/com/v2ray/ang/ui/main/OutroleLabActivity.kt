package com.v2ray.ang.ui.main

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.OutroleLabProbe
import com.v2ray.ang.core.OutroleLabOption
import com.v2ray.ang.ui.base.BaseComponentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class OutroleLabActivity : BaseComponentActivity() {
    private val model: OutroleLabViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        if (!BuildConfig.DEBUG) return
        val state by model.state.collectAsStateWithLifecycle()
        var size by rememberSaveable { mutableIntStateOf(4) }
        var timeout by rememberSaveable { mutableIntStateOf(30) }
        var url by rememberSaveable { mutableStateOf("") }
        var showTrace by rememberSaveable { mutableStateOf(false) }
        Column(
            Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(onClick = ::finish) { Text(stringResource(android.R.string.cancel)) }
            Text(stringResource(R.string.outrole_lab_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.outrole_lab_intro))
            Text(stringResource(R.string.outrole_lab_path_options), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.outrole_lab_path_options_hint))
            OutroleLabOption.entries.forEach { option ->
                val checked = state.options[option] ?: return@forEach
                Row(
                    Modifier.fillMaxWidth().toggleable(
                        value = checked,
                        enabled = !state.running && !state.savingOption,
                        role = Role.Switch,
                        onValueChange = { model.setOption(option, it) },
                    ).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(option.title), Modifier.weight(1f).padding(end = 12.dp))
                    Switch(checked = checked, onCheckedChange = null, enabled = !state.running && !state.savingOption)
                }
            }
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text(stringResource(R.string.outrole_lab_url)) },
                supportingText = { Text(stringResource(R.string.outrole_lab_url_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !state.running,
            )
            Text(stringResource(R.string.outrole_lab_size), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutroleLabProbe.sizesMiB.forEach { value ->
                    FilterChip(size == value, { size = value }, { Text(value.toString()) }, enabled = !state.running)
                }
            }
            Text(stringResource(R.string.outrole_lab_timeout), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutroleLabProbe.timeouts.forEach { value ->
                    FilterChip(timeout == value, { timeout = value }, { Text(value.toString()) }, enabled = !state.running)
                }
            }
            if (state.running) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                state.progress?.let { Text(stringResource(R.string.outrole_lab_round, it.first, it.second)) }
                OutlinedButton(onClick = model::cancel) { Text(stringResource(android.R.string.cancel)) }
            } else Button(onClick = { model.start(size, timeout, url) }) { Text(stringResource(R.string.outrole_lab_start)) }
            state.message?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            state.result?.let { report ->
                report.trials.forEachIndexed { index, trial ->
                    Text(stringResource(R.string.outrole_lab_trial, index + 1, trial.connections, trial.mbps))
                    Text(stringResource(R.string.outrole_lab_status, trial.downloads.joinToString { it.status }))
                }
                if (report.stoppedOnProfileChange) Text(stringResource(R.string.outrole_lab_profile_changed))
                if (report.trials.all { it.trace.isEmpty() }) Text(stringResource(R.string.outrole_lab_no_trace))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showTrace = !showTrace }) { Text(stringResource(R.string.outrole_lab_trace)) }
                    Button(onClick = {
                        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText(getString(R.string.outrole_lab_title), report.asText()),
                        )
                    }) { Text(stringResource(android.R.string.copy)) }
                }
                if (showTrace) Text(report.asText(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun OutroleLabProbe.Result.asText(): String = buildString {
    appendLine("Outrole download test port=${OutroleLabProbe.PORT} profile_changed=$stoppedOnProfileChange")
    appendLine("requested_bytes_per_round=$requestedBytes configured_rx_kib=${rxKiB ?: 0} configured_tx_kib=${txKiB ?: 0}")
    trials.forEachIndexed { index, trial ->
        appendLine("round=${index + 1} connections=${trial.connections} app_bytes=${trial.bytes} elapsed_ms=${trial.elapsedMs} app_mbps=${String.format(Locale.ROOT, "%.2f", trial.mbps)}")
        trial.downloads.forEachIndexed { part, download ->
            appendLine("stream=${part + 1} status=${download.status} bytes=${download.bytes} first_byte_ms=${download.firstByteMs ?: "na"}")
            download.samples.forEach { appendLine("+${it.elapsedMs}ms stream=${part + 1} app_bytes=${it.bytes}") }
        }
        trial.trace.forEach { appendLine(it) }
    }
}

internal class OutroleLabViewModel(application: Application) : AndroidViewModel(application) {
    data class State(
        val running: Boolean = false,
        val progress: Pair<Int, Int>? = null,
        val result: OutroleLabProbe.Result? = null,
        val message: Int? = null,
        val options: Map<OutroleLabOption, Boolean> = emptyMap(),
        val savingOption: Boolean = false,
    )

    private val mutableState = kotlinx.coroutines.flow.MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init {
        viewModelScope.launch {
            val options = withContext(Dispatchers.IO) { OutroleLabOption.entries.associateWith { it.enabled() } }
            mutableState.value = mutableState.value.copy(options = options)
        }
    }

    fun setOption(option: OutroleLabOption, enabled: Boolean) {
        val state = mutableState.value
        if (state.running || state.savingOption) return
        mutableState.value = state.copy(savingOption = true)
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { option.store(enabled) }
            val current = mutableState.value
            mutableState.value = current.copy(
                savingOption = false,
                options = if (saved) current.options + (option to enabled) else current.options,
                message = if (saved) null else R.string.outrole_lab_options_error,
            )
        }
    }

    fun start(size: Int, timeout: Int, url: String) {
        if (job?.isActive == true || mutableState.value.savingOption) return
        if (!OutroleLabProbe.validUrl(url)) {
            mutableState.value = mutableState.value.copy(message = R.string.outrole_lab_invalid_url)
            return
        }
        mutableState.value = mutableState.value.copy(running = true, progress = null, result = null, message = null)
        val progress = MutableStateFlow<Pair<Int, Int>?>(null)
        job = viewModelScope.launch {
            val updates = launch {
                progress.collect { sample ->
                    if (mutableState.value.running) mutableState.value = mutableState.value.copy(progress = sample)
                }
            }
            try {
                val result = OutroleLabProbe.run(size, timeout, url) { round, total -> progress.value = round to total }
                mutableState.value = mutableState.value.copy(
                    running = false, progress = null, result = result,
                    message = R.string.outrole_lab_unavailable.takeIf { result == null },
                )
            } catch (cancelled: CancellationException) {
                mutableState.value = mutableState.value.copy(running = false, progress = null)
                throw cancelled
            } catch (_: Exception) {
                mutableState.value = mutableState.value.copy(running = false, progress = null, message = R.string.outrole_lab_failed)
            } finally {
                updates.cancel()
            }
        }
    }

    fun cancel() { job?.cancel() }
}
