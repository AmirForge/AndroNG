package com.v2ray.ang.ui.server

import android.app.Application
import android.util.Log
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.AetherExitNode
import com.v2ray.ang.core.AetherIdentity
import com.v2ray.ang.core.AetherIdentityManager
import com.v2ray.ang.core.AetherRegistrationMode
import com.v2ray.ang.core.AetherIdentityStatus
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.AetherSpeedResult
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.core.ExitNodeOutbound
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.ui.compose.AetherSpeedDebugAccess
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

sealed interface AetherScanState {
    data object Idle : AetherScanState
    data object Scanning : AetherScanState
    data class Found(val result: AetherScanResult) : AetherScanState
    data object NotFound : AetherScanState
    data object VpnConnected : AetherScanState
    data object UnsupportedProfile : AetherScanState
}

/** What a check of the WARP keys a profile needs ends with, for the screen to act on once. */
sealed interface AetherKeysCheck {
    /**
     * Every key [profile], the profile checked, needs is there: the save goes on, while the screen holds [profile] still;
     * one edited while the check ran is checked in its turn.
     */
    data class SaveReady(val profile: ProfileItem) : AetherKeysCheck

    /**
     * A key [profile] needs, or its scan when [scan], is missing: the screen asks whether to get it first. Going on
     * without it holds for [profile] alone; one edited since is checked in its turn.
     */
    data class Missing(val scan: Boolean, val profile: ProfileItem) : AetherKeysCheck

    /** The profile cannot be saved, for [message], whose arguments are [args]: the screen tells it. */
    data class Refused(@StringRes val message: Int, val args: List<String>) : AetherKeysCheck
}

/**
 * v2meda: whether the screen, holding [current], holds still [checked], the profile a check of its keys was made on, as a
 * save would store them on [listenPort], the Aether listen port the screen holds, normalized, see [AetherFmt.normalize]:
 * a field the screen fills back in with its default when its activity is recreated, as a cleared ECH resolver, is no
 * edit, nor is the time a new profile was added, which the screen sets anew then.
 */
internal fun holdsChecked(current: ProfileItem, checked: ProfileItem, listenPort: Int): Boolean =
    savedAs(current, listenPort) == savedAs(checked.copy(addedTime = current.addedTime), listenPort)

/** [profile] as a save stores it on [listenPort], normalized on a copy, see [AetherFmt.normalize]. */
private fun savedAs(profile: ProfileItem, listenPort: Int): ProfileItem =
    profile.copy().also { AetherFmt.normalize(it, listenPort = listenPort) }

sealed interface AetherLogText {
    data class Raw(val value: String) : AetherLogText
    data class Resource(@StringRes val id: Int, val args: List<String> = emptyList()) : AetherLogText
}

data class AetherLogEntry(
    val id: Long,
    val priority: Int,
    val text: AetherLogText,
)

internal data class AetherManualSpeedTest(
    val visible: Boolean = false,
    val settings: AetherSpeedSettings = AetherSpeedSettings(),
    val running: Boolean = false,
    val profile: ProfileItem? = null,
    val results: List<AetherSpeedResult> = emptyList(),
    val registrationMode: AetherRegistrationMode? = null,
    val registrationMissing: Boolean = false,
)

