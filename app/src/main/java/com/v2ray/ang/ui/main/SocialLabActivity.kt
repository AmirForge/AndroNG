package com.v2ray.ang.ui.main

import android.app.Application
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.AetherExit
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.AetherCalibrationMode
import com.v2ray.ang.core.AetherNetworkMemory
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.base.BaseComponentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SocialLabActivity : BaseComponentActivity() {
    companion object {
        internal const val PROFILE_SAVED = "social_lab_profile_saved"
    }

    private val model: SocialLabViewModel by viewModels()

    @Composable
    override fun ScreenContent() {
        if (!BuildConfig.DEBUG) return
        val state by model.state.collectAsStateWithLifecycle()
        LaunchedEffect(state.saved) {
            if (state.saved) setResult(RESULT_OK, android.content.Intent().putExtra(PROFILE_SAVED, true))
        }
        var outrole by rememberSaveable { mutableStateOf("") }
        var sni by rememberSaveable { mutableStateOf("") }
        var mode by rememberSaveable { mutableStateOf(AetherCalibrationMode.FASTEST) }
        var picking by remember { mutableStateOf(false) }
        Column(
            Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.social_lab_title), style = MaterialTheme.typography.titleLarge)
            Box {
                OutlinedButton(onClick = { picking = true }, enabled = !state.running && state.choices.isNotEmpty()) {
                    Text(state.choices[outrole] ?: stringResource(R.string.aether_lab_outrole))
                }
                DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                    for ((guid, label) in state.choices) key(guid) {
                        DropdownMenuItem(text = { Text(label) }, onClick = { outrole = guid; picking = false })
                    }
                }
            }
            OutlinedTextField(sni, { sni = it }, label = { Text(stringResource(R.string.aether_lab_masque_sni)) },
                enabled = !state.running, singleLine = true)
            FilterChip(mode == AetherCalibrationMode.FASTEST, { mode = AetherCalibrationMode.FASTEST },
                { Text(stringResource(R.string.social_lab_fastest)) }, enabled = !state.running)
            FilterChip(mode == AetherCalibrationMode.SOCIAL, { mode = AetherCalibrationMode.SOCIAL },
                { Text(stringResource(R.string.social_lab_services)) }, enabled = !state.running)
            FilterChip(state.sharing, { model.setSharing(!state.sharing) },
                { Text(stringResource(R.string.social_lab_share_routes)) }, enabled = state.sharingLoaded)
            state.asn?.let { Text(stringResource(R.string.social_lab_asn, it)) }
            Button(enabled = !state.running, onClick = { model.runTest(outrole, sni, mode) }) {
                Text(stringResource(R.string.social_lab_start))
            }
            if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.checked > 0) Text(stringResource(R.string.social_lab_progress, state.checked, state.passed))
            state.message?.let { Text(stringResource(it)) }
            state.routes.forEach { route ->
                Text(stringResource(R.string.social_lab_route, route.route, route.sni, route.connectionMs))
            }
            TextButton(onClick = { finish() }) { Text(stringResource(android.R.string.cancel)) }
        }
    }
}

