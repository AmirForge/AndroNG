package com.v2ray.ang.ui.settings

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootManager
import com.v2ray.ang.ui.base.BaseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SettingsViewModel(application: Application) : BaseViewModel(application) {

    private val _automaticUpload = MutableStateFlow<Boolean?>(null)
    val automaticUpload = _automaticUpload.asStateFlow()
    private val automaticUploadChanges = Mutex()

    internal suspend fun refreshAutomaticUpload() {
        automaticUploadChanges.withLock {
            _automaticUpload.value = withContext(Dispatchers.IO) {
                com.v2ray.ang.core.UploadPolicy.current?.automaticUploadsEnabled()
            }
        }
    }

    internal fun setAutomaticUpload(enabled: Boolean) {
        viewModelScope.launch {
            automaticUploadChanges.withLock {
                val policy = com.v2ray.ang.core.UploadPolicy.current ?: return@withLock
                val result = withContext(Dispatchers.IO) {
                    runCatching { policy.setAutomaticUploads(getApplication<Application>(), enabled) }.getOrDefault(false)
                }
                _automaticUpload.value = withContext(Dispatchers.IO) { policy.automaticUploadsEnabled() }
                if (!result) toastError(R.string.toast_failure)
            }
        }
    }

    private val _systemVpnSettingsAvailable = MutableStateFlow(false)
    val systemVpnSettingsAvailable = _systemVpnSettingsAvailable.asStateFlow()

    /** v2meda: the Aether listen port as the setting holds it, blank for the default. */
    private val _aetherListenPort = MutableStateFlow("")
    val aetherListenPort: StateFlow<String> = _aetherListenPort.asStateFlow()

    private val speedSettingsStore = Mutex()
    private val _endpointSpeedSettings = MutableStateFlow<AetherSpeedSettings?>(null)
    internal val endpointSpeedSettings = _endpointSpeedSettings.asStateFlow()

    init {
        viewModelScope.launch {
            speedSettingsStore.withLock {
                _endpointSpeedSettings.value = withContext(Dispatchers.IO) { AetherSpeedSettings.read() }
            }
        }
        viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) {
                MmkvManager.decodeSettingsString(AppConfig.PREF_AETHER_LISTEN_PORT).orEmpty()
            }
            // A port set in the meantime is newer than the one read.
            _aetherListenPort.compareAndSet("", stored)
        }
    }

    internal fun setEndpointSpeedSetting(field: AetherSpeedSettings.Field, input: String) {
        viewModelScope.launch {
            speedSettingsStore.withLock {
                val current = _endpointSpeedSettings.value ?: return@withLock
                val updated = current.withValue(field, input)
                if (updated == null) {
                    field.minimum?.let { minimum ->
                        toastError(getApplication<Application>().getString(R.string.aether_speed_invalid, minimum))
                    } ?: toastError(R.string.aether_lab_test_invalid)
                    return@withLock
                }
                if (updated == current) return@withLock
                if (withContext(Dispatchers.IO) { updated.write() }) {
                    _endpointSpeedSettings.value = updated
                } else {
                    toastError(R.string.aether_speed_save_failed)
                }
            }
        }
    }

    suspend fun refreshSystemVpnSettingsAvailability() {
        _systemVpnSettingsAvailable.value = withContext(Dispatchers.IO) {
            // Android exposes the VPN page, not a direct link to the Always-on VPN switch.
            Intent(Settings.ACTION_VPN_SETTINGS).resolveActivity(getApplication<Application>().packageManager) != null
        }
    }

    /**
     * Checks for root access and requests it if necessary.
     * Updates [isLoading] during the process.
     */
    fun checkAndRequestRoot(onSuccess: () -> Unit) {
        launchLoading {
            val hasRoot = withContext(Dispatchers.IO) {
                RootManager.refresh()
            }
            if (hasRoot) {
                onSuccess()
            } else {
                toastError(R.string.toast_root_required)
            }
        }
    }

    /**
     * Validates if the given string is a valid observatory duration.
     * Shows error toast if invalid.
     * @return The trimmed value if valid, null otherwise.
     */
    fun validateObservatoryDuration(value: String): String? {
        val duration = value.trim()
        return if (AppConfig.OBSERVATORY_DURATION_PATTERN.matches(duration)) {
            duration
        } else {
            toastError(R.string.toast_invalid_observatory_duration)
            null
        }
    }

    /**
     * v2meda: stores [value] as the Aether listen port when [validateAetherListenPort] takes it, and
     * asks for the restart a changed setting needs, as the settings the screen stores itself do.
     */
    fun setAetherListenPort(value: String) {
        val port = validateAetherListenPort(value) ?: return
        if (port == _aetherListenPort.value) return
        _aetherListenPort.value = port
        viewModelScope.launch(Dispatchers.IO) {
            // The value of now, should a later change have come before this one is written.
            MmkvManager.encodeSettings(AppConfig.PREF_AETHER_LISTEN_PORT, _aetherListenPort.value)
            SettingsChangeManager.notifySettingChanged(AppConfig.PREF_AETHER_LISTEN_PORT)
        }
    }

    /**
     * v2meda: validates [value] as the Aether listen port: a port an app can listen on, which neither
     * it nor the three ports after it, the core's as well, shares with the local proxy.
     * Shows error toast if invalid.
     * @return The trimmed value if valid, null otherwise.
     */
    private fun validateAetherListenPort(value: String): String? {
        val port = value.trim()
        return when (AetherCoreManager.listenPortProblem(port, SettingsManager.getLocalProxyPorts())) {
            null -> port
            AetherCoreManager.ListenPortProblem.NOT_A_PORT -> {
                toastError(R.string.toast_invalid_aether_listen_port)
                null
            }

            AetherCoreManager.ListenPortProblem.LOCAL_PROXY -> {
                toastError(R.string.toast_aether_listen_port_local_proxy)
                null
            }
        }
    }

    /**
     * Validates if the given string is a valid observatory sampling value.
     * Shows error toast if invalid.
     * @return The value if valid, null otherwise.
     */
    fun validateObservatorySampling(value: String): String? {
        val sampling = value.trim().toIntOrNull()?.takeIf { it > 0 }
        return if (sampling != null) {
            sampling.toString()
        } else {
            toastError(R.string.toast_invalid_observatory_sampling)
            null
        }
    }
}