class ServerAetherViewModel(
    application: Application,
    private val source: AetherEditorSource,
    private val prepareScanNetwork: suspend () -> Boolean = { true },
) : BaseViewModel(application) {

    internal data class ManagedExitState(
        val nodes: List<com.v2ray.ang.core.ManagedExits.Node>? = null,
        val selected: String? = null,
        val active: String? = null,
    )

    private val _managedExitState = MutableStateFlow(ManagedExitState())
    internal val managedExitState = _managedExitState.asStateFlow()

    internal suspend fun refreshManagedExit(guid: String, profile: ProfileItem?) {
        _managedExitState.value = withContext(Dispatchers.IO) {
            val exits = com.v2ray.ang.core.ManagedExits
            if (profile == null) ManagedExitState() else ManagedExitState(
                nodes = if (exits.configured(profile)) exits.cachedNodes() else null,
                selected = exits.pinnedNode(guid),
                active = exits.activeNode(guid),
            )
        }
    }

    internal fun chooseManagedExit(guid: String, node: String?) {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                com.v2ray.ang.core.ManagedExits.pin(guid, node)
            }
            if (saved) {
                _managedExitState.update { it.copy(selected = node) }
                toast(R.string.debug_exit_reconnect)
            } else toastError(R.string.debug_exit_unavailable)
        }
    }

    private val _isCoreAvailable = MutableStateFlow(true)
    val isCoreAvailable: StateFlow<Boolean> = _isCoreAvailable.asStateFlow()

    internal data class ManagedMasqueSni(
        val revision: String?,
        val panel: String?,
        val automaticWinner: String?,
        val hasCandidates: Boolean,
    )

    internal data class UserMasqueSniScan(val value: String, val revision: String?, val route: AetherScanResult?)

    private val _managedMasqueSni = MutableStateFlow<ManagedMasqueSni?>(null)
    internal val managedMasqueSni = _managedMasqueSni.asStateFlow()
    private val _masqueSniScanning = MutableStateFlow(false)
    internal val masqueSniScanning = _masqueSniScanning.asStateFlow()
    private val _masqueSniResult = MutableStateFlow<UserMasqueSniScan?>(null)
    internal val masqueSniResult = _masqueSniResult.asStateFlow()
    private val _passingMasqueSni = MutableStateFlow<List<Pair<String, Long>>>(emptyList())
    internal val passingMasqueSni = _passingMasqueSni.asStateFlow()

    internal suspend fun syncManagedMasqueSni(profile: ProfileItem) {
        if (!profile.aetherCommand.isNullOrBlank() || !AetherProtocol.fromString(profile.aetherProtocol).overMasque) return
        try {
            withContext(Dispatchers.IO) {
                source.syncConnectionPolicy(profile.subscriptionId.orEmpty())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Aether: could not refresh the editor's connection policy", HttpUtil.privateDownloadError(error))
        }
    }

    internal suspend fun refreshManagedMasqueSni(profile: ProfileItem?) {
        _managedMasqueSni.value = withContext(Dispatchers.IO) {
            val stored = profile ?: return@withContext null
            val policy = ManagedConnectionPolicy.read(stored.subscriptionId)
            val profileNames = ManagedConnectionPolicy.parseMasqueSniList(stored.aetherMasqueSni.orEmpty())
            if (profileNames.size > 1) {
                val winner = stored.aetherTestedMasqueSni?.takeIf { it in profileNames }
                return@withContext ManagedMasqueSni(policy?.panelMasqueSniRevision, profileNames.joinToString(","), winner, true)
            }
            if (policy == null) {
                return@withContext ManagedConnectionPolicy.unmanagedWinningMasqueSni(stored)
                    ?.let { ManagedMasqueSni(null, null, it, false) }
            }
            ManagedMasqueSni(policy.panelMasqueSniRevision, policy.panelMasqueSni, policy.winningMasqueSni(stored),
                policy.masqueSniCandidates(stored).isNotEmpty())
        }
    }

    internal fun withManagedMasqueSni(profile: ProfileItem): ProfileItem {
        if (!profile.aetherCommand.isNullOrBlank() || !AetherProtocol.fromString(profile.aetherProtocol).overMasque) return profile
        val policy = _managedMasqueSni.value
        val name = ManagedConnectionPolicy.userMasqueSniAt(profile, policy?.revision)
            ?: profile.aetherMasqueSni?.takeIf { ManagedConnectionPolicy.parseMasqueSniList(it).size > 1 }
            ?: policy?.automaticWinner ?: policy?.panel
            ?: AppConfig.AETHER_MASQUE_SNI.takeIf { policy?.revision != null }
        return name?.let { profile.copy(aetherMasqueSni = it) } ?: profile
    }

    internal fun scanMasqueSni(profile: ProfileItem, customNames: List<String>? = null) {
        if (isBusy || _masqueSniScanning.value) return
        _masqueSniScanning.value = true
        _passingMasqueSni.value = emptyList()
        viewModelScope.launch {
            try {
                if (customNames == null) syncManagedMasqueSni(profile)
                val winner = withContext(Dispatchers.IO) {
                    val policy = ManagedConnectionPolicy.read(profile.subscriptionId)
                    val profileNames = ManagedConnectionPolicy.parseMasqueSniList(profile.aetherMasqueSni.orEmpty())
                    val names = customNames ?: profileNames.takeIf { it.size > 1 }
                        ?: policy?.masqueSniCandidates(profile).orEmpty()
                    if (names.isEmpty()) return@withContext null
                    val effective = ManagedConnectionPolicy.effectiveProfile(profile)
                    val (result, passing) = source.scanMasqueSni(effective, names) ?: return@withContext null
                    val winner = result.masqueSni
                    val latest = ManagedConnectionPolicy.read(profile.subscriptionId)
                    if (latest?.panelMasqueSniRevision != policy?.panelMasqueSniRevision ||
                        winner != null && winner !in (customNames ?: profileNames.takeIf { it.size > 1 } ?: latest?.masqueSniCandidates(profile).orEmpty())
                    ) return@withContext null
                    val route = result.takeIf {
                        com.v2ray.ang.core.AetherRouteHistory.candidateOf(AetherCore.of(effective).arguments) == null
                    }
                    winner?.let { UserMasqueSniScan(it, policy?.panelMasqueSniRevision, route) } to passing
                }
                if (winner == null) toastError(R.string.aether_sni_scan_failed) else {
                    _passingMasqueSni.value = winner.second
                    _masqueSniResult.value = winner.first
                    if (winner.first == null) toastError(R.string.aether_sni_scan_failed)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Aether: editor SNI scan failed", HttpUtil.privateDownloadError(error))
                toastError(R.string.aether_sni_scan_failed)
            } finally {
                _masqueSniScanning.value = false
            }
        }
    }

    internal fun onMasqueSniResultHandled() {
        _masqueSniResult.value = null
    }

    internal fun clearMasqueSniResults() {
        _passingMasqueSni.value = emptyList()
        onMasqueSniResultHandled()
    }

    /** The Aether listen port the command of a profile is built on; the default until it is read from the settings. */
    private val _listenPort = MutableStateFlow(AppConfig.PORT_AETHER_SOCKS.toInt())
    val listenPort: StateFlow<Int> = _listenPort.asStateFlow()

    /**
     * The loopback ports the core of a profile cannot listen on, see [AetherEditorSource.takenPorts]; none until they are
     * read from the settings, in which case a session's start still refuses a port that is taken.
     */
    private val _takenPorts = MutableStateFlow<Set<Int>>(emptySet())
    val takenPorts: StateFlow<Set<Int>> = _takenPorts.asStateFlow()

    private val _scanState = MutableStateFlow<AetherScanState>(AetherScanState.Idle)
    val scanState: StateFlow<AetherScanState> = _scanState.asStateFlow()
    private val _scanEndpoints = MutableStateFlow<List<String>>(emptyList())
    val scanEndpoints: StateFlow<List<String>> = _scanEndpoints.asStateFlow()

    /** The daemon's live Aether session, if any; a scan must not open a second tunnel on its key. */
    private val _session = MutableStateFlow<AetherSession?>(null)
    val session: StateFlow<AetherSession?> = _session.asStateFlow()

    private val _log = MutableStateFlow<List<AetherLogEntry>>(emptyList())
    val log: StateFlow<List<AetherLogEntry>> = _log.asStateFlow()

    private val _keysCheck = MutableStateFlow<AetherKeysCheck?>(null)
    val keysCheck: StateFlow<AetherKeysCheck?> = _keysCheck.asStateFlow()

    /** The profiles the core can dial out through in place of freedom; null until they are read. */
    private val _exitNodes = MutableStateFlow<List<AetherExitNode>?>(null)
    val exitNodes: StateFlow<List<AetherExitNode>?> = _exitNodes.asStateFlow()

    private val nextLogId = AtomicLong()
    private var scanJob: Job? = null
    private var speedTestJob: Job? = null
    private var logTapCount = 0
    private var lastLogTap = 0L
    private val _speedTest = MutableStateFlow(AetherManualSpeedTest())
    internal val speedTest = _speedTest.asStateFlow()

    /** The check of the keys of a profile the screen asked for last, see [checkKeysBeforeSave]. */
    private var keysCheckJob: Job? = null
    private var reportedIdentity: AetherIdentityStatus? = null

    private val isBusy: Boolean
        get() = _scanState.value == AetherScanState.Scanning || _speedTest.value.running || _masqueSniScanning.value

    init {
        viewModelScope.launch { _isCoreAvailable.value = source.isCoreAvailable() }
        viewModelScope.launch { _listenPort.value = source.listenPort() }
        viewModelScope.launch { _takenPorts.value = source.takenPorts() }
        viewModelScope.launch { _exitNodes.value = source.exitNodes() }
        refreshSession()
    }

    fun refreshSession() {
        viewModelScope.launch { _session.value = source.activeSession() }
    }

    internal fun onSpeedLogTap() {
        if (_speedTest.value.visible) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogTap > 1_500L) logTapCount = 0
        lastLogTap = now
        if (++logTapCount == 7) {
            AetherSpeedDebugAccess.unlock()
            _speedTest.update { it.copy(visible = true) }
        }
    }

    internal fun setSpeedTestSetting(field: AetherSpeedSettings.Field, input: String) {
        val state = _speedTest.value
        if (state.running) return
        val settings = state.settings.withValue(field, input) ?: run {
            field.minimum?.let { minimum ->
                toastError(getApplication<Application>().getString(R.string.aether_speed_invalid, minimum))
            } ?: toastError(R.string.aether_lab_test_invalid)
            return
        }
        _speedTest.value = state.copy(settings = settings)
    }

    internal fun setSpeedTestRegistration(mode: AetherRegistrationMode?) {
        _speedTest.update { state ->
            if (state.running || state.registrationMode == mode) state
            else state.copy(registrationMode = mode, profile = null, results = emptyList(), registrationMissing = false)
        }
    }

    internal fun runSpeedTest(profile: ProfileItem) {
        val state = _speedTest.value
        if (!state.visible || isBusy) return
        val testProfile = withManagedMasqueSni(profile)
        val settings = state.settings.copy(
            downloadConnections = (profile.aetherDownloadConnections ?: AppConfig.DEFAULT_AETHER_DOWNLOAD_TEST_CONNECTIONS).coerceIn(1, 8)
                .takeIf {
                    AetherProtocol.fromString(testProfile.aetherProtocol).overMasque &&
                        AetherTransport.fromString(testProfile.aetherTransport) == AetherTransport.HTTP2
                },
        )
        _speedTest.value = state.copy(running = true, profile = null, results = emptyList(), registrationMissing = false)
        speedTestJob = viewModelScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val registration = state.registrationMode
                    if (registration == null) {
                        AetherRouteRefresh.testProfile(context, testProfile, settings, allowScanFallback = true)
                    } else AetherRouteRefresh.testRegisteredProfile(context, testProfile, settings, registration)
                }
                _speedTest.update { it.copy(profile = profile, results = results.orEmpty(), registrationMissing = results == null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "Aether: manual endpoint speed test failed", HttpUtil.privateDownloadError(e))
                _speedTest.update { it.copy(profile = profile) }
            } finally {
                _speedTest.update { it.copy(running = false) }
            }
        }
    }

    internal fun cancelSpeedTest() {
        speedTestJob?.cancel()
    }

    /**
     * Scans for an endpoint of [profile]. Unless [anyway], a scan whose protocol lacks a WARP key does not start, and
     * [keysCheck] asks first whether to get the key; the core would register it on its own.
     */
    fun scan(profile: ProfileItem, anyway: Boolean = false) {
        if (isBusy) return
        _scanState.value = AetherScanState.Scanning
        _scanEndpoints.value = emptyList()
        scanJob = viewModelScope.launch {
            try {
                if (AetherFmt.usesRemovedCarrier(profile)) {
                    _scanState.value = AetherScanState.UnsupportedProfile
                    return@launch
                }
                if (!prepareScanNetwork()) {
                    _scanState.value = AetherScanState.VpnConnected
                    return@launch
                }
                // Checked at the tap: a second tunnel on the key of a live session would disturb it.
                val session = source.activeSession()
                _session.value = session
                if (session?.disturbedByScanOf(AetherProtocol.fromString(profile.aetherProtocol)) == true) {
                    _scanState.value = AetherScanState.Idle
                    append(Log.WARN, AetherLogText.Resource(R.string.aether_scan_blocked))
                    return@launch
                }
                // The profile chosen as the exit-node may be renamed or gone since the screen opened, or share its name with
                // another by now; the scan would reach WARP without it.
                val node = profile.aetherExitNode?.trim().orEmpty()
                if (node.isNotEmpty()) {
                    (source.findExitNode(node) as? ExitNodeOutbound.Problem)?.let { problem ->
                        _scanState.value = AetherScanState.Idle
                        append(Log.ERROR, AetherLogText.Resource(problem.message, listOf(node)))
                        return@launch
                    }
                }
                if (!anyway) {
                    val needed = AetherIdentityManager.filesNeededBy(AetherCoreManager.buildArguments(profile, 0, scan = true))
                    if (source.missingKeys(needed).isNotEmpty()) {
                        _scanState.value = AetherScanState.Idle
                        _keysCheck.value = AetherKeysCheck.Missing(scan = true, profile = profile)
                        return@launch
                    }
                }
                append(Log.INFO, AetherLogText.Resource(R.string.aether_log_scan_started))
                val result = source.scanMany(withManagedMasqueSni(profile), ::appendOutput) { _scanEndpoints.value = it.toList() }
                result?.let { _scanEndpoints.value = it.candidates.ifEmpty { listOf(com.v2ray.ang.core.AetherScanner.encode(it)) } }
                _scanState.value = result?.let(AetherScanState::Found) ?: AetherScanState.NotFound
                append(if (result == null) Log.WARN else Log.INFO, scanOutcome(result))
                reportIdentity(source.identityStatus(AetherProtocol.fromString(profile.aetherProtocol)), onlyChanges = true)
            } finally {
                // A cancelled scan stops being one here, once its core and whatever that started have ended.
                if (_scanState.value == AetherScanState.Scanning) _scanState.value = AetherScanState.Idle
            }
        }
    }

    /** Stops the scan, which shows as running until its core, with whatever that started, has ended. */
    fun cancelScan() {
        val job = scanJob ?: return
        if (_scanState.value != AetherScanState.Scanning || job.isCancelled) return
        append(Log.WARN, AetherLogText.Resource(R.string.aether_log_scan_cancelled))
        job.cancel()
    }

    fun onScanHandled() {
        if (_scanState.value != AetherScanState.Scanning) {
            _scanState.value = AetherScanState.Idle
        }
    }

    /**
     * Looks whether the WARP keys [profile] needs are there before it is saved: [keysCheck] then says
     * [AetherKeysCheck.SaveReady], or [AetherKeysCheck.Missing] for the screen to ask first. A profile that
     * runs Psiphon or Tor alone needs none. The profile it names as its exit-node is looked up first, as the
     * session will: one no profile, or several, have the name of by now, or one that gives no outbound, is
     * [AetherKeysCheck.Refused]. v2meda: the outcome carries [held], the profile as the screen held it when it asked,
     * which [profile] is normalized from, so that the screen can tell whether it holds that one still.
     */
    fun checkKeysBeforeSave(profile: ProfileItem, held: ProfileItem = profile) {
        // v2meda: a check a later one replaces, or one the screen has moved on from, would act on what it holds no more.
        keysCheckJob?.cancel()
        keysCheckJob = viewModelScope.launch {
            val node = profile.aetherExitNode?.trim().orEmpty()
            if (node.isNotEmpty()) {
                (source.findExitNode(node) as? ExitNodeOutbound.Problem)?.let { problem ->
                    _keysCheck.value = AetherKeysCheck.Refused(problem.message, listOf(node))
                    return@launch
                }
            }
            val outrole = profile.aetherOutrole?.trim().orEmpty()
            if (outrole.isNotEmpty()) {
                (source.findOutrole(outrole) as? ExitNodeOutbound.Problem)?.let { problem ->
                    _keysCheck.value = AetherKeysCheck.Refused(problem.message, listOf(outrole))
                    return@launch
                }
            }
            val needed = AetherIdentityManager.filesNeededBy(AetherCore.of(profile, _listenPort.value).arguments)
            _keysCheck.value = if (source.missingKeys(needed).isEmpty()) {
                AetherKeysCheck.SaveReady(held)
            } else {
                AetherKeysCheck.Missing(scan = false, profile = held)
            }
        }
    }

    fun onKeysCheckHandled() {
        keysCheckJob?.cancel()
        _keysCheck.value = null
    }

    fun showIdentity(protocol: AetherProtocol) {
        viewModelScope.launch { reportIdentity(source.identityStatus(protocol), onlyChanges = true) }
    }

    private fun reportIdentity(status: AetherIdentityStatus, onlyChanges: Boolean) {
        if (onlyChanges && status == reportedIdentity) return
        reportedIdentity = status
        identityLines(status).forEach { append(Log.INFO, it) }
    }

    private fun appendOutput(line: String) {
        val message = AetherCoreManager.outputMessage(line)
        if (message.isNotEmpty()) {
            append(AetherCoreManager.outputPriority(line.trim()), AetherLogText.Raw(message))
        }
    }

    private fun append(priority: Int, text: AetherLogText) {
        val entry = AetherLogEntry(nextLogId.incrementAndGet(), priority, text)
        _log.update { (it + entry).takeLast(LOG_CAPACITY) }
    }

    companion object {
        internal const val LOG_CAPACITY = 500
        private const val DEVICE_ID_LENGTH = 8

        internal fun scanOutcome(result: AetherScanResult?): AetherLogText.Resource {
            val innerHop = result?.innerHop
            return when {
                result == null -> AetherLogText.Resource(R.string.aether_scan_failed)
                innerHop != null -> AetherLogText.Resource(
                    R.string.aether_log_scan_found_hops,
                    listOf(result.endpoint.toString(), innerHop.toString())
                )

                else -> AetherLogText.Resource(R.string.aether_log_scan_found, listOf(result.endpoint.toString()))
            }
        }

        internal fun identityLines(status: AetherIdentityStatus): List<AetherLogText.Resource> = when (status.protocol) {
            AetherProtocol.MASQUE -> listOf(
                keyLine(status.primary, R.string.aether_log_masque_key_ready, R.string.aether_log_masque_key_missing)
            )

            AetherProtocol.WIREGUARD -> listOf(
                keyLine(status.primary, R.string.aether_log_wireguard_key_ready, R.string.aether_log_wireguard_key_missing)
            )

            AetherProtocol.GOOL, AetherProtocol.MIM, AetherProtocol.WG_OVER_MASQUE -> listOf(
                keyLine(status.primary, R.string.aether_log_outer_key_ready, R.string.aether_log_outer_key_missing),
                keyLine(status.secondary, R.string.aether_log_inner_key_ready, R.string.aether_log_inner_key_missing),
            )
        }

        /** The log line of a key: [ready] with its device and addresses, or [missing] when there is none. */
        internal fun keyLine(identity: AetherIdentity?, @StringRes ready: Int, @StringRes missing: Int): AetherLogText.Resource =
            if (identity == null) {
                AetherLogText.Resource(missing)
            } else {
                AetherLogText.Resource(ready, listOf(shortDeviceId(identity.deviceId), identity.ipv4, identity.ipv6))
            }

        private fun shortDeviceId(deviceId: String): String =
            if (deviceId.length > DEVICE_ID_LENGTH) deviceId.take(DEVICE_ID_LENGTH) + "…" else deviceId
    }
}
