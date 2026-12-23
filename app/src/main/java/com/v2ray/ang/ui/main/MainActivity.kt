package com.v2ray.ang.ui.main

import com.v2ray.ang.handler.isManagedTlsRestricted
import android.animation.ValueAnimator
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherNetworkMemory
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.core.soar.bridgeProfile
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionInfoParser
import com.v2ray.ang.ui.AboutActivity
import com.v2ray.ang.ui.backup.BackupActivity
import com.v2ray.ang.ui.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.logcat.LogcatActivity
import com.v2ray.ang.ui.perappproxy.PerAppProxyActivity
import com.v2ray.ang.ui.routing.RoutingSettingActivity
import com.v2ray.ang.ui.server.ProfileEditorResult
import com.v2ray.ang.ui.server.ServerAetherActivity
import com.v2ray.ang.ui.server.ServerCustomConfigActivity
import com.v2ray.ang.ui.server.ServerGroupActivity
import com.v2ray.ang.ui.server.ServerHttpActivity
import com.v2ray.ang.ui.server.ServerHysteria2Activity
import com.v2ray.ang.ui.server.ServerMasqueActivity
import com.v2ray.ang.ui.server.ServerProxyChainActivity
import com.v2ray.ang.ui.server.ServerShadowsocksActivity
import com.v2ray.ang.ui.server.ServerSocksActivity
import com.v2ray.ang.ui.server.ServerTrojanActivity
import com.v2ray.ang.ui.server.ServerVlessActivity
import com.v2ray.ang.ui.server.ServerVmessActivity
import com.v2ray.ang.ui.server.ServerWireguardActivity
import com.v2ray.ang.ui.settings.SettingsActivity
import com.v2ray.ang.ui.subscription.SubSettingActivity
import com.v2ray.ang.ui.userasset.UserAssetActivity
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : HelperBaseComponentActivity() {

    companion object {
        private const val EXTRA_AETHER_IMPORT = "com.v2ray.ang.extra.AETHER_IMPORT"

        internal fun aetherImportIntent(context: Context, text: String): Intent =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_AETHER_IMPORT, text)
    }

    private val mainViewModel: MainViewModel by viewModels {
        MainViewModel.Factory(application, MainRepository(application as AngApplication))
    }

    private var connectionRequestGeneration = 0L
    private var allRouteTest: kotlinx.coroutines.Job? = null
    private var dnsBridgeStartJob: kotlinx.coroutines.Job? = null
    private var showLaunchArtwork by mutableStateOf(false)
    private var findingExitRoute by mutableStateOf(false)

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startV2Ray() else mainViewModel.clearAutoSelectStartup()
        }

    private val profileEditorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val action = data.getStringExtra(ProfileEditorResult.EXTRA_ACTION)
                ?: return@registerForActivityResult
            if (action != ProfileEditorResult.ACTION_SAVED &&
                action != ProfileEditorResult.ACTION_DELETED
            ) return@registerForActivityResult
            val restartService = data.getBooleanExtra(
                ProfileEditorResult.EXTRA_RESTART_SERVICE, false
            )
            val selectedProfileSaved = action == ProfileEditorResult.ACTION_SAVED &&
                    data.getStringExtra(ProfileEditorResult.EXTRA_GUID) == mainViewModel.uiState.value.selectedGuid
            mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService || selectedProfileSaved) LauncherManager.restartService(this)
        }

    private val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val restartService = SettingsChangeManager.consumeRestartService()
            val refreshGroups = SettingsChangeManager.consumeSetupGroupTab() ||
                it.data?.getBooleanExtra(SocialLabActivity.PROFILE_SAVED, false) == true
            mainViewModel.refreshUiSettings()
            if (refreshGroups) mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService) LauncherManager.restartService(this)
        }

    // Keep existing launcher registration order stable when restoring a pending Activity result.
    private val preparedAetherVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startPreparedAetherConnection()
            else mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
        }

    private val dnsBridgeVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startDnsBridge()
            else toastError(R.string.soar_permission_denied)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        showLaunchArtwork = savedInstanceState == null &&
            intent.action == Intent.ACTION_MAIN && ValueAnimator.areAnimatorsEnabled()
        setTheme(R.style.AppThemeDayNight_NoActionBar)
        super.onCreate(savedInstanceState)
        mainViewModel.onAction(MainAction.Initialize)
        if (savedInstanceState == null) importSharedAether(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    while (true) {
                        mainViewModel.pollManagedRadarCommands()
                        kotlinx.coroutines.delay(30_000L)
                    }
                }
                withContext(Dispatchers.IO) {
                    AetherNetworkMemory.observe(application).collect { (network, identity) ->
                        mainViewModel.updateDirectNetwork(identity)
                        if (com.v2ray.ang.core.UploadPolicy.current != null && network != null) {
                            MmkvManager.encodeSettings("lab_physical_handle",network.networkHandle)
                            withContext(Dispatchers.Main) { mainViewModel.reloadServerList() }
                        }
                        if (network != null) launch {
                            com.v2ray.ang.core.ManagedExits.refresh(application, network)
                        }
                    }
                }
            }
        }

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_AETHER_IMPORT)) showLaunchArtwork = false
        importSharedAether(intent)
    }

    private fun importSharedAether(intent: Intent) {
        val text = intent.getStringExtra(EXTRA_AETHER_IMPORT) ?: return
        intent.removeExtra(EXTRA_AETHER_IMPORT)
        mainViewModel.onAction(MainAction.StageExternalImport(text))
    }

    override fun onStart() {
        super.onStart()
        // The service can have gone away while the screen was not shown, without a word if its process died.
        if (com.v2ray.ang.core.UploadPolicy.current != null) mainViewModel.reloadServerList()
        mainViewModel.onAction(MainAction.RefreshServiceState)
        mainViewModel.onAction(MainAction.RefreshControlPanel)
    }

    @Composable
    override fun ScreenContent() {
        BackHandler { moveTaskToBack(false) }
        Box(Modifier.fillMaxSize()) {
        MainScreen(
            mainViewModel = mainViewModel,
            startupVisible = showLaunchArtwork,
            findingExitRoute = findingExitRoute,
            onAction = { action ->
                when (action) {
                    MainAction.BuyProCode -> openContact("v2medaCharge_bot")
                    MainAction.ToggleService -> {
                        if (mainViewModel.uiState.value.isDnsConnectionActive) {
                            com.v2ray.ang.helper.MessageHelper.sendSoarCommand(this@MainActivity, "stop")
                        } else if (mainViewModel.uiState.value.dnsBridgeEnabled) {
                            if (!cancelAutoSelect()) requestDnsBridgeStart()
                        } else if (!cancelAutoSelect()) handleFabAction()
                    }
                    MainAction.CancelPreparation -> if (!cancelAutoSelect()) mainViewModel.onAction(action)
                    MainAction.TestCurrentServer -> handleLayoutTestClick()
                    MainAction.ImportQRcode -> importQRcode()
                    MainAction.ImportClipboard -> importClipboard()
                    MainAction.ImportConfigLocal -> importConfigLocal()
                    is MainAction.ImportManually -> importManually(action.type)
                    MainAction.RestartService -> requestServiceStart(restart = true)
                    MainAction.LocateSelectedServer -> mainViewModel.triggerLocateSelectedServer()
                    is MainAction.SelectServer -> setSelectServer(action.guid)
                    is MainAction.StartAutomaticConnection -> startAutomaticConnection(action.guid)
                    is MainAction.ConnectPreparedAether -> requestPreparedAetherConnection(action.guid)
                    is MainAction.EditServer -> editServer(action.guid, action.profile)
                    is MainAction.ShareClipboard -> {
                        if (!shareToClipboard(action.guid)) toastError(R.string.toast_failure)
                    }
                    is MainAction.ShareFullContent -> shareFullContentAsync(action.guid)
                    is MainAction.OpenSubscriptionLink -> openSubscriptionLink(action.url)
                    is MainAction.OpenContact -> openContact(action.username)
                    else -> mainViewModel.onAction(action)
                }
            },
            onNavigate = { route -> navigateTo(route) },
        )
            AnimatedVisibility(visible = showLaunchArtwork, exit = fadeOut(tween(160))) {
                AndromedaLaunchArtwork(window)
                androidx.compose.runtime.LaunchedEffect(mainViewModel) {
                    kotlinx.coroutines.coroutineScope {
                        launch { kotlinx.coroutines.delay(2_000L) }
                        mainViewModel.awaitInitialPage()
                    }
                    showLaunchArtwork = false
                }
            }
        }
    }

    private fun shareToClipboard(guid: String): Boolean =
        AngConfigManager.share2Clipboard(this, guid) == 0

    private fun shareFullContentAsync(guid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = AngConfigManager.shareFullContent2Clipboard(this@MainActivity, guid)
            withContext(Dispatchers.Main) {
                if (result == 0) toastSuccess(R.string.toast_success)
                else toastError(R.string.toast_failure)
            }
        }
    }

    private fun openSubscriptionLink(url: String) {
        // Links come from a remote panel, so only http(s) and tg:// are ever handed to ACTION_VIEW.
        val safeUrl = SubscriptionInfoParser.sanitizeLink(url) ?: return
        Utils.openUri(this, safeUrl)
    }

    private fun openContact(username: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, "tg://resolve?domain=$username".toUri()))
        } catch (_: ActivityNotFoundException) {
            Utils.openUri(this, "https://t.me/$username")
        }
    }

    private fun navigateTo(destination: MainDestination) {
        val intent = when (destination) {
            MainDestination.SocialLab -> Intent(this, SocialLabActivity::class.java)
            MainDestination.UploadLab -> if (BuildConfig.DEBUG) Intent().setClassName(this, "com.v2ray.ang.ui.main.UploadLabActivity") else return
            MainDestination.DecoyLab -> if (BuildConfig.DEBUG) Intent(this, DecoyLabActivity::class.java) else return
            MainDestination.OutroleLab -> Intent(this, OutroleLabActivity::class.java)
            MainDestination.Soar -> Intent(this, com.v2ray.ang.ui.soar.SoarActivity::class.java)
            MainDestination.Subscriptions -> Intent(this, SubSettingActivity::class.java)
            MainDestination.PerAppProxy -> Intent(this, PerAppProxyActivity::class.java)
            MainDestination.Routing -> Intent(this, RoutingSettingActivity::class.java)
            MainDestination.UserAssets -> Intent(this, UserAssetActivity::class.java)
            MainDestination.Settings -> Intent(this, SettingsActivity::class.java)
            MainDestination.Logcat -> Intent(this, LogcatActivity::class.java)
            MainDestination.BackupRestore -> Intent(this, BackupActivity::class.java)
            MainDestination.About -> Intent(this, AboutActivity::class.java)
        }
        settingsActivityLauncher.launch(intent)
    }

    private fun cancelAutoSelect(): Boolean {
        val job = allRouteTest?.takeIf { it.isActive } ?: return false
        val guid = mainViewModel.uiState.value.refreshingAetherGuid
        connectionRequestGeneration++
        allRouteTest = null
        findingExitRoute = false
        job.cancel()
        if (guid != null) mainViewModel.showAutoSelectProgress(guid, false)
        return true
    }

    private fun requestDnsBridgeStart() {
        if (dnsBridgeStartJob?.isActive == true) return
        try {
            val permission = VpnService.prepare(this)
            if (permission == null) startDnsBridge() else dnsBridgeVpnPermission.launch(permission)
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "DNS Bridge permission failed", error)
            toastError(R.string.soar_connection_failed)
        }
    }

    private fun startDnsBridge() {
        val state = mainViewModel.uiState.value
        val engine = state.dnsBridgeEngine ?: return
        if (!state.dnsBridgeEnabled || state.isDnsConnectionActive || state.isCreatingAether ||
            allRouteTest?.isActive == true) return
        if (dnsBridgeStartJob?.isActive == true) return
        val generation = ++connectionRequestGeneration
        dnsBridgeStartJob = lifecycleScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) {
                    com.v2ray.ang.handler.SoarRepository.load().bridgeProfile(engine)
                }
                val current = mainViewModel.uiState.value
                if (generation != connectionRequestGeneration || !current.dnsBridgeEnabled ||
                    current.dnsBridgeEngine != engine || current.isDnsConnectionActive) return@launch
                if (profile == null) {
                    toastError(R.string.soar_select_profile)
                    return@launch
                }
                LauncherManager.startSoar(this@MainActivity, profile.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "DNS Bridge start failed", error)
                toastError(R.string.soar_connection_failed)
            }
        }
    }

    private fun handleFabAction() {
        connectionRequestGeneration++
        if (mainViewModel.uiState.value.isCreatingAether) return
        if (mainViewModel.uiState.value.isRunning) {
            LauncherManager.stopService(this)
            // A service whose process died takes no stop and answers nothing; asking for its state right
            // after lets that silence show the screen as stopped instead of leaving it connected.
            mainViewModel.onAction(MainAction.RefreshServiceState)
        } else {
            requestServiceStart()
        }
    }

    private fun requestPreparedAetherConnection(guid: String) {
        if (mainViewModel.uiState.value.isDnsConnectionActive || !mainViewModel.uiState.value.canStartConnection) {
            mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
            return
        }
        if (!mainViewModel.claimPreparedAetherConnection(guid)) return
        try {
            val permission = if (SettingsManager.isVpnMode()) VpnService.prepare(this) else null
            if (permission == null) startPreparedAetherConnection() else preparedAetherVpnPermission.launch(permission)
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Aether auto-connect permission failed guid=$guid", error)
            mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
            toastError(R.string.toast_services_failure)
        }
    }

    private fun startPreparedAetherConnection() {
        if (mainViewModel.uiState.value.isDnsConnectionActive) {
            mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
            return
        }
        if (!mainViewModel.beginPreparedAetherConnection()) return
        val preparation = mainViewModel.uiState.value.aetherProgress?.startedAt
        try {
            LauncherManager.restartServiceOrStart(this@MainActivity) {
                // The restart acknowledgement can arrive after a different card was selected.
                if (mainViewModel.isPreparedAetherConnectionCurrent() &&
                    mainViewModel.uiState.value.aetherProgress?.startedAt == preparation) {
                    try {
                        startV2Ray()
                    } catch (error: Exception) {
                        LogUtil.e(AppConfig.TAG, "Aether auto-connect start failed guid=${mainViewModel.uiState.value.selectedGuid}", error)
                        mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
                        toastError(R.string.toast_services_failure)
                    }
                }
            }
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Aether auto-connect dispatch failed guid=${mainViewModel.uiState.value.selectedGuid}", error)
            mainViewModel.onAction(MainAction.CancelPreparedAetherConnection)
            toastError(R.string.toast_services_failure)
        }
    }

    private fun requestServiceStart(restart: Boolean = false) {
        if (mainViewModel.uiState.value.isDnsConnectionActive) {
            toastError(R.string.aether_scan_disconnect_vpn)
            return
        }
        if (!mainViewModel.uiState.value.canStartConnection ||
            (!restart && mainViewModel.uiState.value.startingAutoSelectGuid != null)
        ) return
        val guid = mainViewModel.uiState.value.selectedGuid ?: return
        val generation = ++connectionRequestGeneration
        val policy = com.v2ray.ang.core.UploadPolicy.current
        val targetGroup = guid.removePrefix(MmkvManager.SPOOF_POLICY_PREFIX)
        if (guid != targetGroup && policy?.supports(targetGroup) == true) {
            allRouteTest?.cancel()
            allRouteTest = lifecycleScope.launch {
                mainViewModel.showAutoSelectProgress(guid, true)
                val ready = try {
                    withContext(Dispatchers.IO) { policy.prepare(applicationContext, targetGroup) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LogUtil.w(AppConfig.TAG, "Upload policy unavailable: ${failure.javaClass.simpleName}")
                    false
                } finally {
                    if (generation == connectionRequestGeneration) mainViewModel.showAutoSelectProgress(guid, false)
                }
                if (generation != connectionRequestGeneration || mainViewModel.uiState.value.selectedGuid != guid ||
                    isFinishing || isDestroyed) return@launch
                allRouteTest = null
                if (!ready) {
                    toastError(R.string.connection_test_empty_message)
                    return@launch
                }
                if (restart) LauncherManager.restartServiceOrStart(this@MainActivity) {
                    if (generation == connectionRequestGeneration && mainViewModel.uiState.value.selectedGuid == guid) requestNormalServiceStart()
                } else requestNormalServiceStart()
            }
            return
        }
        if (guid.startsWith("_andro_all_preview:")) {
            val members = mainViewModel.allPreviewMembers(guid)
            allRouteTest?.cancel()
            allRouteTest = lifecycleScope.launch {
                mainViewModel.showAutoSelectProgress(guid, true)
                val firstWorking = java.util.concurrent.atomic.AtomicReference<String?>()
                try {
                    kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                        com.v2ray.ang.core.LocalProxyBatchTester(applicationContext).run(members, firstSuccess = true) { event ->
                            if (event is com.v2ray.ang.dto.RealPingEvent.Result && event.delayMillis > 0) {
                                firstWorking.compareAndSet(null, event.guid)
                            }
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "All route test failed", error)
                } finally {
                    if (generation == connectionRequestGeneration) {
                        val winner = firstWorking.get()
                        if (winner != null && mainViewModel.uiState.value.selectedGuid == guid &&
                            !isFinishing && !isDestroyed &&
                            kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive == true
                        ) {
                            mainViewModel.useAutoSelectWinner(guid, winner)
                        }
                        mainViewModel.showAutoSelectProgress(guid, false)
                    }
                }
                if (generation != connectionRequestGeneration ||
                    mainViewModel.uiState.value.selectedGuid != guid || isFinishing || isDestroyed
                ) return@launch
                if (mainViewModel.uiState.value.startingAutoSelectGuid != guid) {
                    toastError(R.string.connection_test_empty_message)
                    return@launch
                }
                allRouteTest = null
                if (restart) LauncherManager.restartServiceOrStart(this@MainActivity) {
                    if (generation == connectionRequestGeneration && mainViewModel.uiState.value.selectedGuid == guid) {
                        requestNormalServiceStart()
                    }
                } else requestNormalServiceStart()
            }
            return
        }
        if (restart) LauncherManager.restartServiceOrStart(this@MainActivity) {
            if (generation == connectionRequestGeneration && mainViewModel.uiState.value.selectedGuid == guid && !isFinishing && !isDestroyed) {
                requestNormalServiceStart()
            }
        } else {
            requestNormalServiceStart()
        }
    }

    private fun requestNormalServiceStart() {
        try {
            val permission = if (SettingsManager.isVpnMode()) VpnService.prepare(this) else null
            if (permission == null) startV2Ray() else requestVpnPermission.launch(permission)
        } catch (error: Exception) {
            mainViewModel.clearAutoSelectStartup()
            LogUtil.e(AppConfig.TAG, "Could not start connection from the main screen", error)
            toastError(R.string.toast_services_failure)
        }
    }

    private fun handleLayoutTestClick() {
        if (mainViewModel.uiState.value.isRunning && !mainViewModel.uiState.value.dnsPingBlocked) {
            mainViewModel.testCurrentServerRealPing()
        }
    }

    private fun startV2Ray() {
        if (mainViewModel.uiState.value.isDnsConnectionActive) return
        if (mainViewModel.uiState.value.selectedGuid.isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        if (Build.VERSION.SDK_INT >= 37) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        val guid = mainViewModel.uiState.value.selectedGuid ?: return
        val profile = com.v2ray.ang.handler.MmkvManager.decodeServerConfig(guid)
        if (mainViewModel.uiState.value.decoyUnsupported && (guid.startsWith(MmkvManager.SPOOF_POLICY_PREFIX) ||
                com.v2ray.ang.core.DecoyCompatibility.isDecoyMode(profile?.dialMode))) {
            toastError(R.string.decoy_compatibility_unsupported)
            return
        }
        if (profile == null || !com.v2ray.ang.core.ManagedExits.configured(profile) ||
            profile.configType != EConfigType.AETHER) {
            LauncherManager.startService(this)
            return
        }
        val generation = connectionRequestGeneration
        allRouteTest?.cancel()
        findingExitRoute = true
        allRouteTest = lifecycleScope.launch {
            val owner = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            try {
                withContext(Dispatchers.IO) {
                    com.v2ray.ang.core.ManagedExits.select(applicationContext, guid, profile)
                }
                if (generation == connectionRequestGeneration && mainViewModel.uiState.value.selectedGuid == guid &&
                    !mainViewModel.uiState.value.isDnsConnectionActive) {
                    LauncherManager.startService(this@MainActivity)
                }
            } finally {
                if (allRouteTest === owner) {
                    findingExitRoute = false
                    allRouteTest = null
                }
            }
        }
    }

    private fun importManually(createConfigType: Int) {
        val intent = when (createConfigType) {
            EConfigType.POLICYGROUP.value -> Intent(this, ServerGroupActivity::class.java)
            EConfigType.PROXYCHAIN.value -> Intent(this, ServerProxyChainActivity::class.java)
            EConfigType.VMESS.value -> Intent(this, ServerVmessActivity::class.java)
            EConfigType.VLESS.value -> Intent(this, ServerVlessActivity::class.java)
            EConfigType.SHADOWSOCKS.value -> Intent(this, ServerShadowsocksActivity::class.java)
            EConfigType.SOCKS.value -> Intent(this, ServerSocksActivity::class.java)
            EConfigType.HTTP.value -> Intent(this, ServerHttpActivity::class.java)
            EConfigType.TROJAN.value -> Intent(this, ServerTrojanActivity::class.java)
            EConfigType.WIREGUARD.value -> Intent(this, ServerWireguardActivity::class.java)
            EConfigType.HYSTERIA2.value -> Intent(this, ServerHysteria2Activity::class.java)
            EConfigType.MASQUE.value -> Intent(this, ServerMasqueActivity::class.java)
            EConfigType.AETHER.value -> Intent(this, ServerAetherActivity::class.java)
            else -> Intent(this, ServerHttpActivity::class.java).apply {
                putExtra("createConfigType", createConfigType)
            }
        }.apply {
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun importQRcode() {
        launchQRCodeScanner { scanResult ->
            if (scanResult != null) {
                mainViewModel.onAction(MainAction.ImportBatchConfig(scanResult))
            }
        }
    }

    private fun importClipboard() {
        try {
            val text = Utils.getClipboard(this)
            mainViewModel.onAction(MainAction.ImportBatchConfig(text))
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from clipboard", e)
        }
    }

    private fun importConfigLocal() {
        launchFileChooser { uri ->
            if (uri == null) return@launchFileChooser
            try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    mainViewModel.onAction(MainAction.ImportBatchConfig(reader.readText()))
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
            }
        }
    }

    private fun editServer(guid: String, profile: ProfileItem) {
        if (profile.isManagedTlsRestricted() || MmkvManager.decodeServerConfig(guid)?.isManagedTlsRestricted() == true) return
        val activityClass = when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND -> ServerCustomConfigActivity::class.java
            EConfigType.POLICYGROUP -> ServerGroupActivity::class.java
            EConfigType.PROXYCHAIN -> ServerProxyChainActivity::class.java
            EConfigType.VMESS -> ServerVmessActivity::class.java
            EConfigType.VLESS -> ServerVlessActivity::class.java
            EConfigType.SHADOWSOCKS -> ServerShadowsocksActivity::class.java
            EConfigType.SOCKS -> ServerSocksActivity::class.java
            EConfigType.HTTP -> ServerHttpActivity::class.java
            EConfigType.TROJAN -> ServerTrojanActivity::class.java
            EConfigType.WIREGUARD -> ServerWireguardActivity::class.java
            EConfigType.HYSTERIA2 -> ServerHysteria2Activity::class.java
            EConfigType.MASQUE -> ServerMasqueActivity::class.java
            EConfigType.AETHER -> ServerAetherActivity::class.java
            else -> ServerHttpActivity::class.java
        }
        val intent = Intent(this, activityClass).apply {
            putExtra("guid", guid)
            putExtra("isRunning", mainViewModel.uiState.value.isRunning)
            putExtra("createConfigType", profile.configType.value)
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun startAutomaticConnection(guid: String) {
        val state = mainViewModel.uiState.value
        if (state.isDnsConnectionActive || !state.canStartConnection || state.startingAutoSelectGuid != null) return
        cancelAutoSelect()
        mainViewModel.updateSelectedGuid(guid)
        requestServiceStart(restart = state.isRunning)
    }

    private fun setSelectServer(guid: String) {
        val selected = mainViewModel.uiState.value.selectedGuid
        if (guid != selected) {
            if (findingExitRoute) cancelAutoSelect()
            connectionRequestGeneration++
            val running = mainViewModel.uiState.value.isRunning
            mainViewModel.updateSelectedGuid(guid)
            if (running) requestServiceStart(restart = true)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

