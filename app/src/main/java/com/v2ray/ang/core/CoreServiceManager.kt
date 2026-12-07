package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.AetherRouteDiagnostics
import com.v2ray.ang.dto.AetherRouteDiagnostics.Outcome
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.ControlPanelRepository
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.ProSubscriptionStore
import com.v2ray.ang.handler.proGroupNumber
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.OfflineIpCountry
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.CoreVpnService
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.util.concurrent.atomic.AtomicLong
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
import java.io.File

object CoreServiceManager {

    private const val AETHER_WARM_UP_MS = 30_000L
    private const val QUICK_CONNECTION_TEST_TIMEOUT_MS = 2_500
    private const val AETHER_CONNECTION_TEST_TIMEOUT_MS = 9_000
    private const val EXIT_IP_TEST_TIMEOUT_MS = 3_000

    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var currentProfileGuid: String? = null
    @Volatile private var currentCoreContent: String? = null

    /** The Aether core the running configuration depends on, null when it has no Aether outbound. */
    @Volatile private var currentAether: AetherCore? = null
    @Volatile private var configuredAether: AetherCore? = null
    @Volatile private var currentAetherKeys: File? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null

    /** Written on the main thread and read by the reload thread, which tells a stop by it. */
    @Volatile
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Owns the Aether warm-up wait; cancelled on every start and stop so a stale wait cannot report. */
    private val aetherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var aetherWarmUpJob: Job? = null
    private var aetherHealthJob: Job? = null
    private var aetherRefreshJob: Job? = null
    private data class ImmediateRouteRefresh(val deadlineMs: Long, val cardGuid: String?)
    private val immediateRouteRefresh = java.util.concurrent.atomic.AtomicReference<ImmediateRouteRefresh?>()
    private var aetherIdentityJob: Job? = null
    @Volatile private var routeLearningNetwork: Network? = null
    @Volatile private var routeDiagnostics: AetherRouteDiagnostics? = null
    private var subscriptionRecoveryJob: Job? = null
    private var routeSwitchGeneration: Long? = null
    private var routeSwitchPreviousEndpoint: AetherScanResult? = null
    private val aetherGeneration = AtomicLong(0L)
    private val smartRecoveryBudget = SmartRecoveryBudget()

    /** Set once an Aether exit has stopped the service, so a second report of the same exit is a no-op. */
    @Volatile
    private var aetherExitHandled = false

