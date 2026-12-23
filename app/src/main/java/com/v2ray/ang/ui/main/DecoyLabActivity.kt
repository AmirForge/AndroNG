package com.v2ray.ang.ui.main

import android.app.Application
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.DecoyLabRunner
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.base.BaseComponentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DecoyLabActivity : BaseComponentActivity() {
    private val model: DecoyLabViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        if (!BuildConfig.DEBUG) return
        val state by model.state.collectAsStateWithLifecycle()
        var picking by remember { mutableStateOf(false) }
        var names by rememberSaveable { mutableStateOf("") }
        var size by rememberSaveable { mutableStateOf("2048") }
        Column(
            Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val textColor = MaterialTheme.colorScheme.onBackground
            Text(stringResource(R.string.decoy_lab_title), color = textColor, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.decoy_lab_help), color = textColor)
            Box {
                OutlinedButton({ picking = true }, enabled = !state.running && state.choices.isNotEmpty()) {
                    Text(state.choices[state.selected] ?: stringResource(R.string.decoy_lab_choose))
                }
                DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                    state.choices.forEach { (guid, title) ->
                        key(guid) {
                            DropdownMenuItem(text = { Text(title) }, onClick = {
                                model.select(guid)
                                picking = false
                            })
                        }
                    }
                }
            }
            OutlinedTextField(names, { names = it }, Modifier.fillMaxWidth(), enabled = !state.running,
                label = { Text(stringResource(R.string.decoy_lab_domains)) }, minLines = 4, maxLines = 8)
            OutlinedTextField(size, { size = it }, enabled = !state.running, singleLine = true,
                label = { Text(stringResource(R.string.decoy_lab_size)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { model.start(names, size) }, enabled = !state.running && state.selected != null) {
                    Text(stringResource(R.string.social_lab_start))
                }
                if (state.running) OutlinedButton(onClick = model::stop) { Text(stringResource(android.R.string.cancel)) }
            }
            if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.current?.let { Text(stringResource(R.string.decoy_lab_progress, it), color = textColor) }
            state.message?.let { Text(stringResource(it), color = textColor) }
            val ordered = if (state.running) state.samples else state.samples.sortedByDescending { it.uploadMbps ?: -1.0 }
            ordered.forEach { sample ->
                val status = when (sample.status) {
                    DecoyLabRunner.Status.CORE_FAILED -> R.string.decoy_lab_core_failed
                    DecoyLabRunner.Status.CONNECTION_FAILED -> R.string.decoy_lab_connection_failed
                    DecoyLabRunner.Status.UPLOAD_FAILED -> R.string.decoy_lab_upload_failed
                    DecoyLabRunner.Status.COMPLETE -> R.string.decoy_lab_complete
                }
                Text(listOfNotNull(sample.name, sample.address, stringResource(status), sample.detail,
                    sample.delayMs?.let { stringResource(R.string.decoy_lab_delay, it) },
                    sample.uploadMbps?.let { stringResource(R.string.decoy_lab_rate, it) }).joinToString(" · "), color = textColor)
            }
        }
    }
}

internal class DecoyLabViewModel(private val app: Application) : AndroidViewModel(app) {
    data class State(
        val choices: Map<String, String> = emptyMap(),
        val selected: String? = null,
        val running: Boolean = false,
        val current: String? = null,
        val message: Int? = null,
        val samples: List<DecoyLabRunner.Sample> = emptyList(),
    )

    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private var scan: Job? = null

    init {
        if (BuildConfig.DEBUG) viewModelScope.launch {
            val (choices, selected) = withContext(Dispatchers.IO) {
                val choices = MmkvManager.decodeAllServerList().mapNotNull { guid ->
                    val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
                    if (DecoyLabRunner.supports(ManagedConnectionPolicy.effectiveProfile(profile))) guid to profile.remarks else null
                }.toMap()
                choices to MmkvManager.getSelectServer()?.takeIf(choices::containsKey)
            }
            mutable.update { it.copy(choices = choices, selected = selected ?: choices.keys.firstOrNull()) }
        }
    }

    fun select(guid: String) {
        mutable.update { if (!it.running && guid in it.choices) it.copy(selected = guid) else it }
    }

    fun stop() { scan?.cancel() }

    fun start(raw: String, size: String) {
        val guid = state.value.selected ?: return
        if (!BuildConfig.DEBUG || state.value.running) return
        val kib = size.toIntOrNull()?.takeIf { it in 1..16_384 }
        if (kib == null || raw.isBlank()) {
            mutable.update { it.copy(message = R.string.decoy_lab_input_error) }
            return
        }
        mutable.update { it.copy(running = true, samples = emptyList(), message = null) }
        scan = viewModelScope.launch {
            try {
                val candidates = withContext(Dispatchers.Default) { DecoyLabRunner.candidates(raw) }
                val profile = withContext(Dispatchers.IO) {
                    MmkvManager.decodeServerConfig(guid)?.let(ManagedConnectionPolicy::effectiveProfile)
                }
                if (profile == null || !DecoyLabRunner.supports(profile)) {
                    mutable.update { it.copy(message = R.string.decoy_lab_choose) }
                    return@launch
                }
                if (AetherRouteRefresh.directNetwork(app) == null) {
                    mutable.update { it.copy(message = R.string.decoy_lab_need_network) }
                    return@launch
                }
                DecoyLabRunner.run(app, profile, candidates, kib,
                    onProgress = { name -> mutable.update { it.copy(current = name) } },
                    onResult = { sample -> mutable.update { it.copy(samples = it.samples + sample) } })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalArgumentException) {
                mutable.update { it.copy(message = R.string.decoy_lab_input_error) }
            } catch (_: Exception) {
                mutable.update { it.copy(message = R.string.decoy_lab_run_error) }
            } finally {
                mutable.update { it.copy(running = false, current = null) }
            }
        }
    }
}