internal class SocialLabViewModel(application: Application) : AndroidViewModel(application) {
    data class State(
        val choices: Map<String, String> = emptyMap(),
        val running: Boolean = false,
        val message: Int? = null,
        val asn: Long? = null,
        val routes: List<AetherNetworkMemory.CalibratedRoute> = emptyList(),
        val saved: Boolean = false,
        val checked: Int = 0,
        val passed: Int = 0,
        val sharing: Boolean = false,
        val sharingLoaded: Boolean = false,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    init {
        if (BuildConfig.DEBUG) viewModelScope.launch {
            val (choices, sharing) = withContext(Dispatchers.IO) {
                val choices = MmkvManager.decodeAllServerList().mapNotNull { guid ->
                    val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
                    if (!usable(profile)) return@mapNotNull null
                    guid to profile.remarks
                }.toMap()
                choices to MmkvManager.decodeSettingsBool(AetherNetworkMemory.REPORTING_KEY)
            }
            mutableState.value = mutableState.value.copy(choices = choices, sharing = sharing, sharingLoaded = true)
        }
    }

    fun setSharing(enabled: Boolean) {
        if (!BuildConfig.DEBUG || !state.value.sharingLoaded) return
        mutableState.value = state.value.copy(sharingLoaded = false)
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                MmkvManager.encodeSettings(AetherNetworkMemory.REPORTING_KEY, enabled)
            }
            val current = state.value
            mutableState.value = current.copy(sharing = if (saved) enabled else current.sharing, sharingLoaded = true,
                message = if (saved) current.message else R.string.social_lab_storage_failed)
        }
    }

    fun runTest(guid: String, rawSni: String, mode: AetherCalibrationMode) {
        if (!BuildConfig.DEBUG || state.value.running) return
        val sni = rawSni.trim()
        if (guid !in state.value.choices || !AetherFmt.isMasqueSni(sni)) {
            mutableState.value = state.value.copy(message = R.string.social_lab_invalid)
            return
        }
        mutableState.value = state.value.copy(running = true, message = null, asn = null,
            routes = emptyList(), checked = 0, passed = 0)
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                withContext(Dispatchers.IO) {
                    val network = AetherRouteRefresh.directNetwork(context)
                    if (network == null) {
                        mutableState.value = state.value.copy(message = R.string.social_lab_network_unavailable)
                        return@withContext
                    }
                    val identity = AetherNetworkMemory.identify(context, network)
                    if (identity == null) {
                        mutableState.value = state.value.copy(message = R.string.social_lab_asn_unavailable)
                        return@withContext
                    }
                    val asn = identity.asn
                    mutableState.value = state.value.copy(asn = asn, routes = AetherNetworkMemory.calibration(asn))
                    val exit = MmkvManager.decodeServerConfig(guid)?.takeIf(::usable)
                    if (exit == null) {
                        mutableState.value = state.value.copy(message = R.string.social_lab_invalid)
                        return@withContext
                    }
                    val profile = ProfileItem.create(EConfigType.AETHER).copy(
                        remarks = context.getString(R.string.social_lab_title),
                        aetherProtocol = "masque",
                        aetherTransport = "h2",
                        aetherMasqueSni = sni,
                        aetherFragment = false,
                        aetherEndpointCount = 1,
                        aetherEmbeddedOutrole = exit.copy(finalMask = null),
                    )
                    val results = AetherRouteRefresh.testProfile(context, profile,
                        AetherSpeedSettings(connectTimeoutSeconds = 12, calibrationMode = mode),
                        targetCount = AetherNetworkMemory.CALIBRATION_LIMIT,
                        trigger = "network-calibration",
                        onProbe = { sample ->
                            val current = state.value
                            mutableState.value = current.copy(checked = current.checked + 1,
                                passed = current.passed + if (mode.accepts(sample)) 1 else 0)
                        },
                        expectedNetwork = network,
                    )
                    if (AetherRouteRefresh.directNetwork(context) != network) {
                        mutableState.value = state.value.copy(message = R.string.social_lab_network_changed)
                        return@withContext
                    }
                    val winner = results.firstOrNull()
                    if (winner == null) {
                        mutableState.value = state.value.copy(message = R.string.social_lab_failed)
                        return@withContext
                    }
                    val routes = results.map { result ->
                        AetherNetworkMemory.CalibratedRoute(
                            AetherScanner.encode(result.route), sni, requireNotNull(result.sample.connectionMs),
                        )
                    }
                    check(AetherNetworkMemory.saveCalibration(asn, routes))
                    mutableState.value = state.value.copy(routes = routes)
                    AetherScanner.applyScan(profile, winner.route.copy(candidates = emptyList()))
                    MmkvManager.encodeServerConfig("", profile)
                    mutableState.value = state.value.copy(saved = true, message = R.string.social_lab_saved)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "Calibration failed: ${error.javaClass.simpleName}")
                mutableState.value = state.value.copy(message = R.string.social_lab_storage_failed)
            } finally {
                mutableState.value = state.value.copy(running = false)
            }
        }
    }
    private fun usable(profile: ProfileItem): Boolean =
        AetherExit.takesAsNode(profile) && runCatching { CoreOutboundBuilder.convert(profile) != null }.getOrDefault(false)
}