    @Volatile
    private var isReloading = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    /**
     * Whether the service is up; see [ReloadOutcome.serviceRuns]. [isRunning] is Xray alone, which a
     * reload has stopped for a moment. What answers a state query, or decides between a start and a
     * stop, goes by this one.
     */
    fun isServiceRunning() = ReloadOutcome.serviceRuns(
        coreRunning = isRunning(),
        reloading = isReloading,
        stoppedMeanwhile = networkMonitor == null,
    )

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(vpnInterface: ParcelFileDescriptor?): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        try {
            smartRecoveryBudget.reset()
            doStartCoreLoop(service, vpnInterface)
            return true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, userFacingReason(e))
            NotificationManager.cancelNotification()
            return false
        }
    }

    /**
     * A start or reload failure whose message is a localized resource string, meant for the main
     * screen. Every other failure reaches the UI without a reason: its message is technical and
     * belongs in the log, and the UI shows only resource text.
     */
    private class StartFailure(message: String) : RuntimeException(message)

    private fun userFacingReason(e: Exception): String = if (e is StartFailure) e.message.orEmpty() else ""

    @Throws(Exception::class)
    private fun doStartCoreLoop(service: Service, vpnInterface: ParcelFileDescriptor?) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())

        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface)
        startNetworkMonitor(service)
    }

    /**
     * Builds the configuration and starts Xray and the Aether core on it. A reload passes [goesOn], which says
     * whether it still goes on; it is asked once the configuration is built and again once the ports of its
     * Aether session were checked, the two steps that can take seconds.
     *
     * @return false when [goesOn] said no; nothing of this attempt was started then.
     */
    @Throws(Exception::class)
    private fun launchCore(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        isReload: Boolean = false,
        goesOn: () -> Boolean = { true },
    ): Boolean {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid)?.let(ManagedConnectionPolicy::effectiveProfile)
            ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        if (!result.status) {
            if (result.localizedError) throw StartFailure(result.errorMessage)
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }
        // The build can take seconds, resolving server names: a stop, or a stop and a new start, that came
        // meanwhile owns the cores, which a reload must leave alone from here on.
        if (!goesOn()) return false

        cancelAetherWarmUp()
        // Starting a configuration ends the config tests, whatever the configuration: that is what a start
        // means to the user, and the tests spawn Aether cores of their own, which a session's core must not
        // come up beside, on the same key or with Psiphon on the same datastore. The same goes for the test
        // phase of subscription updates, whose downloads go on. A reload keeps the session's place and
        // leaves the tests alone.
        if (!isReload) {
            MessageHelper.sendMsg2TestService(service, TestServiceMessage(key = AppConfig.MSG_MEASURE_CONFIG_CANCEL))
            MessageHelper.sendMsg2SubscriptionService(
                service,
                SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_CANCEL_TEST, forcedUpdate = false)
            )
        }
        // One core serves every Aether outbound of the configuration: the selected profile itself, a hop
        // of its chain, a routing target, a policy-group member, or the SOCKS outbounds of a custom
        // configuration that asks for it with aetherCommand. It listens on the port its arguments name.
        val configured = result.aetherCore
        val retained = if (isReload && guid == currentProfileGuid) {
            ReloadOutcome.retainAetherRoute(configured, configuredAether, currentAether, currentAetherKeys)
        } else null
        val aether = retained?.core ?: configured
        if (aether != null) {
            if (!AetherCoreManager.isSupported(service)) {
                throw StartFailure(service.getString(R.string.aether_unsupported_abi))
            }
            // A command the core could not run as told, or a port Xray would take first: see refusalOf, which
            // checks them in the editor's order.
            AetherCoreManager.refusalOf(aether, result.content)?.let { refusal ->
                refuseAether(service, guid, isReload, refusal.reason) { service.getString(refusal.message, refusal.argument) }
            }
        }
        // A reload still has the previous session's core; it ends before Xray starts again. The new core,
        // if any, starts once Xray listens, see launchNativeCore.
        AetherCoreManager.stop()
        if (aether != null) {
            checkAetherPorts(service, guid, aether, result.content, isReload)
            // The check can take seconds. A reload starts Xray again only while the monitor that asked for it is
            // still the service's (the handover rule of NetworkMonitor): a stop that came meanwhile owns what follows.
            if (!goesOn()) return false
        }

        try {
            launchNativeCore(service, guid, config, configured, retained, result.content, vpnInterface, isReload)
        } catch (e: Exception) {
            // Setup failed after this attempt spawned the Aether process; release it with the rest.
            AetherCoreManager.stop()
            throw e
        }
        return true
    }

    /**
     * Refuses the session, for [reason] in the log and with [message] on the main screen. A reload still has the
     * previous session's core, which without Xray serves nothing; it ends too.
     */
    private fun refuseAether(service: Service, guid: String, isReload: Boolean, reason: String, message: () -> String): Nothing {
        LogUtil.w(
            AppConfig.TAG,
            "StartCore-Manager: ${service.javaClass.simpleName} ${if (isReload) "reload" else "start"} refused, $reason, guid=$guid"
        )
        AetherCoreManager.stop()
        throw StartFailure(message())
    }

    /**
     * Refuses the session when something else holds a loopback port it takes; see
     * AetherCoreManager.checkSessionPorts. Nothing of the session runs yet, and a reload has stopped Xray
     * and the previous core already, so a refusal leaves nothing running.
     */
    @Throws(Exception::class)
    private fun checkAetherPorts(service: Service, guid: String, aether: AetherCore, content: String, isReload: Boolean) {
        val attempt = "${service.javaClass.simpleName} ${if (isReload) "reload" else "start"}"
        val ports = AetherCoreManager.sessionPorts(aether, content)
        // Leak prevention: Xray's Aether outbounds dial the core's port as soon as Xray starts, before the core
        // binds it, so a program listening there would take that traffic. The ports are therefore checked before
        // Xray starts, and the start waits for the check, on the main thread of onStartCommand as well, at most
        // PORT_CHECK_WAIT_MS: the check runs on the core's executor, behind the stop of the previous core.
        val check = AetherCoreManager.checkSessionPorts(
            service,
            aether,
            ports,
            afterProbes = !isReload,
            timeoutMs = AetherCoreManager.PORT_CHECK_WAIT_MS,
        )
        when (check) {
            AetherCoreManager.PortCheck.Free -> Unit
            is AetherCoreManager.PortCheck.Taken -> {
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: $attempt refused, port ${check.port} of the Aether session is taken, guid=$guid")
                throw StartFailure(service.getString(AetherCoreManager.takenMessage(check), check.port))
            }

            is AetherCoreManager.PortCheck.Unchecked -> {
                val refused = "StartCore-Manager: $attempt refused, the ports of the Aether session could not be checked"
                val cause = check.cause
                if (cause != null) {
                    LogUtil.w(AppConfig.TAG, "$refused, guid=$guid", cause)
                } else {
                    LogUtil.w(AppConfig.TAG, "$refused within ${AetherCoreManager.PORT_CHECK_WAIT_MS} ms, guid=$guid")
                }
                throw IllegalStateException("The ports of the Aether session could not be checked", cause)
            }
        }
    }

    @Throws(Exception::class)
    private fun launchNativeCore(
        service: Service,
        guid: String,
        config: ProfileItem,
        configured: AetherCore?,
        retained: ReloadOutcome.RetainedAetherRoute?,
        content: String,
        vpnInterface: ParcelFileDescriptor?,
        isReload: Boolean,
    ) {
        val generation = aetherGeneration.incrementAndGet()
        val aether = retained?.core ?: configured
        currentConfig = config
        currentProfileGuid = guid
        configuredAether = configured
        currentAether = aether
        currentAetherKeys = retained?.keys
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        synchronized(coreController) {
            coreController.startLoop(content, tunFd)
            check(isRunning()) { "Core failed to start" }
            currentCoreContent = content
        }
        val routeNetwork = if (supportsScheduledRoute(service, config, aether)) AetherRouteRefresh.directNetwork(service) else null

        // The Aether core dials out through an inbound of Xray, which listens once the start returns, so
        // the core starts after it rather than spending its first dials on a port nobody listens on yet.
        if (aether != null) {
            // The tests were told to stop as this start began; the session's core waits for their cores to be gone.
            aetherExitHandled = false
            if (retained != null) {
                LogUtil.i(AppConfig.TAG, "Aether: reloading with the confirmed refreshed route")
            }
            AetherCoreManager.start(
                service, aether, afterProbes = !isReload,
                profileGuid = guid.takeIf { config.configType == EConfigType.AETHER && config.aetherCommand.isNullOrBlank() },
                keysDir = retained?.keys,
                directNetwork = routeNetwork,
            ) { onAetherExit(guid, generation) }
        }

        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }
        when (dialerMode) {
            BrowserDialerMode.OKHTTP -> {
                browserDialer = DialerNativeService()
                browserDialer!!.start(service, dialerAddr)
            }

            BrowserDialerMode.WEBVIEW -> {
                browserDialer = DialerWebviewService()
                browserDialer!!.start(service, dialerAddr)
            }

            else -> {}
        }

        if (aether != null) {
            announceAetherWarmUp(service, guid, isReload, generation, routeNetwork)
        } else {
            publishRouteDiagnostics(service, null)
            if (!isReload) announceStartSuccess(service)
            else MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, connectedProfile(service) ?: "")
        }
        startSubscriptionRecoveryWatch(service, guid, config)
        NotificationManager.startSpeedNotification()
        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
    }

    /**
     * Xray is up as soon as it starts, but an Aether profile carries no traffic until the Aether
     * process has scanned and connected, which can take minutes. Clients are told the service is
     * running right away, the main screen and the notification show the connecting state, and the
     * start-success signal follows once the Aether SOCKS listener accepts connections.
     */
    private fun announceAetherWarmUp(service: Service, guid: String, isReload: Boolean, generation: Long, network: Network?) {
        val connecting = service.getString(R.string.aether_core_connecting)
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, "")
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_CONNECTING, connecting)
        NotificationManager.setStatusLine(connecting)
        val core = currentAether
        val owner = networkMonitor
        publishRouteDiagnostics(service, AetherRouteDiagnostics())
        if (network != null) {
            aetherIdentityJob = aetherScope.launch {
                val identity = AetherNetworkMemory.identify(service, network) ?: return@launch
                withContext(Dispatchers.Main.immediate) {
                    if (ownsRoute(service, generation, network)) {
                        routeDiagnostics?.let { publishRouteDiagnostics(service, it.withNetwork(identity)) }
                    }
                }
            }
        }
        aetherWarmUpJob = aetherScope.launch {
            var listening = false
            while (isActive && !listening && AetherCoreManager.isRunning) {
                listening = AetherCoreManager.awaitListening(AETHER_WARM_UP_MS)
                // Preserve the original cold-connect window; only recovery attempts are bounded.
                if (!listening && SmartRecoveryBudget.boundsWarmUp(core?.smartSelection == true, isReload) && owner != null) {
                    ContextCompat.getMainExecutor(service).execute {
                        if (networkMonitor !== owner || currentAether !== core || generation != aetherGeneration.get() || aetherExitHandled || !isRunning()) return@execute
                        if ((!owner.hasUpstream || smartRecoveryBudget.claimAttempt()) && owner.requestRecovery()) {
                            aetherExitHandled = true
                            return@execute
                        }
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, service.getString(R.string.toast_services_failure))
                        serviceControl?.get()?.stopService()
                    }
                    return@launch
                }
            }
            when (AetherCoreManager.warmUpOutcome(listening, isActive, isRunning())) {
                AetherCoreManager.WarmUpOutcome.ABANDONED -> Unit
                // The core's exit callback reports it as well; the service stops on whichever comes first.
                AetherCoreManager.WarmUpOutcome.CORE_EXITED -> onAetherExit(guid, generation)
                AetherCoreManager.WarmUpOutcome.LISTENING -> ContextCompat.getMainExecutor(service).execute {
                    if (!AetherReadySignal.accepts(generation, aetherGeneration.get(), isReload, networkMonitor === owner) ||
                        currentAether !== core || getService() !== service || !isRunning()) return@execute
                    NotificationManager.setStatusLine(null)
                    // A smart recovery can complete the original foreground connect request as well.
                    announceStartSuccess(service)
                    routeLearningNetwork = network
                    AetherCoreManager.routeSnapshot()?.let { route ->
                        publishRouteDiagnostics(service, (routeDiagnostics ?: AetherRouteDiagnostics()).copy(source = route.source))
                    }
                    startSmartHealthWatch(service, guid)
                    startRouteRefresh(service, guid)
                }
            }
        }
    }

    private fun publishRouteDiagnostics(service: Service, value: AetherRouteDiagnostics?) {
        val visible = if (BuildConfig.DEBUG) value else value?.let {
            AetherRouteDiagnostics(operatorName = it.operatorName, asn = it.asn)
        }
        routeDiagnostics = visible
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_AETHER_ROUTE_DIAGNOSTICS, visible ?: "")
    }

    private fun AetherRouteDiagnostics.withNetwork(identity: AetherNetworkIdentity?) =
        if (identity == null) this else copy(operatorName = identity.isp, asn = identity.asn)

    private fun ownsRoute(service: Service, generation: Long, network: Network?): Boolean =
        generation == aetherGeneration.get() && getService() === service && isRunning() &&
            (network == null || AetherRouteRefresh.directNetwork(service) == network)

    private fun announceStartSuccess(service: Service) {
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, connectedProfile(service) ?: "")
        val context = service.applicationContext
        installationScope.launch {
            try {
                ControlPanelRepository(context).registerInstallation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Could not register the connected installation", error)
            }
        }
    }

    private fun connectedProfile(service: Service): com.v2ray.ang.dto.ConnectedProfile? {
        val profile = currentConfig ?: return null
        val guid = currentProfileGuid ?: return null
        return com.v2ray.ang.dto.ConnectedProfile(
            guid, profile.remarks, profile.subscriptionId,
            supportsScheduledRoute(service, profile, currentAether),
        )
    }

    private fun supportsScheduledRoute(service: Service, profile: ProfileItem, core: AetherCore?): Boolean =
        service is com.v2ray.ang.service.CoreVpnService && profile.configType == EConfigType.AETHER &&
            profile.aetherCommand.isNullOrBlank() && core != null &&
            AetherCoreManager.torModeOf(core.arguments) == com.v2ray.ang.enums.AetherTor.OFF &&
            AetherCoreManager.psiphonModeOf(core.arguments) == com.v2ray.ang.enums.AetherPsiphon.OFF

    private fun isAetherWarmingUp(): Boolean = aetherWarmUpJob?.isActive == true

    private fun cancelAetherWarmUp() {
        aetherIdentityJob?.cancel()
        aetherIdentityJob = null
        routeLearningNetwork = null
        subscriptionRecoveryJob?.cancel()
        subscriptionRecoveryJob = null
        aetherRefreshJob?.cancel()
        aetherRefreshJob = null
        immediateRouteRefresh.set(null)
        NotificationManager.setRouteRefreshAvailable(false)
        aetherHealthJob?.cancel()
        aetherHealthJob = null
        aetherWarmUpJob?.cancel()
        aetherWarmUpJob = null
        NotificationManager.setStatusLine(null)
    }

    private fun startSubscriptionRecoveryWatch(service: Service, guid: String, profile: ProfileItem) {
        if (service !is com.v2ray.ang.service.CoreVpnService || profile.subscriptionId.isBlank()) return
        subscriptionRecoveryJob = aetherScope.launch {
            var failedTarget: String? = null
            while (isActive && currentConfig === profile && getService() === service) {
                delay(30_000L)
                val owner = networkMonitor
                val target = subscriptionReplacement(guid, profile)?.takeIf { it.second.aetherSetupPending != true }
                if (target == null || owner == null || !owner.hasUpstream || !isRunning() || isReloading || isAetherWarmingUp()) {
                    failedTarget = null
                    continue
                }
                if (measureCurrentDelay(quick = false).delayMillis >= 0) {
                    failedTarget = null
                    continue
                }
                val retry = failedTarget == target.first && subscriptionReplacement(guid, profile) == target
                failedTarget = target.first
                if (retry && withContext(Dispatchers.Main.immediate) {
                        getService() === service && networkMonitor === owner && currentConfig === profile &&
                            owner.hasUpstream && isRunning() && !isReloading && owner.requestRecovery()
                    }
                ) return@launch
            }
        }
    }

    private fun startSmartHealthWatch(service: Service, guid: String) {
        aetherHealthJob?.cancel()
        val core = currentAether?.takeIf { it.smartSelection } ?: return
        val owner = networkMonitor ?: return
        val generation = aetherGeneration.get()
        aetherHealthJob = aetherScope.launch {
            while (isActive && networkMonitor === owner && currentAether === core && isRunning()) {
                kotlinx.coroutines.delay(20_000L)
                if (isReloading || !owner.hasUpstream || AetherRouteRefresh.read().enabled) continue
                val primary = SettingsManager.getDelayTestUrl()
                val fallback = if (primary == AppConfig.DELAY_TEST_URL_CLOUDFLARE) {
                    SettingsManager.getDelayTestUrl(true)
                } else {
                    AppConfig.DELAY_TEST_URL_CLOUDFLARE
                }
                val healthy = SmartRecoveryBudget.probeHealthy(primary, fallback) { url ->
                    try {
                        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6)
                        AetherDelayTester.cancellableRequestDelay(core.port, url, deadline, firstSuccess = true) > 0
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        LogUtil.w(AppConfig.TAG, "Smart selection health check failed, mode=${service.javaClass.simpleName}, guid=$guid",
                            com.v2ray.ang.util.HttpUtil.privateDownloadError(error))
                        false
                    }
                }
                val recoveryScheduled = withContext(Dispatchers.Main) {
                    networkMonitor === owner && generation == aetherGeneration.get() && currentAether === core &&
                        owner.hasUpstream && isRunning() && !isReloading && smartRecoveryBudget.observe(healthy) &&
                        smartRecoveryBudget.claimAttempt() && owner.requestRecovery()
                }
                if (recoveryScheduled) return@launch
            }
        }
    }

    private fun startRouteRefresh(service: Service, guid: String) {
        aetherRefreshJob?.cancel()
        val profile = currentConfig ?: return
        if (!supportsScheduledRoute(service, profile, currentAether)) return
        NotificationManager.setRouteRefreshAvailable(true)

        aetherRefreshJob = aetherScope.launch {
            // Only write back to the profile this session started with. A concurrent edit or
            // subscription replacement must keep its own payload.
            val savedBeforeRefresh = MmkvManager.decodeServerConfig(guid)?.takeIf {
                ManagedConnectionPolicy.effectiveProfile(it) == profile
            }
            val startupRoute = AetherCoreManager.routeSnapshot()?.candidate
            val configuredRoute = configuredAether?.let { AetherRouteHistory.candidateOf(it.arguments) }
            val startupGeneration = aetherGeneration.get()
            // A profile may have first connected by scanning. Retain the working route before the
            // scheduled job starts so an empty profile never depends on winning a later refresh.
            if (savedBeforeRefresh != null && configuredRoute == null && startupRoute != null &&
                currentProfileGuid == guid && currentConfig === profile && ownsRoute(service, startupGeneration, null)
            ) {
                val updated = savedBeforeRefresh.copy().also { AetherScanner.applyScan(it, startupRoute) }
                val saved = MmkvManager.updateAetherEndpoint(guid, savedBeforeRefresh, updated)
                LogUtil.i(AppConfig.TAG, "Aether: persisted first working endpoint, guid=$guid saved=$saved")
            }
            var attempted: Triple<AetherRouteRefresh, Long, android.net.Network>? = null
            val group = profile.subscriptionId.orEmpty()
            var managed = ManagedConnectionPolicy.read(group)
            var nextPolicyPoll = 0L
            var radarPollIndex = 0
            fun schedule() = AetherRouteRefresh.read().let { managed?.schedule(it) ?: it }
            fun speedSettings() = AetherSpeedSettings.read().let { local -> managed?.let { it.speed(it.speed(local), "auto") } ?: local }
            while (isActive && isRunning()) {
                val network = AetherRouteRefresh.directNetwork(service)
                if (network != null && SystemClock.elapsedRealtime() >= nextPolicyPoll && immediateRouteRefresh.get() == null) {
                    nextPolicyPoll = SystemClock.elapsedRealtime() + 30_000L
                    try {
                        val panel = ControlPanelRepository(service, network)
                        val token = ProSubscriptionStore.tokenFor(group)
                        val data = kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                            panel.syncConnectionPolicy(token, managed?.acknowledge())
                        }
                        val radarCommands = mutableListOf<Pair<String, ManagedRadarCommand>>()
                        data?.let(ManagedRadarCommand::decode)?.let { radarCommands += group to it }
                        val updated = data?.let { ManagedConnectionPolicy.receive(it, managed, System.currentTimeMillis()) }
                        if (updated != null && updated != managed && updated.save(group)) {
                            managed = updated
                            attempted = null
                            if (token != null && updated.revision != "0.0") {
                                val latest = kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                                    panel.syncConnectionPolicy(token, updated.acknowledge())
                                }?.let { ManagedConnectionPolicy.receive(it, updated, System.currentTimeMillis()) }
                                if (latest != null && latest != updated && latest.save(group)) managed = latest
                            }
                        }
                        val otherTargets = buildList {
                            if (token != null) add("")
                            addAll(MmkvManager.decodeSubsList().filter { it != group && proGroupNumber(it) > 0 })
                        }
                        if (otherTargets.isNotEmpty()) {
                            val otherGroup = otherTargets[radarPollIndex % otherTargets.size]
                            radarPollIndex = (radarPollIndex + 1) % otherTargets.size
                            val otherToken = ProSubscriptionStore.tokenFor(otherGroup)
                            if (otherGroup.isEmpty() || otherToken != null) {
                                val other = withTimeoutOrNull(4_000L) { panel.syncConnectionPolicy(otherToken, null) }
                                if (other != null && ProSubscriptionStore.tokenFor(otherGroup) == otherToken) {
                                    val previous = ManagedConnectionPolicy.read(otherGroup)
                                    val updated = ManagedConnectionPolicy.receive(other, previous, System.currentTimeMillis())
                                    if (updated != null && updated != previous) updated.save(otherGroup)
                                    ManagedRadarCommand.decode(other)?.let { radarCommands += otherGroup to it }
                                }
                            }
                        }
                        for ((targetGroup, radar) in radarCommands.sortedBy { it.second.id }) {
                            if (!isRunning() || isReloading || immediateRouteRefresh.get() != null ||
                                AetherRouteRefresh.directNetwork(service) != network
                            ) break
                            val targets = if (radar.global) MmkvManager.decodeAllServerList()
                                else MmkvManager.decodeServerList(targetGroup)
                            if (targets.isNotEmpty()) radar.runPending(targetGroup) {
                                val work = com.v2ray.ang.ui.main.QuickAetherProfile(service, allowVpnDisconnect = false)
                                val previous = MmkvManager.decodeServerConfig(guid)
                                val localSchedule = AetherRouteRefresh.read()
                                val targetSchedule = ManagedConnectionPolicy.read(targetGroup)?.schedule(localSchedule) ?: localSchedule
                                val result = work.refreshManagedRadar(targets.sortedBy { it != guid }, radar.mode, targetSchedule.ipv6Only)
                                if (result.guids.isNotEmpty() && getService() === service) {
                                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MANAGED_RADAR_RESULT, result.guids.joinToString("\n"))
                                    if (guid in result.guids && previous != MmkvManager.decodeServerConfig(guid) &&
                                        getService() === service && currentProfileGuid == guid &&
                                        AetherRouteRefresh.directNetwork(service) == network
                                    ) networkMonitor?.requestRecovery()
                                }
                                result.error == null && result.guids.isNotEmpty()
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        LogUtil.w(AppConfig.TAG, "Aether: connection policy sync failed, guid=$guid", HttpUtil.privateDownloadError(e))
                    }
                }
                val applied = managed?.applied()
                if (applied != null && applied != managed && applied.save(group)) managed = applied
                val settings = schedule()
                val now = System.currentTimeMillis()
                val due = settings.nextDue(now)
                val active = currentAether
                val speed = speedSettings()
                val leadMs = managed?.number("autoPrepareAheadSeconds", 0..86400)?.times(1000L) ?: AetherRouteRefresh.PREPARE_AHEAD_MS
                val reserveMs = managed?.number("autoReserveSeconds", 0..86400)?.times(1000L) ?: AetherRouteRefresh.PREPARATION_RESERVE_MS
                val cleanupMs = managed?.number("autoCleanupSeconds", 0..86400)?.times(1000L) ?: 2_000L
                val marginMs = reserveMs + cleanupMs
                val prepareMs = maxOf(leadMs, speed.cycleTimeoutMs.coerceAtMost(Long.MAX_VALUE - marginMs) + marginMs)
                val validationMs = managed?.number("refreshValidationSeconds", 1..86400)?.times(1000L) ?: 14_000L
                val confirmationKb = managed?.number("refreshConfirmDownloadKb", 0..2_000_000) ?: 0
                val request = immediateRouteRefresh.get()
                val notificationDeadline = request?.deadlineMs ?: 0L
                val notificationRefresh = request != null
                val cardRefresh = request?.cardGuid != null
                val managedTest = managed?.takeIf {
                    !notificationRefresh && it.pendingTest && network != null && active != null && !isReloading
                }
                if (notificationRefresh || managedTest != null) {
                    val trace = AetherRouteRefresh.Companion.Trace(if (cardRefresh) "card" else if (notificationRefresh) "notification" else "managed")
                    var outcome: String? = null
                    try {
                        val allowed = !notificationRefresh || managed?.flag(if (cardRefresh) "cardEnabled" else "notificationEnabled") != false
                        if (allowed && active != null && network != null && !isReloading && (!cardRefresh || request?.cardGuid == guid)) {
                            if (managedTest != null) withContext(Dispatchers.Main.immediate) {
                                NotificationManager.setRouteRefreshBusy(true)
                            }
                            val activeKeys = currentAetherKeys
                            fun stillCurrent() = getService() === service && currentAether === active &&
                                AetherRouteRefresh.directNetwork(service) == network && isRunning() &&
                                schedule().ipv6Only == settings.ipv6Only &&
                                (notificationRefresh || speedSettings() == speed)
                            val refreshSpeed = if (notificationRefresh) {
                                (managed?.speed(AetherSpeedSettings.quickScanDefaults, if (cardRefresh) "card" else "notification")
                                    ?: AetherSpeedSettings.quickScanDefaults).forSuperTurbo()
                            } else speed
                            val scanBudget = if (notificationRefresh) {
                                minOf(refreshSpeed.cycleTimeoutMs,
                                    (AetherRouteRefresh.notificationTimeLeftMs(notificationDeadline, SystemClock.elapsedRealtime()) -
                                        refreshSpeed.connectTimeoutMs * 2).coerceAtLeast(0L))
                            } else speed.cycleTimeoutMs
                            trace.log("request_budget scan_ms=$scanBudget")
                            val candidate = AetherRouteRefresh.prepare(
                                service, profile, active, activeKeys, settings.ipv6Only,
                                refreshSpeed,
                                asn = if (cardRefresh) AetherNetworkMemory.cached(service, network)?.asn else null,
                                budgetMs = scanBudget,
                                targetCount = if (notificationRefresh) 1
                                    else managed?.endpointCount("auto") ?: AetherRouteRefresh.REFRESH_CANDIDATES,
                                trace = trace, compareActive = !notificationRefresh, cardRefresh = cardRefresh,
                                requireFullDownload = notificationRefresh, profileGuid = guid,
                                testMasqueSni = notificationRefresh, canMeasure = ::stillCurrent,
                            )
                            val prepared = candidate != null && stillCurrent() && AetherRouteRefresh.readyForSwitch(
                                service, profile, candidate, refreshSpeed,
                                minOf(refreshSpeed.connectTimeoutMs,
                                    AetherRouteRefresh.notificationTimeLeftMs(notificationDeadline, SystemClock.elapsedRealtime()) -
                                        refreshSpeed.connectTimeoutMs), trace,
                            )
                            if (candidate != null && prepared && stillCurrent()) {
                                switchScheduledRoute(service, guid, AetherCoreManager.activeRoute(active),
                                    activeKeys, candidate, network, trace,
                                    deadlineMs = notificationDeadline.takeIf { notificationRefresh },
                                    confirmationKb = if (candidate.scanFallback) 0 else confirmationKb,
                                    validationCapMs = if (cardRefresh) minOf(validationMs, refreshSpeed.connectTimeoutMs) else validationMs,
                                    canSwitch = ::stillCurrent)
                            } else if (notificationRefresh) {
                                trace.log("notification_kept reason=no_replacement_within_scan_budget")
                            }
                            if (getService() === service && AetherRouteRefresh.directNetwork(service) == network && isRunning()) {
                                outcome = if (candidate != null && currentAether === candidate.core) "switched" else "kept"
                            }
                        } else {
                            trace.log("request_skipped active=${active != null} direct_network=${network != null} reloading=$isReloading")
                        }
                        trace.log("request_end outcome=${outcome ?: "context_changed"}")
                    } catch (cancelled: CancellationException) {
                        trace.log("request_end outcome=cancelled")
                        throw cancelled
                    } catch (e: Exception) {
                        LogUtil.w(AppConfig.TAG, "Aether: immediate route refresh failed, guid=$guid",
                            HttpUtil.privateDownloadError(e))
                        trace.log("request_end outcome=error type=${e.javaClass.simpleName}")
                        outcome = "error"
                    } finally {
                        val refreshJob = coroutineContext[Job]
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            if (aetherRefreshJob === refreshJob && getService() === service) {
                                val finishedNotification = notificationRefresh &&
                                    immediateRouteRefresh.compareAndSet(request, null)
                                if (finishedNotification && cardRefresh) {
                                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_AETHER_CARD_REFRESH_RESULT, outcome == "switched")
                                }
                                if (finishedNotification || managedTest != null && immediateRouteRefresh.get() == null) {
                                    NotificationManager.setRouteRefreshBusy(false)
                                }
                            }
                        }
                    }
                    if (managedTest != null && outcome != null && getService() === service) {
                        val finished = managedTest.finished(outcome)
                        if (finished.save(group)) {
                            managed = finished
                            nextPolicyPoll = 0L
                        } else delay(2_000L)
                    }
                    continue
                }
                val debugTimePending = BuildConfig.DEBUG && settings.pendingDebugDue(now) != null
                if ((!settings.enabled && !debugTimePending) || active == null || network == null || isReloading ||
                    attempted == Triple(settings, due, network) || due - now > prepareMs
                ) {
                    kotlinx.coroutines.delay(2_000L)
                    continue
                }
                val activeKeys = currentAetherKeys
                fun scheduledReplacement() = subscriptionReplacement(guid, profile)?.takeIf {
                    it.second.configType == EConfigType.AETHER && it.second.aetherCommand.isNullOrBlank()
                }
                val replacement = scheduledReplacement()
                fun changeReason(): String? = when {
                    immediateRouteRefresh.get() != null -> "notification_request"
                    schedule() != settings -> "schedule_changed"
                    speedSettings() != speed -> "test_settings_changed"
                    AetherRouteRefresh.directNetwork(service) != network -> "direct_network_changed"
                    currentAether !== active -> "active_core_changed"
                    !isRunning() -> "core_stopped"
                    scheduledReplacement() != replacement -> "subscription_target_changed"
                    else -> null
                }
                fun unchanged() = changeReason() == null
                val trace = AetherRouteRefresh.Companion.Trace(if (debugTimePending) "debug-time" else "scheduled")
                trace.log("scheduled_start due=${java.time.Instant.ofEpochMilli(due)} remaining_ms=${due - now} " +
                    "interval_min=${settings.intervalMinutes} reserve_ms=$reserveMs")
                val candidate = coroutineScope {
                    val preparing = async {
                        try {
                            val identity = AetherNetworkMemory.cached(service, network)
                            val scanProfile = replacement?.second ?: profile
                            val prepared = AetherRouteRefresh.prepare(
                                service, scanProfile, active, activeKeys, settings.ipv6Only, speed,
                                asn = identity?.asn, replacement = replacement != null,
                                budgetMs = minOf(speed.cycleTimeoutMs, (due - System.currentTimeMillis() - marginMs).coerceAtLeast(0)),
                                targetCount = managed?.endpointCount("auto") ?: AetherRouteRefresh.REFRESH_CANDIDATES,
                                trace = trace, scheduledComparison = true,
                                activeProfile = profile.takeIf { replacement != null },
                                profileGuid = replacement?.first ?: guid,
                                canMeasure = ::unchanged,
                            )
                            prepared?.takeIf {
                                unchanged() && AetherRouteRefresh.readyForSwitch(
                                    service, scanProfile, it, speed,
                                    minOf(2_000L, due - reserveMs - System.currentTimeMillis()), trace,
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            trace.log("preparation_error type=${e.javaClass.simpleName}")
                            LogUtil.w(AppConfig.TAG, "Aether: scheduled preparation failed, guid=$guid",
                                HttpUtil.privateDownloadError(e))
                            null
                        }
                    }
                    val cutoff = due - reserveMs
                    while (!preparing.isCompleted && unchanged() && System.currentTimeMillis() < cutoff) {
                        kotlinx.coroutines.delay(500L)
                    }
                    if (!preparing.isCompleted) {
                        trace.log("preparation_cancelled reason=${changeReason() ?: "switch_reserve_reached"}")
                        preparing.cancel()
                        null
                    } else preparing.await()
                }
                if (immediateRouteRefresh.get() != null) {
                    trace.log("scheduled_end outcome=notification_request")
                    continue
                }
                attempted = Triple(settings, due, network)
                if (candidate == null || System.currentTimeMillis() >= due - reserveMs) {
                    val reason = changeReason() ?: if (candidate == null) "no_replacement_selected" else "switch_reserve_reached"
                    trace.log("scheduled_end outcome=kept reason=$reason")
                    continue
                }
                trace.log("waiting_to_switch route=${trace.routeId(candidate.result)} remaining_ms=${due - System.currentTimeMillis()}")
                while (unchanged() && System.currentTimeMillis() < due) {
                    kotlinx.coroutines.delay((due - System.currentTimeMillis()).coerceIn(1L, 500L))
                }
                if (!isReloading && unchanged() && AetherRouteRefresh.scheduledSwitchDue(due, System.currentTimeMillis())) {
                    if (replacement == null) {
                        switchScheduledRoute(
                            service, guid, AetherCoreManager.activeRoute(active), activeKeys,
                            candidate, network, trace, validationCapMs = validationMs, confirmationKb = confirmationKb,
                            reconnectVpn = true,
                            notBeforeMs = due,
                            canSwitch = ::unchanged,
                        )
                        if (getService() === service && currentProfileGuid == guid && currentAether === candidate.core && isRunning()) {
                            if (AetherRouteRefresh.directNetwork(service) == network) {
                                updateSharedScheduledEndpoint(service, guid, profile, candidate.result, settings.ipv6Only, trace, activeChanged = true)
                            }
                        }
                    } else {
                        val (targetGuid, original) = replacement
                        val updated = original.copy().also { AetherScanner.applyScan(it, candidate.result, replaceUserSni = true) }
                        if (MmkvManager.updateAetherEndpoint(targetGuid, original, updated) &&
                            MmkvManager.getSelectServer() == targetGuid && currentAether === active &&
                            !isReloading && isRunning()
                        ) {
                            val requested = networkMonitor?.requestRecovery() == true
                            trace.log("subscription_replacement reload_requested=$requested")
                            if (requested) updateSharedScheduledEndpoint(service, targetGuid, original, candidate.result, settings.ipv6Only, trace, activeChanged = true)
                        } else {
                            trace.log("subscription_replacement reload_requested=false reason=profile_changed_or_write_failed")
                        }
                    }
                } else {
                    val reason = changeReason() ?: if (isReloading) "reload_in_progress" else "missed_due_window"
                    trace.log("scheduled_end outcome=kept reason=$reason")
                }
            }
        }
    }

    private fun updateSharedScheduledEndpoint(
        service: Service, activeGuid: String, source: ProfileItem, candidate: AetherScanResult, ipv6Only: Boolean,
        trace: AetherRouteRefresh.Companion.Trace,
        activeChanged: Boolean = false,
    ) {
        val effectiveSource = ManagedConnectionPolicy.effectiveProfile(source)
        val profiles = MmkvManager.readServerGroup("").distinctBy { it.guid }
        val updatedCount = profiles.count { (guid, original) ->
            if (guid == activeGuid) return@count false
            val scanProfile = AetherRouteRefresh.forEndpointScan(ManagedConnectionPolicy.effectiveProfile(original), ipv6Only)
            if (!AetherRouteRefresh.canShareEndpoint(effectiveSource, scanProfile, candidate)) return@count false
            val policy = ManagedConnectionPolicy.read(original.subscriptionId)
            val shared = if (candidate.sharedMasqueSni ||
                candidate.masqueSni in policy?.automaticMasqueSniCandidates(original, scheduled = true).orEmpty()) {
                candidate.copy(masqueSniRevision = policy?.panelMasqueSniRevision)
            } else candidate.copy(
                masqueSni = original.aetherTestedMasqueSni,
                masqueSniRevision = original.aetherTestedMasqueSniRevision,
                sharedMasqueSni = original.aetherSharedMasqueSni,
            )
            val updated = original.copy().also { AetherScanner.applyScan(it, shared, replaceUserSni = candidate.sharedMasqueSni) }
            updated != original && MmkvManager.updateAetherEndpoint(guid, original, updated)
        }
        trace.log("shared_scheduled_endpoint profiles=${profiles.size} saved=$updatedCount")
        if (activeChanged || updatedCount > 0) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
    }

    private fun subscriptionReplacement(activeGuid: String, activeProfile: ProfileItem): Pair<String, ProfileItem>? {
        val selected = MmkvManager.getSelectServer()?.takeIf { it != activeGuid } ?: return null
        val subscription = activeProfile.subscriptionId.takeIf(String::isNotBlank) ?: return null
        if (activeGuid in MmkvManager.decodeServerList(subscription)) return null
        val profile = MmkvManager.decodeServerConfig(selected) ?: return null
        if (profile.subscriptionId != subscription) return null
        return selected to profile
    }

    private suspend fun switchScheduledRoute(
        service: Service,
        guid: String,
        previous: AetherCore,
        previousKeys: File?,
        candidate: AetherRouteRefresh.Companion.Prepared,
        network: Network,
        trace: AetherRouteRefresh.Companion.Trace,
        deadlineMs: Long? = null,
        validationCapMs: Long = 14_000L,
        confirmationKb: Int = 0,
        reconnectVpn: Boolean = false,
        notBeforeMs: Long = 0L,
        canSwitch: () -> Boolean,
    ) {
        val vpn = if (reconnectVpn) (service as? CoreVpnService ?: return) else null
        val xrayContent = if (vpn != null) currentCoreContent ?: return else null
        val original = withContext(Dispatchers.IO) {
            MmkvManager.decodeServerConfig(guid)?.takeIf {
                it.configType == EConfigType.AETHER && it.aetherCommand.isNullOrBlank() &&
                    AetherProtocol.fromString(it.aetherProtocol) == candidate.core.protocol
            }
        }
        val updated = original?.copy()?.also { AetherScanner.applyScan(it, candidate.result, replaceUserSni = true) }
        val route = trace.routeId(candidate.result)
        val accepted = java.util.concurrent.atomic.AtomicBoolean()
        fun remainingMs() = deadlineMs?.let {
            AetherRouteRefresh.notificationTimeLeftMs(it, SystemClock.elapsedRealtime())
        } ?: Long.MAX_VALUE
        var claimedGeneration: Long? = null
        var candidateStarted = false
        var validated = false
        var vpnReady = vpn == null

        try {
            withContext(Dispatchers.Main.immediate) {
                if ((notBeforeMs != 0L && !AetherRouteRefresh.scheduledSwitchDue(notBeforeMs, System.currentTimeMillis())) ||
                    isReloading || !canSwitch() ||
                    getService() !== service || remainingMs() <= 0L
                ) return@withContext
                val next = aetherGeneration.incrementAndGet()
                claimedGeneration = next
                routeSwitchGeneration = next
                routeSwitchPreviousEndpoint = AetherCoreManager.routeSnapshot()?.candidate
                    ?: AetherRouteHistory.candidateOf(previous.arguments)
                isReloading = true
                aetherExitHandled = false
            }
            val generation = claimedGeneration
            if (generation == null) {
                val reason = if (remainingMs() <= 0L) "request_deadline" else "reload_or_context_changed"
                trace.log("switch_end route=$route outcome=skipped reason=$reason")
                return
            }
            if (vpn != null && xrayContent != null) {
                trace.log("vpn_reconnect_start route=$route")
                vpnReady = restartVpnTransport(vpn, guid, xrayContent, generation)
                trace.log("vpn_reconnect_end route=$route ready=$vpnReady")
                if (!vpnReady) return
            }
            val started = withContext(Dispatchers.Main.immediate) {
                if (!ownsRouteSwitch(service, generation) || !canSwitch() || remainingMs() <= 0L) return@withContext false
                candidateStarted = true
                AetherCoreManager.start(service, candidate.core, keysDir = candidate.keys) {
                    if (accepted.get()) onAetherExit(guid, generation)
                }
                true
            }
            if (!started) return
            val validationBudget = minOf(remainingMs(), validationCapMs)
            trace.log("switch_start route=$route validation_budget_ms=$validationBudget")
            suspend fun verifyRoute(): Boolean {
                val listening = AetherCoreManager.awaitListening(10_000L)
                val delayMs = if (listening) AetherDelayTester.cancellableRequestDelay(
                    candidate.core.port, AppConfig.DELAY_TEST_URL_CLOUDFLARE,
                    System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4), firstSuccess = true,
                ) else null
                val passed = delayMs != null && delayMs > 0
                trace.log("switch_validation route=$route listening=$listening traffic_delay_ms=$delayMs passed=$passed")
                if (!passed || confirmationKb == 0) return passed
                val downloaded = AetherEndpointSpeedTest.confirmDownload(candidate.core.port, confirmationKb)
                trace.log("switch_download_validation route=$route requested_kb=$confirmationKb passed=$downloaded")
                return downloaded
            }
            validated = withTimeoutOrNull(validationBudget) { verifyRoute() } == true
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                val generation = claimedGeneration ?: return@withContext
                if (!ownsRouteSwitch(service, generation)) {
                    trace.log("switch_end route=$route outcome=interrupted reason=ownership_changed")
                    return@withContext
                }
                if (vpn != null && xrayContent != null && (!vpnReady || !vpn.hasRunningRouteInterface() || !isRunning())) {
                    validated = false
                    vpnReady = restartVpnTransport(vpn, guid, xrayContent, generation)
                    if (!ownsRouteSwitch(service, generation)) return@withContext
                }
                routeSwitchGeneration = null
                routeSwitchPreviousEndpoint = null
                isReloading = false
                if (!candidateStarted && vpn == null) {
                    trace.log("switch_end route=$route outcome=skipped reason=deadline_or_context_changed")
                    return@withContext
                }
                if (!vpnReady) {
                    trace.log("switch_end route=$route outcome=failed reason=vpn_reconnect_failed")
                    LogUtil.w(AppConfig.TAG, "Aether: CoreVpnService could not restore VPN after scheduled reconnect, guid=$guid")
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, service.getString(R.string.toast_services_failure))
                    vpn?.stopService()
                    return@withContext
                }
                if (!isRunning()) {
                    trace.log("switch_end route=$route outcome=interrupted reason=session_changed")
                    return@withContext
                }
                val expired = remainingMs() <= 0L
                if (!expired && validated && canSwitch() && AetherCoreManager.isRunning) {
                    currentAether = candidate.core
                    currentAetherKeys = candidate.keys
                    accepted.set(true)
                    // Finish the validated switch and the storage write in the same scope. A stop
                    // that cancels the caller cannot discard the already-verified route.
                    val saved = if (original != null && updated != null) withContext(Dispatchers.IO) {
                        MmkvManager.updateAetherEndpoint(guid, original, updated)
                    } else false
                    trace.log("scheduled_endpoint_persisted saved=$saved")
                    if (!saved) LogUtil.w(AppConfig.TAG, "Aether: verified endpoint was not saved, guid=$guid")
                    if (saved && !reconnectVpn) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
                    if (!ownsRoute(service, generation, null)) return@withContext
                    val elapsed = AetherCoreManager.routeSnapshot()?.let { SystemClock.elapsedRealtime() - it.startedAt }
                    if (elapsed != null) aetherScope.launch {
                        val identity = AetherNetworkMemory.cached(service, network)
                        if (!ownsRoute(service, generation, network)) return@launch
                        if (identity != null) AetherRouteHistory.forNetwork(
                            identity.asn, candidate.core.protocol, AetherCoreManager.masqueTransportOf(candidate.core.arguments),
                        )?.recordSuccess(candidate.result, elapsed.coerceAtLeast(1L))
                        withContext(Dispatchers.Main.immediate) {
                            if (ownsRoute(service, generation, network)) {
                                publishRouteDiagnostics(service, AetherRouteDiagnostics(
                                    source = if (candidate.fromHistory) AetherRouteDiagnostics.Source.STORED else AetherRouteDiagnostics.Source.NORMAL,
                                    outcome = Outcome.PASSED, verifiedMillis = elapsed,
                                ).withNetwork(identity))
                            }
                        }
                    }
                    if (!AetherCoreManager.isRunning) onAetherExit(guid, generation)
                    trace.log("switch_end route=$route outcome=switched")
                    LogUtil.i(AppConfig.TAG, "Aether: scheduled route switched, guid=$guid")
                    if (reconnectVpn && AetherCoreManager.isRunning && ownsRoute(service, generation, network)) {
                        measureV2rayDelay(java.util.UUID.randomUUID().toString(), afterScheduledSwitch = true)
                    }
                } else {
                    val reason = when {
                        expired -> "request_deadline"
                        !validated -> "validation_failed"
                        else -> "context_changed_or_core_stopped"
                    }
                    LogUtil.w(AppConfig.TAG, "Aether: scheduled route validation failed, restoring previous route, guid=$guid")
                    AetherCoreManager.start(service, previous, keysDir = previousKeys) { onAetherExit(guid, generation) }
                    trace.log("switch_end route=$route outcome=restore_started reason=$reason")
                }
                startSmartHealthWatch(service, guid)
            }
        }
    }

    private fun ownsRouteSwitch(service: Service, generation: Long): Boolean = ReloadOutcome.ownsRouteSwitch(
        generation, routeSwitchGeneration, aetherGeneration.get(), getService() === service && networkMonitor != null,
    )

    private suspend fun restartVpnTransport(
        vpn: CoreVpnService, guid: String, content: String, generation: Long,
    ): Boolean = try {
        withContext<Unit>(Dispatchers.IO) {
            synchronized(coreController) {
                if (aetherGeneration.get() != generation) return@withContext
                if (isRunning()) coreController.stopLoop()
            }
        }
        val claimed = withContext(Dispatchers.Main.immediate) {
            if (!ownsRouteSwitch(vpn, generation)) return@withContext false
            connectionTestScope.coroutineContext.cancelChildren()
            AetherCoreManager.stop()
            currentVpnInterface = null
            true
        }
        val vpnInterface = if (claimed) vpn.reconnectRouteInterface { aetherGeneration.get() == generation } else null
        val xrayReady = vpnInterface != null && withContext(Dispatchers.IO) {
            synchronized(coreController) {
                if (aetherGeneration.get() != generation) return@withContext false
                val tunFd = if (SettingsManager.isUsingHevTun()) 0 else vpnInterface.fd
                coreController.startLoop(content, tunFd)
                isRunning()
            }
        }
        xrayReady && withContext(Dispatchers.Main.immediate) {
            if (!ownsRouteSwitch(vpn, generation)) false else {
                currentVpnInterface = vpnInterface
                LogUtil.i(AppConfig.TAG, "Aether: scheduled VPN interface replaced and Xray restarted, guid=$guid")
                true
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        LogUtil.w(AppConfig.TAG, "Aether: CoreVpnService scheduled VPN reconnect failed, guid=$guid", HttpUtil.privateDownloadError(error))
        false
    }

    /**
     * Stops the service once the Aether core is gone while Xray still runs. Reached from the
     * core's exit callback and from the warm-up wait, so the stop happens once per session.
     */
    private fun onAetherExit(guid: String, generation: Long, reloadWaits: Int = 0) {
        val control = serviceControl?.get() ?: return
        val service = control.getService()
        aetherScope.launch {
            val updatedGuid = currentConfig?.let { subscriptionReplacement(guid, it) }
                ?.takeIf { it.second.aetherSetupPending != true }?.first
            val core = currentAether
            val network = AetherRouteRefresh.directNetwork(service)
            val hasBackup = if (currentProfileGuid == guid && currentConfig?.aetherCommand.isNullOrBlank() &&
                core != null && network != null
            ) {
                val candidates = AetherRouteHistory.forProfileNetwork(service, network, guid, core.arguments)
                    ?.candidates().orEmpty()
                AetherRouteHistory.backupArguments(core.arguments, candidates, AetherRouteRefresh.read().ipv6Only) != null
            } else false
            withContext(Dispatchers.Main.immediate) {
                handleAetherExit(control, service, guid, generation, reloadWaits, updatedGuid, hasBackup)
            }
        }
    }

    private fun handleAetherExit(
        control: ServiceControl,
        service: Service,
        guid: String,
        generation: Long,
        reloadWaits: Int,
        updatedGuid: String?,
        hasBackup: Boolean,
    ) {
        if (networkMonitor == null || generation != aetherGeneration.get() || aetherExitHandled || AetherCoreManager.isRunning || !isRunning() || serviceControl?.get() !== control) return
        val canRecover = currentAether?.smartSelection == true || hasBackup
        if (SmartRecoveryBudget.waitsForReload(canRecover, isReloading, reloadWaits)) {
            // A fast native exit can precede reload's finally block. Wait at most five seconds,
            // in the same cancellable owner as the health check, before retrying or failing.
            aetherHealthJob?.cancel()
            aetherHealthJob = aetherScope.launch {
                kotlinx.coroutines.delay(SmartRecoveryBudget.RELOAD_WAIT_MS)
                onAetherExit(guid, generation, reloadWaits + 1)
            }
            return
        }
        if ((canRecover || updatedGuid != null) && !isReloading) {
            val owner = networkMonitor
            if (owner != null && (!owner.hasUpstream || smartRecoveryBudget.claimAttempt())) {
                aetherExitHandled = true
                cancelAetherWarmUp()
                val connecting = service.getString(R.string.aether_core_connecting)
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_CONNECTING, connecting)
                NotificationManager.setStatusLine(connecting)
                if (owner.requestRecovery()) return
            }
        }
        aetherExitHandled = true
        routeDiagnostics?.let { publishRouteDiagnostics(service, it.copy(outcome = Outcome.FAILED, verifiedMillis = null)) }
        LogUtil.e(
            AppConfig.TAG,
            "StartCore-Manager: Aether core exited while running, stopping ${service.javaClass.simpleName}, guid=$guid"
        )
        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, AetherCoreManager.stoppedMessage(service))
        control.stopService()
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        connectionTestScope.coroutineContext.cancelChildren()
        val service = getService() ?: return false
        // Invalidate readiness already queued on the main executor before tearing anything down.
        val stoppedGeneration = aetherGeneration.incrementAndGet()
        val switchingRoute = routeSwitchGeneration != null
        if (routeSwitchGeneration != null) {
            routeSwitchGeneration = null
            routeSwitchPreviousEndpoint = null
            isReloading = false
        }

        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null
        currentCoreContent = null
        // First, so that nothing further down posts the notification again: the proxy-only and the
        // root service tear down in onDestroy, out of the foreground already, where a post outlives them.
        NotificationManager.cancelNotification()
        cancelAetherWarmUp()
        routeDiagnostics = null
        AetherCoreManager.stop()

        if (isRunning() || switchingRoute) {
            aetherScope.launch {
                try {
                    synchronized(coreController) {
                        if (aetherGeneration.get() == stoppedGeneration && isRunning()) coreController.stopLoop()
                    }
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
                }
            }
        }

        // Close existing browser dialer
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            browserDialer!!.stop()
            browserDialer = null
        }

        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")

        try {
            service.unregisterReceiver(mMsgReceive)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
        }

        return true
    }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        // v2meda: the name alone, so that a monitor left registered does not keep the service alive.
        val runMode = service.javaClass.simpleName
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            claimHandover = { monitor -> claimReload(askedBy = monitor) },
            onHandover = { monitor -> smartRecoveryBudget.reset(); reloadCore(askedBy = monitor) },
            onRecovery = { monitor -> reloadCore(askedBy = monitor) },
            describe = { "$runMode, guid=${MmkvManager.getSelectServer()}" },
        ).also { it.register() }
    }

    /**
     * Claims the reload a handover seen by [askedBy] asks for, and marks it under way, so that a second
     * handover does not begin one as well: only while [askedBy] is the service's monitor still, Xray runs
     * and no reload is under way. The handover rule of NetworkMonitor: it calls this under the gate its
     * unregister() closes first, so no reload is claimed once that has returned, and it has to be short. A
     * stop unregisters and clears the monitor and a new start brings its own, so a handover of an earlier
     * monitor reloads nothing; a stop that comes during the reload is told by goesOn and afterwards.
     */
    private fun claimReload(askedBy: NetworkMonitor): Boolean =
        ReloadOutcome.handoverReloads(askedBy, current = networkMonitor, coreRunning = isRunning(), reloading = isReloading)
            .also { if (it) isReloading = true }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible. v2meda: it runs once
     * [claimReload] has claimed the reload, and ends it.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(askedBy: NetworkMonitor): Boolean {
        val service = getService() ?: run {
            isReloading = false
            return false
        }

        try {
            val tunFd = currentVpnInterface

            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            synchronized(coreController) { coreController.stopLoop() }
            if (launchCore(service, tunFd, isReload = true, goesOn = { ReloadOutcome.goesOn(askedBy = askedBy, current = networkMonitor) })) {
                LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            } else {
                LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload given up, the service was stopped while the configuration was built or the Aether ports were checked")
            }
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-Manager: ${service.javaClass.simpleName} reload failed: $message, guid=${MmkvManager.getSelectServer()}",
                e
            )
            // After a stop the screen has been told of it, and after a new start its state is that start's to report.
            if (networkMonitor === askedBy) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, userFacingReason(e))
            }
        } finally {
            isReloading = false
        }

        // No monitor at all means stopped and not started again; a new one belongs to a new start, which owns the cores.
        return when (ReloadOutcome.of(coreRunning = isRunning(), stoppedMeanwhile = networkMonitor == null)) {
            ReloadOutcome.KEEP_RUNNING -> true
            ReloadOutcome.STOP_SERVICE -> {
                stopServiceAfterFailedReload(askedBy)
                false
            }

            ReloadOutcome.RELEASE_CORES -> {
                releaseAfterStoppedReload(service)
                false
            }
        }
    }

    /**
     * Stops the service once a reload has left Xray stopped; see [ReloadOutcome.STOP_SERVICE]. The
     * reload runs on a background thread, the stop goes through the service on the main thread.
     */
    private fun stopServiceAfterFailedReload(monitor: NetworkMonitor) {
        val control = serviceControl?.get() ?: return
        val service = control.getService()
        ContextCompat.getMainExecutor(service).execute {
            // A stop or a new start that arrived meanwhile has taken over.
            if (isRunning() || networkMonitor !== monitor || serviceControl?.get() !== control) return@execute
            LogUtil.e(
                AppConfig.TAG,
                "StartCore-Manager: reload left no core running, stopping ${service.javaClass.simpleName}, guid=${MmkvManager.getSelectServer()}"
            )
            control.stopService()
        }
    }

    /**
     * Releases what a reload started for a service that was stopped while it ran; see
     * [ReloadOutcome.RELEASE_CORES]. The teardown of that service has done the rest already.
     *
     * It runs on the main thread, where a service starts as well: a start that followed the stop,
     * such as the second half of a restart, is then either over, and what runs is its own, or has
     * not begun, and finds nothing left running. For the same reason Xray is stopped in place here
     * rather than in the background: a start that begins next must not meet the core of the reload.
     */
    private fun releaseAfterStoppedReload(service: Service) {
        ContextCompat.getMainExecutor(service).execute {
            if (networkMonitor != null) return@execute
            LogUtil.w(
                AppConfig.TAG,
                "StartCore-Manager: ${service.javaClass.simpleName} was stopped during a reload, releasing the cores the reload started, " +
                    "guid=${MmkvManager.getSelectServer()}"
            )
            NotificationManager.cancelNotification()
            cancelAetherWarmUp()
            AetherCoreManager.stop()
            try {
                synchronized(coreController) { coreController.stopLoop() }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop the core a stopped reload started", e)
            }
            CoreNativeManager.reconcileBrowserDialer("")
            browserDialer?.stop()
            browserDialer = null
            // The reload may have announced a running or connecting service after the stop was reported.
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return emptyList()

        val payload = coreController.queryAllOutboundTrafficStats()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests the primary URL first, with a fallback, while resolving the exit IP independently.
     */
    private fun measureV2rayDelay(requestId: String, afterScheduledSwitch: Boolean = false) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        if (afterScheduledSwitch) {
            if (isAetherWarmingUp() || connectionTestScope.coroutineContext[Job]?.children?.any { it.isActive } == true) return
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_STARTED, "", requestId)
        } else {
            connectionTestScope.coroutineContext.cancelChildren()
        }
        connectionTestScope.launch {
            if (currentAether != null && isAetherWarmingUp()) {
                val reason = if (AetherCoreManager.isRunning) R.string.aether_core_connecting else R.string.aether_core_stopped
                val stalled = ConnectionTestResult(delayMillis = -1L, errorMessage = service.getString(reason))
                withContext(Dispatchers.Main.immediate) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, stalled, requestId)
                }
                return@launch
            }

            val startedAt = android.os.SystemClock.elapsedRealtime()
            val generation = aetherGeneration.get()
            val testedProfile = currentConfig
            val testedGuid = currentProfileGuid
            val isAether = testedProfile?.configType == EConfigType.AETHER
            val route = AetherCoreManager.routeSnapshot().takeIf { isAether }
            val network = routeLearningNetwork
            val core = currentAether
            val probeTimeout = if (core != null) AETHER_CONNECTION_TEST_TIMEOUT_MS else QUICK_CONNECTION_TEST_TIMEOUT_MS
            var measuredDelay = -1L
            measureConnectionResults(
                measureDelay = {
                    if (afterScheduledSwitch) {
                        withTimeoutOrNull(QUICK_CONNECTION_TEST_TIMEOUT_MS.toLong()) { measureCurrentDelay() }
                            ?: ConnectionTestResult(delayMillis = -1L)
                    } else measureCurrentDelay(timeoutMs = probeTimeout)
                },
                measureEndpoint = {
                    if (afterScheduledSwitch) null else SpeedtestManager.getRemoteIPInfo(
                        timeoutMs = minOf(probeTimeout, EXIT_IP_TEST_TIMEOUT_MS),
                    )
                },
                countryForIp = { ip ->
                    OfflineIpCountry.find(service, ip).also { country ->
                        if (BuildConfig.DEBUG) {
                            LogUtil.i(AppConfig.TAG, "Connection test: offline country=${country ?: "unavailable"}")
                        }
                    }
                },
            ) { result ->
                withContext(Dispatchers.Main.immediate) {
                    if (isRunning() && !isReloading && getService() === service &&
                        aetherGeneration.get() == generation && currentConfig === testedProfile && currentAether === core
                    ) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                        LogUtil.i(AppConfig.TAG, "Connection test: result after $elapsed ms, delayReady=${!result.delayPending}, ipReady=${result.ipAddress != null}")
                        if (afterScheduledSwitch) {
                            LogUtil.i(AppConfig.TAG, "Scheduled route: post-switch probe passed=${result.delayMillis >= 0}, elapsed=${elapsed}ms")
                        }
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, result.copy(isAether = isAether), requestId)
                        if (!result.delayPending && result.delayMillis >= 0) measuredDelay = result.delayMillis
                    } else {
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    }
                }
            }
            if (measuredDelay >= 0 && route != null && core != null &&
                ownsRoute(service, generation, network) && AetherCoreManager.routeSnapshot() == route
            ) {
                val delay = measuredDelay.coerceAtLeast(1L)
                if (BuildConfig.DEBUG) withContext(Dispatchers.Main.immediate) {
                    if (ownsRoute(service, generation, network)) {
                        publishRouteDiagnostics(service, (routeDiagnostics ?: AetherRouteDiagnostics()).copy(
                            source = route.source, outcome = Outcome.PASSED, verifiedMillis = delay,
                        ))
                    }
                }
                val candidate = route.candidate
                if (candidate != null && network != null && ownsRoute(service, generation, network)) {
                    if (testedGuid != null && testedProfile?.aetherCommand.isNullOrBlank()) {
                        AetherRouteHistory.forProfileNetwork(service, network, testedGuid, core.arguments)
                            ?.recordSuccess(candidate, delay)
                    }
                    AetherNetworkMemory.cached(service, network)?.let { identity ->
                        if (ownsRoute(service, generation, network)) {
                            val transport = AetherCoreManager.masqueTransportOf(core.arguments)
                            AetherRouteHistory.forNetwork(identity.asn, core.protocol, transport)?.recordSuccess(candidate, delay)
                        }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    private suspend fun measureCurrentDelay(
        quick: Boolean = true,
        timeoutMs: Int = QUICK_CONNECTION_TEST_TIMEOUT_MS,
    ): ConnectionTestResult {
        val proxyPort = if (quick &&
            currentConfig?.configType != EConfigType.CUSTOM && SettingsManager.isLocalProxyKept()
        ) {
            SettingsManager.getHttpPort().takeIf { it in 1..65535 }
        } else null
        val primary = SettingsManager.getDelayTestUrl()
        val fallback = SettingsManager.getDelayTestUrl(true)
        if (proxyPort != null) {
            val username = SettingsManager.getSocksUsername()
            val password = SettingsManager.getSocksPassword()
            val urls = listOf(primary, fallback, AppConfig.DELAY_TEST_URL_CLOUDFLARE).distinct()
            val delay = firstSuccessfulConnectionDelay(urls) { url ->
                try {
                    HttpUtil.measureLocalProxyDelay(
                        UrlContentRequest(
                            url = url, timeout = timeoutMs, httpPort = proxyPort,
                            proxyUsername = username, proxyPassword = password,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "Connection test: local proxy probe failed", HttpUtil.privateDownloadError(error))
                    -1L
                }
            }
            return ConnectionTestResult(delayMillis = delay)
        }

        for (url in listOf(primary, fallback).distinct()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            try {
                val delay = coreController.measureDelay(url)
                if (delay >= 0) return ConnectionTestResult(delayMillis = delay)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Connection test: core probe failed", HttpUtil.privateDownloadError(error))
            }
        }
        return ConnectionTestResult(delayMillis = -1L)
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            // Connection-owner lookup is absent on Android 9. Remove the guard when minSdk reaches 29.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    // A client that gets no acknowledgement takes the service for gone: the daemon
                    // cannot report its own death, so silence is the only sign of it.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    if (isServiceRunning()) {
                        val service = serviceControl.getService()
                        val warmingUp = isAetherWarmingUp()
                        val profile = if (warmingUp) null else connectedProfile(service)
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, profile ?: "")
                        if (warmingUp) {
                            MessageHelper.sendMsg2UI(
                                service,
                                AppConfig.MSG_STATE_CONNECTING,
                                service.getString(R.string.aether_core_connecting)
                            )
                        }
                        routeDiagnostics?.let {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_AETHER_ROUTE_DIAGNOSTICS, it)
                        }
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Default).launch {
                        try {
                            serviceControl.stopService()
                            delay(500L)
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MANAGED_RADAR_APPLY -> {
                    if (isRunning() && intent.getStringExtra("content") == currentProfileGuid) {
                        networkMonitor?.requestRecovery()
                    }
                }

                AppConfig.MSG_AETHER_ACTIVE_SNI -> {
                    val core = currentAether
                    if (isOrderedBroadcast && core != null && isRunning() && !isReloading && !isAetherWarmingUp() &&
                        routeSwitchGeneration == null && intent.getStringExtra("content") == currentProfileGuid
                    ) {
                        val arguments = AetherCoreManager.activeRoute(core).arguments
                        val index = arguments.lastIndexOf("--masque-sni")
                        if (index >= 0) arguments.getOrNull(index + 1)?.let {
                            resultData = it
                            resultCode = Activity.RESULT_OK
                        }
                    }
                }

                AppConfig.MSG_AETHER_ACTIVE_ENDPOINT -> {
                    val guid = intent.getStringExtra("content")
                    val core = currentAether
                    if (isOrderedBroadcast && guid != null && guid == currentProfileGuid && core != null) {
                        val route = when {
                            routeSwitchGeneration != null -> routeSwitchPreviousEndpoint
                            isRunning() && !isReloading && !isAetherWarmingUp() ->
                                AetherCoreManager.routeSnapshot()?.candidate
                                    ?: AetherRouteHistory.candidateOf(AetherCoreManager.activeRoute(core).arguments)
                            else -> null
                        }
                        if (route != null) {
                            resultData = AetherScanner.encode(route)
                            resultCode = Activity.RESULT_OK
                        }
                    }
                }

                AppConfig.MSG_AETHER_REFRESH_NOW, AppConfig.MSG_AETHER_CARD_REFRESH -> {
                    val card = intent.getIntExtra("key", 0) == AppConfig.MSG_AETHER_CARD_REFRESH
                    val cardGuid = if (card) intent.getStringExtra("content") else null
                    if (aetherRefreshJob?.isActive == true && isRunning() && !isReloading &&
                        (!card || cardGuid != null && cardGuid == currentProfileGuid) &&
                        immediateRouteRefresh.compareAndSet(
                            null, ImmediateRouteRefresh(
                                SystemClock.elapsedRealtime() + AetherSpeedSettings.superTurbo.cycleTimeoutMs, cardGuid,
                            ),
                        )
                    ) {
                        NotificationManager.setRouteRefreshBusy(true)
                    } else if (card) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_AETHER_CARD_REFRESH_RESULT, false)
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
