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
import com.v2ray.ang.handler.isManagedProWebSocket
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
import com.v2ray.ang.handler.DecoyDailyQuota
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.firstOrNull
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

    @Volatile private var sessionStartedAtMs = 0L
    @Volatile private var exitSession: ManagedExits.Session? = null



    @Volatile private var directExitFallbackGuid: String? = null
    private const val AETHER_WARM_UP_MS = 30_000L
    private const val QUICK_CONNECTION_TEST_TIMEOUT_MS = 2_500
    private const val AETHER_CONNECTION_TEST_TIMEOUT_MS = 9_000
    private const val EXIT_IP_TEST_TIMEOUT_MS = 6_000
    private val xrayReloadEpoch = AtomicLong()

    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private data class QuotaSession(val scope: String, val key: String, val tags: Set<String>)

    private var quotaSession: QuotaSession? = null // Guarded by coreController.
    private val quotaSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    @Volatile private var quotaWatch: Job? = null

    @Volatile private var currentConfig: ProfileItem? = null
    @Volatile private var currentProfileGuid: String? = null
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
    @Volatile private var aetherRefreshJob: Job? = null
    @Volatile private var aetherTunnelRecoveryJob: Job? = null
    private var instagramDiagnosticJob: Job? = null
    private val aetherSwitchMutex = Mutex()
    private data class RadarRequest(
        val guid: String, val mode: com.v2ray.ang.enums.AetherScanMode, val ipv6: Boolean,
        val id: String?, val expires: Long = SystemClock.elapsedRealtime() + 15_000L,
    ) {
        fun finish(service: Service, outcome: String, saved: List<String> = emptyList()) {
            VpnDiagnosticJournal.recordOperational("radar_request id=$id outcome=$outcome saved=${saved.size}")
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MANAGED_RADAR_RESULT, saved.joinToString("\n"), id)
        }
    }
    private val pendingRadar = java.util.concurrent.atomic.AtomicReference<RadarRequest?>()
    private val wakeSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val pendingPanelRoute = java.util.concurrent.atomic.AtomicReference<String?>()
    private val healBudget = InstagramDiagnostics.HealBudget()
    private const val INSTAGRAM_TLS_RESTART_PREFIX = "instagram_tls:"
    private data class SilentTlsRestart(val guid: String, val expiresAt: Long)
    @Volatile private var silentTlsRestart: SilentTlsRestart? = null
    private fun silentTlsRestartFor(guid: String?): SilentTlsRestart? = silentTlsRestart?.takeIf {
        it.guid == guid && SystemClock.elapsedRealtime() < it.expiresAt
    }
    private val healReconnectHistoryKey = "aether_heal_reconnect_history"
    @Volatile private var healJob: Job? = null
    private val pendingAetherHandover = java.util.concurrent.atomic.AtomicReference<Pair<NetworkMonitor, Long>?>()
    private data class ImmediateRouteRefresh(val deadlineMs: Long, val cardGuid: String?)
    private val requestLiveSwitch = java.util.concurrent.atomic.AtomicBoolean()
    private val immediateRouteRefresh = java.util.concurrent.atomic.AtomicReference<ImmediateRouteRefresh?>()
    private var aetherIdentityJob: Job? = null
    @Volatile private var routeLearningNetwork: Network? = null
    @Volatile private var routeDiagnostics: AetherRouteDiagnostics? = null
    private var subscriptionRecoveryJob: Job? = null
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
        if (networkMonitor == null) startNetworkMonitor(service)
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
        ManagedExits.markActive(null)
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid)?.let(ManagedConnectionPolicy::effectiveProfile)
            ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val outroleLab = BuildConfig.DEBUG && service is CoreVpnService && config.configType == EConfigType.AETHER &&
            CoreConfigContextBuilder.resolveAetherOutrole(
                com.v2ray.ang.dto.entities.ProfileEntry(guid, config), SettingsManager::findProfileEntryViaRemarks,
            ).first?.profile?.serverPort?.toIntOrNull() == OutroleLabProbe.PORT
        if (!isReload) {
            directExitFallbackGuid = null
            sessionStartedAtMs = SystemClock.elapsedRealtime()
        }
        if (!isReload || exitSession?.guid != guid || exitSession?.plan?.network != AetherRouteRefresh.directNetwork(service)) {
            exitSession = ManagedExits.connectionPlan(service, guid, config)?.let { ManagedExits.Session(guid, it) }
            directExitFallbackGuid = null
        }
        val session = exitSession
        fun buildConfig() = CoreConfigManager.getV2rayConfig(service, guid, outroleLab = outroleLab,
            directAether = directExitFallbackGuid == guid || (session != null && session.node == null),
            managedExit = session?.node?.profile)
        var result = buildConfig()
        while (!result.status && session != null && !session.plan.pinned && session.node != null && goesOn()) {
            session.advance()
            result = buildConfig()
        }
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
        // When public proxy access is disabled keep a private loopback-only HTTP inbound on this core.
        val configured = result.aetherCore
        val needsProbe = service is CoreVpnService && config.configType == EConfigType.AETHER && configured != null
        val privatePort = if (needsProbe && !SettingsManager.isLocalProxyKept()) Utils.findRandomFreePort() else null
        val runtimeContent = if (privatePort == null) result.content else {
            val json = org.json.JSONObject(result.content)
            json.getJSONArray("inbounds").put(org.json.JSONObject()
                .put("tag", "socks").put("protocol", "http").put("listen", AppConfig.LOOPBACK)
                .put("port", privatePort).put("settings", org.json.JSONObject()))
            json.toString()
        }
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
            AetherCoreManager.refusalOf(aether, runtimeContent)?.let { refusal ->
                refuseAether(service, guid, isReload, refusal.reason) { service.getString(refusal.message, refusal.argument) }
            }
        }
        // A reload still has the previous session's core; it ends before Xray starts again. The new core,
        // if any, starts once Xray listens, see launchNativeCore.
        AetherCoreManager.stop()
        if (aether != null) {
            checkAetherPorts(service, guid, aether, runtimeContent, isReload)
            // The check can take seconds. A reload starts Xray again only while the monitor that asked for it is
            // still the service's (the handover rule of NetworkMonitor): a stop that came meanwhile owns what follows.
            if (!goesOn()) return false
        }

        try {
            activeProxyPort = if (needsProbe) privatePort ?: SettingsManager.getHttpPort() else null
            launchNativeCore(service, guid, config, configured, retained, runtimeContent, vpnInterface, isReload)
        } catch (e: Exception) {
            if (!isReload) {
                AetherRouteRefresh.daemonMonitor = null
                networkMonitor?.unregister()
                networkMonitor = null
                cancelAetherWarmUp()
            }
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
        val quota = managedDecoyQuota(config, content)
        if (quota != null && DecoyDailyQuota.reachedLocally(quota.scope)) {
            throw StartFailure(service.getString(R.string.decoy_daily_reached))
        }
        val coreContent = if (quota != null) enableQuotaStats(content) else content
        synchronized(coreController) {
            coreController.startLoop(coreContent, tunFd)
            check(isRunning()) { "Core failed to start" }
            currentCoreContent = coreContent
            quotaSession = quota
        }
        watchDecoyQuota(service, quota, generation)
        val routeNetwork = if (supportsScheduledRoute(service, config, aether)) debugReportUplink(service) else null

        // The Aether core dials out through an inbound of Xray, which listens once the start returns, so
        // the core starts after it rather than spending its first dials on a port nobody listens on yet.
        if (aether != null) {
            // The tests were told to stop as this start began; the session's core waits for their cores to be gone.
            aetherExitHandled = false
            if (retained != null) {
                LogUtil.i(AppConfig.TAG, "Aether: reloading with the confirmed refreshed route")
            }
            val monitorRoutes = supportsScheduledRoute(service, config, aether) &&
                AetherNetworkMemory.endpointReportingEnabled()
            val onRejected: ((List<String>, AetherStartupFailure) -> Unit)? = if (monitorRoutes) { args, reason ->
                val route = AetherRouteHistory.candidateOf(args)
                val sni = AetherCoreManager.valueAfter(args, "--masque-sni")
                if (route != null && sni != null && route.transport == com.v2ray.ang.enums.AetherTransport.HTTP2) {
                    aetherScope.launch {
                        val uplink = routeNetwork ?: debugReportUplink(service)
                        if (uplink != null && ownsRoute(service, generation, null)) {
                            reportEndpointObservation(service, uplink, config, route, sni, null, reason)
                        }
                    }
                }
            } else null
            AetherCoreManager.start(
                service, aether, afterProbes = !isReload,
                profileGuid = guid.takeIf { config.configType == EConfigType.AETHER && config.aetherCommand.isNullOrBlank() },
                keysDir = retained?.keys,
                directNetwork = routeNetwork,
                labUnderlay = labUnderlay(service, aether),
                useNetworkDefaults = !isReload || retained == null,
                seamlessRoutes = supportsScheduledRoute(service, config, aether),
                currentUplink = { debugReportUplink(service) },
                onRouteRejected = onRejected,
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
            // Capture the actual owner in the warm-up job, including silent restarts.
            if (!isReload) startNetworkMonitor(service)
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
        if (silentTlsRestartFor(guid) == null) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_RUNNING, "")
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_CONNECTING, connecting)
            NotificationManager.setStatusLine(connecting)
        }
        val startingCore = currentAether
        val owner = networkMonitor
        publishRouteDiagnostics(service, AetherRouteDiagnostics())
        aetherWarmUpJob = aetherScope.launch {
            var listening = false
            while (isActive && !listening && AetherCoreManager.isRunning) {
                val core = startingCore
                val waitStart = SystemClock.elapsedRealtime()
                listening = AetherCoreManager.awaitListening(
                    when {
                        exitSession?.node != null -> 10_000L
                        core?.exit?.let { it.node != null || it.embeddedNode != null } == true -> 15_000L
                        else -> AETHER_WARM_UP_MS
                    },
                )
                if (!listening && exitSession?.plan?.pinned == true) {
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == aetherGeneration.get() && currentProfileGuid == guid && isRunning()) {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE,
                                service.getString(R.string.toast_services_failure))
                            stopWithDiagnosticReason(serviceControl?.get(), "pinned_exit_timeout")
                        }
                    }
                    return@launch
                }
                if (!listening && withContext(Dispatchers.Main.immediate) { retryNextExit(guid, generation, "timeout") }) return@launch
                VpnDiagnosticJournal.recordOperational("warmup_listener ready=$listening wait_ms=${SystemClock.elapsedRealtime() - waitStart}")
                // Preserve the original cold-connect window; only recovery attempts are bounded.
                if (!listening && SmartRecoveryBudget.boundsWarmUp(core?.smartSelection == true, isReload) && owner != null) {
                    ContextCompat.getMainExecutor(service).execute {
                        if (networkMonitor !== owner || currentAether !== core || generation != aetherGeneration.get() || aetherExitHandled || !isRunning()) return@execute
                        if ((!owner.hasUpstream || smartRecoveryBudget.claimAttempt()) && owner.requestRecovery()) {
                            aetherExitHandled = true
                            return@execute
                        }
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, service.getString(R.string.toast_services_failure))
                        stopWithDiagnosticReason(serviceControl?.get(), "aether_warmup_failed")
                    }
                    return@launch
                }
            }
            val core = startingCore
            val session = exitSession
            // Service readiness follows the listener. The first live social sample runs after announcement.
            if (listening && core != null && ownsRoute(service, generation, null) &&
                !(service is CoreVpnService && InstagramDiagnostics.enabled(InstagramDiagnostics.AUTO_HEAL_TRIGGER)) &&
                AetherNetworkMemory.endpointReportingEnabled()) {
                val snapshot = AetherCoreManager.routeSnapshot()
                val profile = currentConfig
                val route = snapshot?.candidate
                val sni = snapshot?.sni
                if (profile != null && supportsScheduledRoute(service, profile, core) &&
                    route?.transport == com.v2ray.ang.enums.AetherTransport.HTTP2 && sni != null) {
                    aetherScope.launch {
                        val uplink = network ?: debugReportUplink(service) ?: run {
                            LogUtil.i(AppConfig.TAG, "Endpoint monitoring: no physical network")
                            return@launch
                        }
                        val delayMs = AetherRouteRefresh.probeLiveTraffic(
                            service, profile, core.port, AetherRouteRefresh.Companion.Trace("endpoint-monitor"),
                        )
                        if (ownsRoute(service, generation, null) && AetherCoreManager.routeSnapshot() == snapshot) {
                            reportEndpointObservation(service, uplink, profile, route, sni, delayMs)
                        }
                    }
                } else LogUtil.i(AppConfig.TAG, "Endpoint monitoring: no eligible active MASQUE/H2 route")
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
                    val learnedNetwork = network ?: debugReportUplink(service)
                    routeLearningNetwork = learnedNetwork
                    if (core != null && learnedNetwork != null) {
                        val snapshot = AetherCoreManager.routeSnapshot()
                        val route = snapshot?.candidate
                        aetherIdentityJob = aetherScope.launch {
                            val identity = AetherNetworkMemory.identify(service, learnedNetwork) ?: return@launch
                            withContext(Dispatchers.Main.immediate) {
                                if (ownsRoute(service, generation, learnedNetwork)) {
                                    routeDiagnostics?.let { publishRouteDiagnostics(service, it.withNetwork(identity)) }
                                }
                            }
                            if (snapshot != null && route != null && ownsRoute(service, generation, learnedNetwork) &&
                                AetherCoreManager.routeSnapshot() == snapshot
                            ) {
                                AetherRouteHistory.forNetwork(
                                    identity.asn, core.protocol, AetherCoreManager.masqueTransportOf(core.arguments),
                                )?.recordSuccess(route.copy(masqueSni = snapshot.sni),
                                    (SystemClock.elapsedRealtime() - snapshot.startedAt).coerceAtLeast(1L))
                            }
                        }
                    }
                    AetherCoreManager.routeSnapshot()?.let { route ->
                        publishRouteDiagnostics(service, (routeDiagnostics ?: AetherRouteDiagnostics()).copy(source = route.source))
                    }
                    startSmartHealthWatch(service, guid)
                    startRouteRefresh(service, guid)
                    startInstagramDiagnostics(service, generation)
                }
            }
        }
    }

    private fun debugReportUplink(service: Service): Network? =
        if (networkMonitor != null) networkMonitor?.currentUpstream else AetherRouteRefresh.directNetwork(service)

    private fun labUnderlay(service: Service, core: AetherCore): Network? {
        if (!BuildConfig.DEBUG || !core.labDirectH2 || service !is CoreVpnService) return null
        val manager = service.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        fun eligible(network: Network): Boolean {
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        // The VPN can already be the Android default before its new monitor receives the first callback.
        return debugReportUplink(service)?.takeIf(::eligible)
            ?: manager.allNetworks.filter(::eligible).singleOrNull()
    }

    private suspend fun reportEndpointObservation(
        service: Service, network: Network, profile: ProfileItem, route: AetherScanResult, sni: String, readyMs: Long?,
        failure: AetherStartupFailure? = null,
    ) {
        val group = profile.subscriptionId.orEmpty()
        val token = ProSubscriptionStore.tokenFor(group)
        val freeProfile = group.isEmpty() || group == AppConfig.DEFAULT_SUBSCRIPTION_ID ||
            group == AppConfig.ANDROMEDA_SUBSCRIPTION_ID
        if (!freeProfile && token == null) {
            LogUtil.i(AppConfig.TAG, "Endpoint monitoring: profile is outside Free or authenticated Pro")
            return
        }
        try {
            if (debugReportUplink(service) != network || getService() !== service ||
                !AetherNetworkMemory.endpointReportingEnabled()) {
                LogUtil.i(AppConfig.TAG, "Endpoint monitoring: reporting disabled or physical network changed")
                return
            }
            val payload = org.json.JSONObject()
                .put("endpoint", route.endpoint.host).put("port", route.endpoint.port)
                .put("sni", sni).put("ok", readyMs != null).put("elapsed", readyMs)
            if (failure != null) payload.put("failureReason", failure.code)
            val delivered = withTimeoutOrNull(8_000L) {
                ControlPanelRepository(service, network).reportEndpoint(payload, token)
                true
            } ?: false
            LogUtil.i(AppConfig.TAG, if (delivered) "Endpoint monitoring: report accepted" else "Endpoint monitoring: upload timed out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Endpoint report failed, mode=${service.javaClass.simpleName}, group=$group",
                HttpUtil.privateDownloadError(error))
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
            (network == null || debugReportUplink(service) == network)

    private fun announceStartSuccess(service: Service) {
        ManagedExits.markActive(exitSession)
        val quietRestart = silentTlsRestartFor(currentProfileGuid)
        if (quietRestart != null) silentTlsRestart = null
        val event = if (quietRestart != null) AppConfig.MSG_STATE_RUNNING else AppConfig.MSG_STATE_START_SUCCESS
        MessageHelper.sendMsg2UI(service, event, connectedProfile(service) ?: "")
        if (quietRestart != null) {
            val generation = aetherGeneration.get()
            aetherScope.launch {
                withContext(Dispatchers.Main.immediate) {
                    if (ownsRoute(service, generation, null)) {
                        VpnDiagnosticJournal.recordOperational("instagram_tls_restart_ping generation=$generation")
                        measureV2rayDelay(java.util.UUID.randomUUID().toString(), afterTlsRestart = true)
                    }
                }
            }
        }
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
            managedProWebSocket = profile.isManagedProWebSocket(),
        )
    }

    private fun supportsScheduledRoute(service: Service, profile: ProfileItem, core: AetherCore?): Boolean =
        service is com.v2ray.ang.service.CoreVpnService && profile.configType == EConfigType.AETHER &&
            profile.aetherCommand.isNullOrBlank() && core != null &&
            AetherCoreManager.torModeOf(core.arguments) == com.v2ray.ang.enums.AetherTor.OFF &&
            AetherCoreManager.psiphonModeOf(core.arguments) == com.v2ray.ang.enums.AetherPsiphon.OFF

    private fun ProfileItem.canUseAutomaticRouteRepair(): Boolean =
        configType == EConfigType.AETHER && aetherCommand.isNullOrBlank()

    private fun ProfileItem.supportsSessionRepair(): Boolean =
        configType == EConfigType.AETHER && aetherCommand.isNullOrBlank() &&
            AetherCoreManager.supportsLiveSwitch() &&
            InstagramDiagnostics.enabled(InstagramDiagnostics.AUTO_HEAL_TRIGGER) &&
            InstagramDiagnostics.enabled(InstagramDiagnostics.HEAL_LADDER)

    private fun isAetherWarmingUp(): Boolean = aetherWarmUpJob?.isActive == true

    private fun cancelAetherWarmUp() {
        aetherIdentityJob?.cancel()
        aetherIdentityJob = null
        routeLearningNetwork = null
        subscriptionRecoveryJob?.cancel()
        subscriptionRecoveryJob = null
        aetherRefreshJob?.cancel()
        aetherRefreshJob = null
        aetherTunnelRecoveryJob?.cancel()
        aetherTunnelRecoveryJob = null
        instagramDiagnosticJob?.cancel()
        instagramDiagnosticJob = null
        pendingAetherHandover.set(null)
        immediateRouteRefresh.set(null)
        pendingPanelRoute.set(null)
        pendingRadar.getAndSet(null)?.let { request -> getService()?.let { request.finish(it, "cancelled") } }
        requestLiveSwitch.set(false)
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
                if (target == null || owner == null || !owner.hasUpstream || !isRunning() || isReloading ||
                    isAetherWarmingUp() || pendingAetherHandover.get() != null
                ) {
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
                            owner.hasUpstream && isRunning() && !isReloading &&
                            pendingAetherHandover.get() == null && owner.requestRecovery()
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
                if (isReloading || !owner.hasUpstream || AetherRouteRefresh.effective(currentConfig?.subscriptionId.orEmpty()).enabled ||
                    pendingAetherHandover.get() != null
                ) continue
                val profile = currentConfig ?: continue
                if (profile.supportsSessionRepair()) continue
                val healthy = try {
                    activeRouteResponds(service, profile, core, AetherRouteRefresh.Companion.Trace("smart-health")) ?: continue
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "Smart selection health check failed, mode=${service.javaClass.simpleName}, guid=$guid",
                        HttpUtil.privateDownloadError(error))
                    false
                }
                val recoveryScheduled = withContext(Dispatchers.Main) {
                    networkMonitor === owner && generation == aetherGeneration.get() && currentAether === core &&
                        owner.hasUpstream && isRunning() && !isReloading && pendingAetherHandover.get() == null &&
                        smartRecoveryBudget.observe(healthy) &&
                        smartRecoveryBudget.claimAttempt() && owner.requestRecovery()
                }
                if (recoveryScheduled) return@launch
            }
        }
    }

    private fun startRouteRefresh(service: Service, guid: String) {
        aetherRefreshJob?.cancel()
        aetherTunnelRecoveryJob?.cancel()
        val profile = currentConfig ?: return
        if (!supportsScheduledRoute(service, profile, currentAether)) return
        NotificationManager.setRouteRefreshAvailable(true)
        watchTunnelRecovery(service, guid)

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
            if (savedBeforeRefresh != null && startupRoute != null && configuredRoute?.endpoint != startupRoute.endpoint &&
                currentProfileGuid == guid && currentConfig === profile && ownsRoute(service, startupGeneration, null)
            ) {
                val resolved = startupRoute.copy(
                    masqueSni = AetherCoreManager.routeSnapshot()?.sni ?: savedBeforeRefresh.aetherTestedMasqueSni,
                    masqueSniRevision = savedBeforeRefresh.aetherTestedMasqueSniRevision,
                    sharedMasqueSni = savedBeforeRefresh.aetherSharedMasqueSni,
                    candidates = (listOf(AetherScanner.encode(startupRoute)) +
                        savedBeforeRefresh.aetherEndpoints.orEmpty().filterNotNull()).distinct(),
                )
                val updated = savedBeforeRefresh.copy().also { AetherScanner.applyScan(it, resolved) }
                val saved = MmkvManager.updateAetherEndpoint(guid, savedBeforeRefresh, updated)
                LogUtil.i(AppConfig.TAG, "Aether: persisted first working endpoint, guid=$guid saved=$saved")
            }
            var attempted: Triple<AetherRouteRefresh, Long, android.net.Network>? = null
            val group = profile.subscriptionId.orEmpty()
            var managed = ManagedConnectionPolicy.read(group)
            var nextPolicyPoll = 0L
            var radarPollIndex = 0
            fun schedule() = AetherRouteRefresh.effective(group)
            fun speedSettings() = AetherSpeedSettings.read().let { local -> managed?.let { it.speed(it.speed(local), "auto") } ?: local }
            while (isActive && isRunning()) {
                val network = debugReportUplink(service)
                if (network != null && !isReloading && !isAetherWarmingUp() && immediateRouteRefresh.get() == null &&
                    pendingRadar.get() != null && !aetherSwitchMutex.isLocked) {
                    val radar = pendingRadar.getAndSet(null) ?: continue
                    if (radar.guid != guid || SystemClock.elapsedRealtime() >= radar.expires) {
                        radar.finish(service, "expired_or_changed")
                        continue
                    }
                    val expected = currentAether
                    try {
                        NotificationManager.setRouteRefreshBusy(true)
                        val targets = MmkvManager.decodeAllServerList().sortedBy { it != guid }
                        val work = com.v2ray.ang.ui.main.QuickAetherProfile(service, allowVpnDisconnect = false)
                        val result = work.refreshManagedRadar(targets, radar.mode, radar.ipv6) { route, ids ->
                            applyRadarWinner(service, guid, network, expected, route, ids)
                        }
                        if (currentProfileGuid == guid && debugReportUplink(service) == network) {
                            radar.finish(service, if (result.guids.isEmpty()) "no_update" else "saved", result.guids)
                        } else radar.finish(service, "context_changed")
                    } catch (cancelled: CancellationException) {
                        radar.finish(service, "cancelled")
                        throw cancelled
                    } catch (error: Exception) {
                        radar.finish(service, "failed_${error.javaClass.simpleName}")
                    } finally {
                        if (immediateRouteRefresh.get() == null) NotificationManager.setRouteRefreshBusy(false)
                    }
                    continue
                }
                if (pendingPanelRoute.get() == null && network != null && SystemClock.elapsedRealtime() >= nextPolicyPoll && immediateRouteRefresh.get() == null) {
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
                                debugReportUplink(service) != network
                            ) break
                            val targets = if (radar.global) MmkvManager.decodeAllServerList()
                                else MmkvManager.decodeServerList(targetGroup)
                            if (targets.isNotEmpty()) radar.runPending(targetGroup) {
                                val work = com.v2ray.ang.ui.main.QuickAetherProfile(service, allowVpnDisconnect = false)
                                val expected = currentAether
                                val targetSchedule = AetherRouteRefresh.effective(targetGroup)
                                val result = work.refreshManagedRadar(targets.sortedBy { it != guid }, radar.mode, targetSchedule.ipv6Only) { route, ids ->
                                    applyRadarWinner(service, guid, network, expected, route, ids)
                                }
                                if (result.guids.isNotEmpty() && getService() === service) {
                                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MANAGED_RADAR_RESULT, result.guids.joinToString("\n"))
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
                val active = currentAether
                val speed = speedSettings().forRouteHealth()
                val validationMs = managed?.number("refreshValidationSeconds", 1..86400)?.times(1000L) ?: 14_000L
                if (active != null && network != null && !isReloading && !isAetherWarmingUp() &&
                    immediateRouteRefresh.get() == null && pendingPanelRoute.get() == guid &&
                    AetherCoreManager.supportsLiveSwitch() && aetherSwitchMutex.tryLock()) {
                    try {
                        pendingPanelRoute.getAndSet(null)
                        val saved = MmkvManager.decodeServerConfig(guid) ?: continue
                        val args = AetherCoreManager.buildArguments(ManagedConnectionPolicy.effectiveProfile(saved), active.port)
                        val route = AetherRouteHistory.candidateOf(args) ?: continue
                        val pinned = AetherRouteHistory.argumentsWithCandidate(AetherCoreManager.activeRoute(active).arguments, route)
                            ?: continue
                        val sni = ManagedConnectionPolicy.effectiveManualMasqueSni(saved)
                            ?: AetherNetworkMemory.cached(service, network)?.let { AetherNetworkMemory.panelSni(service, network, it.asn) }
                            ?: AetherCoreManager.valueAfter(args, "--masque-sni")
                        val core = active.copy(arguments = AetherNetworkMemory.withPanelSni(pinned, sni), alternatives = emptyList())
                        val chosen = AetherRouteRefresh.Companion.Prepared(core,
                            currentAetherKeys ?: AetherIdentityManager.workDir(service), route.copy(masqueSni = sni))
                        switchScheduledRoute(service, guid, chosen, network, AetherRouteRefresh.Companion.Trace("panel"),
                            null, validationMs, persist = false) {
                            currentAether === active && currentProfileGuid == guid && !isReloading &&
                                debugReportUplink(service) == network && isRunning()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        VpnDiagnosticJournal.recordOperational("panel_apply failed=${error.javaClass.simpleName}")
                    } finally {
                        aetherSwitchMutex.unlock()
                    }
                    continue
                }
                val request = immediateRouteRefresh.get()
                val notificationDeadline = request?.deadlineMs ?: 0L
                val notificationRefresh = request != null
                val cardRefresh = request?.cardGuid != null
                val managedTest = managed?.takeIf {
                    !notificationRefresh && it.pendingTest && network != null && active != null && !isReloading
                }
                if (notificationRefresh || managedTest != null) {
                    if (aetherSwitchMutex.isLocked) {
                        delay(250L)
                        continue
                    }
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
                                debugReportUplink(service) == network && isRunning() &&
                                pendingAetherHandover.get() == null && !isReloading && schedule().ipv6Only == settings.ipv6Only &&
                                (notificationRefresh || speedSettings().forRouteHealth() == speed)
                            val refreshSpeed = if (notificationRefresh) {
                                (managed?.speed(AetherSpeedSettings.quickScanDefaults, if (cardRefresh) "card" else "notification")
                                    ?: AetherSpeedSettings.quickScanDefaults).forSuperTurbo()
                                    .forRouteHealth(firstValidPing = true)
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
                                canMeasure = ::stillCurrent,
                            )
                            if (candidate != null && AetherCoreManager.supportsLiveSwitch() && stillCurrent()) {
                                aetherSwitchMutex.withLock {
                                    if (stillCurrent()) switchScheduledRoute(service, guid, candidate, network, trace,
                                        deadlineMs = notificationDeadline.takeIf { notificationRefresh },
                                        validationCapMs = validationMs,
                                        canSwitch = ::stillCurrent)
                                }
                            } else if (notificationRefresh) {
                                trace.log("notification_kept reason=no_replacement_within_scan_budget")
                            }
                            if (getService() === service && debugReportUplink(service) == network && isRunning()) {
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
                val liveNetwork = debugReportUplink(service)
                val due = settings.nextDue(now - 30_000L)
                val scheduled = (settings.enabled || settings.debugDueMs == due && BuildConfig.DEBUG) &&
                    due <= now && attempted != Triple(settings, due, liveNetwork)
                if ((!requestLiveSwitch.get() && !scheduled) || active == null || liveNetwork == null || isAetherWarmingUp() ||
                    isReloading || pendingAetherHandover.get() != null || !AetherCoreManager.supportsLiveSwitch()
                ) {
                    delay(1_000L)
                    continue
                }
                if (aetherSwitchMutex.isLocked) {
                    delay(500L)
                    continue
                }
                val manual = requestLiveSwitch.getAndSet(false)
                if (scheduled && !manual) attempted = Triple(settings, due, liveNetwork)
                val budgetMs = if (manual) 30_000L else 60_000L
                val deadline = SystemClock.elapsedRealtime() + budgetMs
                val trace = AetherRouteRefresh.Companion.Trace(if (manual) "radar-live" else "scheduled-live")
                val generation = aetherGeneration.get()
                fun valid() = ownsRoute(service, generation, null) && currentProfileGuid == guid &&
                    currentAether === active && !isReloading && pendingAetherHandover.get() == null &&
                    debugReportUplink(service) == liveNetwork && immediateRouteRefresh.get() == null &&
                    !AetherCardRefreshGuard.active() && pendingRadar.get() == null && pendingPanelRoute.get() == null &&
                    (manual || schedule() == settings)
                if (manual) NotificationManager.setRouteRefreshBusy(true)
                try {
                    val original = MmkvManager.decodeServerConfig(guid) ?: continue
                    trace.log("live_switch_budget budget_ms=$budgetMs")
                    var applied = false
                    val switched = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                        val scanProfile = currentConfig ?: profile
                        val activeRoute = AetherCoreManager.activeRoute(active)
                        val candidates = if (manual) {
                            AetherRouteRefresh.liveRouteCandidates(
                                service, scanProfile, activeRoute, currentAetherKeys,
                                settings.ipv6Only, batchSize = 1, deadline = deadline, valid = ::valid,
                            )
                        } else {
                            AetherRouteRefresh.balanceLiveRoutes(
                                service, scanProfile, activeRoute, currentAetherKeys,
                                settings.ipv6Only, deadline - 6_000L, trace, ::valid,
                                AetherRouteHistory.forProfileNetwork(service, liveNetwork, guid, activeRoute.arguments),
                            ).asFlow()
                        }
                        candidates.firstOrNull { candidate ->
                            if (SystemClock.elapsedRealtime() >= deadline || !valid() ||
                                MmkvManager.decodeServerConfig(guid) != original
                            ) return@firstOrNull false
                            val updated = original.copy().also {
                                AetherScanner.applyScan(it, candidate.result)
                                // Keep the validated pool without changing the configured scan count.
                                if (!manual) it.aetherEndpoints = candidate.result.candidates
                            }
                            val live = AetherCoreManager.startLiveRoute(candidate.core, candidate.keys) ?: return@firstOrNull false
                            var committed = false
                            try {
                                val confirmedDelay = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                                    AetherRouteRefresh.confirmLiveRoute(service, currentConfig ?: profile, live, trace)
                                }
                                trace.log("live_final_probe route=${trace.routeId(candidate.result)} delay_ms=$confirmedDelay")
                                if (confirmedDelay == null) return@firstOrNull false
                                if (!aetherSwitchMutex.tryLock()) return@firstOrNull false
                                try {
                                    if (!valid() || !validateTrial(service, scanProfile, live, candidate.core, candidate.result, trace))
                                        return@firstOrNull false
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        if (SystemClock.elapsedRealtime() >= deadline ||
                                            !valid() || !AetherCoreManager.commitLiveRoute(
                                                live, candidate.core, candidate.result, reason = if (manual) "radar_manual" else "auto_refresh",
                                                allowNewCleanup = (currentConfig ?: profile).canUseAutomaticRouteRepair(),
                                            )
                                        ) return@withContext
                                        committed = true
                                        applied = true
                                        currentAether = candidate.core
                                        currentAetherKeys = candidate.keys
                                        MessageHelper.sendMsg2UI(
                                            service, AppConfig.MSG_AETHER_ROUTE_SWITCHED, AetherScanner.encode(candidate.result), guid,
                                        )
                                        withContext(Dispatchers.IO) {
                                            val saved = saveSharedLiveEndpoint(
                                                guid, original, updated, candidate.result, settings.ipv6Only, trace,
                                            ) { ownsRoute(service, generation, liveNetwork) && currentAether === candidate.core }
                                            trace.log("live_switch outcome=switched saved=$saved old_connections=draining")
                                            if (saved) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
                                        }
                                    }
                                } finally {
                                    if (!committed) AetherCoreManager.discardTrial(live)
                                    aetherSwitchMutex.unlock()
                                }
                                if (!committed) return@firstOrNull false
                                aetherScope.launch {
                                    val identity = AetherNetworkMemory.identify(service, liveNetwork) ?: return@launch
                                    if (ownsRoute(service, generation, liveNetwork) && currentAether === candidate.core) {
                                        AetherRouteHistory.forNetwork(
                                            identity.asn, candidate.core.protocol, AetherCoreManager.masqueTransportOf(candidate.core.arguments),
                                        )?.recordSuccess(candidate.result, confirmedDelay)
                                    }
                                }
                            } finally {
                                if (!committed) AetherCoreManager.discardTrial(live)
                            }
                            true
                        }
                    } != null
                    if (!switched && !applied) trace.log("live_switch outcome=kept reason=final_probe_failed_or_context_changed")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "Aether: live route refresh failed, guid=$guid", HttpUtil.privateDownloadError(error))
                } finally {
                    if (manual && immediateRouteRefresh.get() == null) NotificationManager.setRouteRefreshBusy(false)
                }
            }
        }
    }

    private fun watchTunnelRecovery(service: Service, guid: String) {
        aetherTunnelRecoveryJob = aetherScope.launch {
            var nextAttemptAt = 0L
            var nextHealthCheck = 0L
            var checkedRoute: Pair<Network, AetherCore>? = null
            var consecutiveFailures = 0
            while (isActive && getService() === service && isRunning()) {
                delay(1_000L)
                if (isReloading) continue
                val generation = aetherGeneration.get()
                val owner = networkMonitor ?: continue
                val network = owner.currentUpstream ?: continue
                val active = currentAether ?: continue
                val profile = currentConfig ?: continue
                val pending = pendingAetherHandover.get()
                val handover = pending?.takeIf { it.first === owner && it.second == generation }
                if (pending != null && handover == null) pendingAetherHandover.compareAndSet(pending, null)
                if (handover == null && !AetherCoreManager.liveBackendExited() && (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null)) {
                    consecutiveFailures = 0
                    continue
                }
                val monitorOwnsHealth = handover == null && profile.supportsSessionRepair() && !AetherCoreManager.liveBackendExited()
                if (handover == null && SystemClock.elapsedRealtime() < nextAttemptAt) continue
                if (aetherSwitchMutex.isLocked) continue
                val hint = AetherCoreManager.takeTunnelFailure()
                if (handover == null && service is CoreVpnService && profile.supportsSessionRepair() &&
                    service.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
                    AetherCoreManager.recentTunnelFailure()
                ) {
                    if (hint != null) wakeSignal.trySend(Unit)
                    continue
                }
                if (monitorOwnsHealth && hint == null) continue
                if (handover == null && hint != null && !AetherCoreManager.liveBackendExited()) {
                    delay(2_500L)
                    if (currentAether !== active || owner.currentUpstream != network || pendingAetherHandover.get() != null) continue
                }
                val now = SystemClock.elapsedRealtime()
                val route = network to active
                if (checkedRoute != route) {
                    checkedRoute = route
                    consecutiveFailures = 0
                    nextHealthCheck = now + 10_000L
                }
                if (handover == null && hint == null && !AetherCoreManager.liveBackendExited() && now < nextHealthCheck) continue
                val trace = AetherRouteRefresh.Companion.Trace(if (handover == null) "tunnel-recovery" else "network-handover")
                fun valid() = ownsRoute(service, generation, null) && networkMonitor === owner &&
                    owner.currentUpstream == network && currentProfileGuid == guid &&
                    currentConfig === profile && currentAether === active && !isReloading &&
                    pendingAetherHandover.get() === handover
                if (!valid() || !aetherSwitchMutex.tryLock()) continue
                try {
                    val handoverSni = if (handover != null && active.protocol.overMasque) {
                        val stored = MmkvManager.decodeServerConfig(guid) ?: profile
                        ManagedConnectionPolicy.effectiveManualMasqueSni(stored)
                            ?: withTimeoutOrNull(1_500L) { AetherNetworkMemory.identify(service, network) }?.let {
                                AetherNetworkMemory.panelSni(service, network, it.asn)
                                    ?: AetherCoreManager.valueAfter(configuredAether?.arguments.orEmpty(), "--masque-sni")
                                    ?: AppConfig.AETHER_MASQUE_SNI
                            }
                    } else null
                    if (!valid()) continue
                    val sniChanged = handoverSni != null && handoverSni !=
                        (AetherCoreManager.routeSnapshot()?.sni ?: AppConfig.AETHER_MASQUE_SNI)
                    val healthy = if (AetherCoreManager.liveBackendExited()) false
                        else activeRouteResponds(service, profile, active, trace)
                    if (!valid()) continue
                    if (healthy == null && !sniChanged) {
                        nextHealthCheck = SystemClock.elapsedRealtime() + 1_000L
                        trace.log("active_traffic_probe skipped=true reason=no_completed_request")
                        continue
                    }
                    consecutiveFailures = if (healthy == true) 0 else consecutiveFailures + 1
                    nextHealthCheck = SystemClock.elapsedRealtime() + if (healthy == true) 10_000L else 1_000L
                    if (healthy == true && !sniChanged) {
                        smartRecoveryBudget.reset()
                        if (handover != null) {
                            pendingAetherHandover.compareAndSet(handover, null)
                            trace.log("handover_outcome=kept reason=active_route_passed")
                        }
                        continue
                    }
                    if (!sniChanged && hint == null && !AetherCoreManager.liveBackendExited() && consecutiveFailures < 2) continue
                    if (handover == null && !AetherCoreManager.liveBackendExited() && !controlProbePassed(network)) {
                        trace.log("recovery_outcome=kept reason=underlay_unconfirmed")
                        continue
                    }
                    consecutiveFailures = 0
                    nextAttemptAt = SystemClock.elapsedRealtime() + 15_000L
                    trace.log("failure_detected mode=vpn reason=${hint ?: "consecutive_traffic_failures"}")
                    recoverTunnelRoute(service, guid, network, profile, active, trace, ::valid,
                        handover = handover != null, requestedSni = handoverSni.takeIf { sniChanged })
                    if (currentAether !== active) {
                        if (handover != null) pendingAetherHandover.compareAndSet(handover, null)
                    } else if (valid()) {
                        val stillHealthy = if (AetherCoreManager.liveBackendExited()) false
                            else activeRouteResponds(service, profile, active, trace)
                        withContext(Dispatchers.Main.immediate) {
                            if (stillHealthy == null || !valid()) return@withContext
                            if (handover != null && !pendingAetherHandover.compareAndSet(handover, null)) return@withContext
                            if (stillHealthy) {
                                smartRecoveryBudget.reset()
                                trace.log("recovery_outcome=kept reason=active_route_recovered")
                            } else if (!AetherCoreManager.liveBackendExited() && profile.supportsSessionRepair()) {
                                trace.log("recovery_outcome=kept reason=live_monitor_owns_reload")
                            } else if (smartRecoveryBudget.claimAttempt()) {
                                val requested = owner.requestRecovery()
                                trace.log("recovery_outcome=reload_requested accepted=$requested reason=live_routes_failed")
                            } else {
                                trace.log("recovery_outcome=kept reason=reload_budget_exhausted")
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LogUtil.w(AppConfig.TAG, "Aether: tunnel recovery failed, mode=vpn phase=probe_or_switch guid=$guid",
                        HttpUtil.privateDownloadError(error))
                } finally {
                    aetherSwitchMutex.unlock()
                }
            }
        }
    }

    private suspend fun recoverTunnelRoute(
        service: Service, guid: String, network: Network, profile: ProfileItem, active: AetherCore,
        trace: AetherRouteRefresh.Companion.Trace, valid: () -> Boolean, handover: Boolean, requestedSni: String? = null,
        savedOnly: Boolean = false,
    ) {
        val snapshot = AetherCoreManager.routeSnapshot() ?: return
        val arguments = AetherCoreManager.activeRoute(active).arguments
        val failing = (snapshot.candidate ?: AetherRouteHistory.candidateOf(arguments))
            ?.copy(masqueSni = snapshot.sni ?: AetherCoreManager.valueAfter(arguments, "--masque-sni"))
        if (!valid()) return
        val identity = AetherNetworkMemory.cached(service, network)
            ?: withTimeoutOrNull(1_500L) { AetherNetworkMemory.identify(service, network) }
        val history = identity?.let {
            AetherRouteHistory.forNetwork(it.asn, active.protocol, AetherCoreManager.masqueTransportOf(arguments))
        }
        val profileHistory = AetherRouteHistory.forProfileNetwork(service, network, guid, arguments)
        val original = MmkvManager.decodeServerConfig(guid)
        val pool = original?.aetherEndpoints.orEmpty().mapNotNull { it?.let(AetherScanner::decode) }
        val savedRoutes = profileHistory?.candidates().orEmpty() + history?.candidates().orEmpty() +
            if (savedOnly) emptyList() else pool
        val ipv6Only = AetherRouteRefresh.read().ipv6Only
        val manualSni = original?.let(ManagedConnectionPolicy::effectiveManualMasqueSni)
        val panelSni = manualSni ?: requestedSni ?: identity?.takeIf { active.protocol.overMasque }?.let {
            if (savedOnly) AetherNetworkMemory.cachedPanelSni(it.asn)
            else AetherNetworkMemory.panelSni(service, network, it.asn)
        }
        val savedCommands = if (savedOnly) {
            AetherRouteHistory.restartBackupArguments(arguments, failing, savedRoutes, ipv6Only, panelSni)
        } else if (AetherCoreManager.liveBackendExited() || handover) {
            AetherRouteHistory.rememberedArguments(arguments, savedRoutes, ipv6Only).take(3) +
                listOfNotNull(failing?.let { AetherRouteHistory.argumentsWithCandidate(arguments, it) })
        } else {
            failing?.let { AetherRouteHistory.recoveryArguments(arguments, it, savedRoutes, ipv6Only) }.orEmpty().take(3)
        }
        val backups = if (savedOnly) savedCommands else (savedCommands + listOf(AetherCoreManager.freshScanArguments(arguments, ipv6Only)))
            .map { AetherNetworkMemory.withPanelSni(it, panelSni) }.distinct()
        trace.log("saved_routes available=${savedCommands.distinct().size} asn=${identity?.asn}")
        val policy = original?.let { ManagedConnectionPolicy.read(it.subscriptionId) }
        val keys = currentAetherKeys ?: AetherIdentityManager.workDir(service)
        for (command in backups) {
            if (!valid()) return
            val configuredRoute = AetherRouteHistory.candidateOf(command)
            val label = configuredRoute?.let(trace::routeId) ?: "fresh-scan"
            val core = active.copy(arguments = command, alternatives = emptyList())
            val live = try {
                AetherCoreManager.startLiveRoute(core, keys)
            } catch (error: java.io.IOException) {
                LogUtil.w(AppConfig.TAG, "Aether: recovery route could not start, mode=vpn guid=$guid route=$label",
                    HttpUtil.privateDownloadError(error))
                continue
            } ?: if (savedOnly && valid()) {
                // A draining trial may temporarily occupy the last process slot.
                delay(300L)
                if (!valid()) return
                try {
                    AetherCoreManager.startLiveRoute(core, keys)
                } catch (_: java.io.IOException) {
                    null
                } ?: run {
                    VpnDiagnosticJournal.recordOperational("heal_saved_route outcome=trial_unavailable")
                    null
                }
            } else return
            if (live == null) continue
            var switched = false
            try {
                val readyTimeout = when {
                    savedOnly -> 3_000L
                    configuredRoute == null -> 15_000L
                    else -> 5_000L
                }
                val ready = AetherCoreManager.awaitReady(readyTimeout, 100L,
                    { valid() && live.process.isAlive }) { AetherCoreManager.answersSocks(live.port) }
                if (!ready || !valid()) continue
                val route = (live.observedRoute ?: configuredRoute)?.copy(
                    masqueSni = AetherCoreManager.valueAfter(command, "--masque-sni"),
                    masqueSniRevision = policy?.panelMasqueSniRevision,
                    sharedMasqueSni = true,
                ) ?: continue
                if (!isAetherWarmingUp() && !savedOnly && requestedSni == null && !AetherCoreManager.liveBackendExited() &&
                    activeRouteResponds(service, profile, active, trace) == true
                ) {
                    trace.log("recovery_outcome=kept reason=active_route_recovered")
                    return
                }
                val trialStart = SystemClock.elapsedRealtime()
                if (!valid() || !validateTrial(service, profile, live, core, route, trace)) continue
                val ping = (SystemClock.elapsedRealtime() - trialStart).coerceAtLeast(1L)
                withContext(Dispatchers.Main.immediate) {
                    if (!valid() || !AetherCoreManager.commitLiveRoute(
                            live, core, route,
                            reason = if (savedOnly) "blocked_tunnel_saved_route" else if (requestedSni != null) "network_sni_changed"
                                else if (handover) "network_handover" else "tunnel_recovery",
                            recovery = requestedSni == null || AetherCoreManager.liveBackendExited(),
                            allowNewCleanup = profile.canUseAutomaticRouteRepair(),
                        )
                    ) return@withContext
                    switched = true
                    currentAether = core
                    currentAetherKeys = keys
                    smartRecoveryBudget.reset()
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_AETHER_ROUTE_SWITCHED, AetherScanner.encode(route), guid)
                }
                if (!switched) return
                withContext(NonCancellable + Dispatchers.IO) {
                    if (getService() !== service || currentAether !== core || networkMonitor?.currentUpstream != network) {
                        trace.log("recovery_outcome=switched saved=false reason=context_changed")
                        return@withContext
                    }
                    history?.recordSuccess(route, ping)
                    profileHistory?.recordSuccess(route, ping)
                    val saved = original != null && saveSharedLiveEndpoint(guid, original, original.copy().also {
                        AetherScanner.applyScan(it, route)
                        it.aetherEndpoints = original.aetherEndpoints?.let { old ->
                            (listOf(AetherScanner.encode(route)) + old).distinct().take(old.size.coerceAtLeast(1))
                        } ?: it.aetherEndpoints
                    }, route, ipv6Only, trace) {
                        currentAether === core && debugReportUplink(service) == network && currentProfileGuid == guid
                    }
                    trace.log("recovery_outcome=switched route=$label saved=$saved failed_connections=closed")
                    if (saved) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
                }
                return
            } finally {
                if (!switched) AetherCoreManager.discardTrial(live)
            }
        }
        trace.log("recovery_outcome=kept reason=no_replacement_passed")
    }

    private fun routeKey(service: Service, candidate: AetherScanResult, core: AetherCore): String? {
        val network = debugReportUplink(service) ?: return null
        val owner = AetherNetworkMemory.cached(service, network)?.asn?.let { "asn$it" } ?: "network${network.networkHandle}"
        val name = candidate.masqueSni ?: AetherCoreManager.valueAfter(core.arguments, "--masque-sni")
        return "$owner/${core.protocol}/${candidate.endpoint}/${candidate.innerHop}/$name"
    }

    // Caller owns the switch mutex and must discardTrial in finally until committed.
    private suspend fun validateTrial(
        service: Service, profile: ProfileItem, live: AetherCoreManager.LiveRoute,
        core: AetherCore, candidate: AetherScanResult, trace: AetherRouteRefresh.Companion.Trace,
    ): Boolean {
        val network = debugReportUplink(service) ?: return false
        if (pingBusy()) return false
        val relayPort = AetherCoreManager.relayPort() ?: return false
        val key = routeKey(service, candidate, core) ?: return false
        val start = SystemClock.elapsedRealtime()
        if (!RouteSafety.available(key, start)) {
            trace.log("route_trial outcome=quarantined")
            return false
        }
        if (live.observedRoute?.endpoint?.let { it != candidate.endpoint } == true ||
            !AetherCoreManager.beginTrial(live)) return false
        val verdict = withTimeoutOrNull(6_000L) {
            if (liveHttpPort() != null) {
                try {
                    activeRouteResponds(service, profile, core, trace, markFailure = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    trace.log("route_trial http_error=${error.javaClass.simpleName}")
                    null
                }
            } else {
                trace.log("route_trial fallback=relay reason=http_disabled")
                relayResponds(service, profile, relayPort, trace)
            }
        }
        if (verdict == null) {
            trace.log("route_trial outcome=indeterminate")
            return false
        }
        val passed = verdict
        if (network != debugReportUplink(service)) return false
        if (!passed) VpnDiagnosticJournal.recordOperational("route_trial rejected=traffic_failed port=${live.port}")
        val received = live.trialOwner?.receivedOnTrial(live.port) == true
        if (!received && passed) {
            trace.log("route_trial outcome=unverified reason=no_new_relay_traffic")
            return false
        }
        val ok = passed && received && live.process.isAlive &&
            live.observedRoute?.endpoint?.let { it != candidate.endpoint } != true
        if (passed || received) RouteSafety.record(key, ok, SystemClock.elapsedRealtime())
        VpnDiagnosticJournal.recordOperational("route_trial port=${live.port} passed=$ok elapsed_ms=${SystemClock.elapsedRealtime()-start}")
        return ok
    }

    @Volatile private var activeProxyPort: Int? = null
    private fun liveHttpPort(): Int? = activeProxyPort ?: SettingsManager.getHttpPort().takeIf {
        SettingsManager.isLocalProxyKept() && it in 1..65535
    }

    private fun pingBusy() = connectionTestScope.coroutineContext[Job]?.children?.any { it.isActive } == true

    private suspend fun liveDelay(port: Int, url: String, timeout: Int): Long = try {
        HttpUtil.measureLocalProxyDelay(UrlContentRequest(
            url = url, timeout = timeout, httpPort = port,
            proxyUsername = SettingsManager.getSocksUsername(), proxyPassword = SettingsManager.getSocksPassword(),
        ), strict = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) { -1L }

    private data class LocalProxyHealth(val listenerOpen: Boolean, val controlPassed: Boolean, val localFault: Boolean)

    private suspend fun probeLocalProxy(): LocalProxyHealth? {
        val port = liveHttpPort() ?: return null
        fun accepts() = try {
            java.net.Socket(java.net.Proxy.NO_PROXY).use {
                it.connect(InetSocketAddress(AppConfig.LOOPBACK, port), 600)
                true
            }
        } catch (_: java.io.IOException) { false }
        val first = accepts()
        val control = liveDelay(port, AppConfig.DELAY_TEST_URL_CLOUDFLARE, 2500) > 0
        if (!first && !control) delay(400L)
        val second = accepts()
        val fault = InstagramDiagnostics.localFault(first, second, control)
        VpnDiagnosticJournal.recordOperational("xray_health port=$port accept1=$first accept2=$second control=$control fault=$fault")
        return LocalProxyHealth(first || second, control, fault).takeIf { port == liveHttpPort() }
    }

    // Use the stable listener so the trial's byte counter covers the fallback as well.
    private suspend fun relayResponds(
        service: Service, profile: ProfileItem, port: Int, trace: AetherRouteRefresh.Companion.Trace,
    ): Boolean? {
        var completed = false
        val delay = AetherRouteRefresh.probeLiveTraffic(service, profile, port, trace) { completed = true }
        return if (completed) delay != null else null
    }

    private suspend fun activeRouteResponds(
        service: Service, profile: ProfileItem, active: AetherCore, trace: AetherRouteRefresh.Companion.Trace,
        markFailure: Boolean = true,
    ): Boolean? {
        val observedRoute = AetherCoreManager.routeSnapshot()
        val port = liveHttpPort()
        if (port == null) {
            val verdict = relayResponds(service, profile, AetherCoreManager.relayPort() ?: active.port, trace)
            if (markFailure && verdict == false) AetherCoreManager.recordLiveProbeFailure(observedRoute)
            return verdict
        }
        val urls = listOf(AppConfig.YOUTUBE_REACHABILITY_URL, AppConfig.INSTAGRAM_REACHABILITY_URL)
        val delays = withTimeoutOrNull(4_300L) {
            coroutineScope {
                urls.map { url -> async { liveDelay(port, url, 4_000) } }.map { it.await() }
            }
        }
        VpnDiagnosticJournal.record("xray_live_pair port=$port youtube_ms=${delays?.get(0)} instagram_ms=${delays?.get(1)}")
        trace.log("active_traffic_probe youtube_ms=${delays?.get(0)} instagram_ms=${delays?.get(1)}")
        if (delays != null && delays.any { it == -1L }) {
            VpnDiagnosticJournal.recordOperational("active_service_probe youtube_ms=${delays[0]} instagram_ms=${delays[1]}")
        }
        return delays?.all { it > 0L }.also {
            if (markFailure && it == false) AetherCoreManager.recordLiveProbeFailure(observedRoute)
        }
    }

    private fun startInstagramDiagnostics(service: Service, generation: Long) {
        if (service !is CoreVpnService || currentAether == null) return
        instagramDiagnosticJob?.cancel()
        instagramDiagnosticJob = aetherScope.launch {
            val window = InstagramDiagnostics.FailureWindow()
            val trend = RouteSafety.TlsTrend()
            var previousRoute: AetherCoreManager.RouteSnapshot? = null
            var previousNetwork: Network? = null
            var reportedRoute: AetherCoreManager.RouteSnapshot? = null
            if (!ownsRoute(service, generation, null)) return@launch
            while (isActive && getService() === service && isServiceRunning()) {
                var checkSoon = false
                val sampleStarted = SystemClock.elapsedRealtime()
                try {
                    if (!InstagramDiagnostics.enabled(InstagramDiagnostics.AUTO_HEAL_TRIGGER)) {
                        if (BuildConfig.DEBUG) {
                            startLegacyInstagramDiagnostics(service, aetherGeneration.get())
                            return@launch
                        }
                        delay(30_000L)
                        continue
                    }
                    val network = debugReportUplink(service)
                    val route = AetherCoreManager.routeSnapshot()
                    if (network != previousNetwork || route != previousRoute ||
                        service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true) {
                        trend.reset()
                        window.reset()
                    }
                    previousRoute = route
                    previousNetwork = network
                    if (network == null || route == null || isAetherWarmingUp() ||
                        service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true
                    ) {
                        window.reset()
                    } else if (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null) {
                        window.reset()
                    } else if (!isReloading && !pingBusy() && !aetherSwitchMutex.isLocked &&
                        healNetworkState(service, network) != InstagramDiagnostics.NetworkState.OFFLINE
                    ) {
                        val sampledGeneration = aetherGeneration.get()
                        val sample = healSample(service, network, "monitor")
                        if (route != AetherCoreManager.routeSnapshot() || !ownsRoute(service, sampledGeneration, network)) {
                            window.reset()
                            delay(1_000L)
                            continue
                        }
                        if (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null) {
                            window.reset()
                            delay(1_000L)
                            continue
                        }
                        if (aetherSwitchMutex.isLocked) {
                            window.reset()
                            delay(500L)
                            continue
                        }
                        if (sample != null && AetherCoreManager.routeSnapshot() == route) {
                            val profile = currentConfig
                            val candidate = route.candidate
                            val sni = route.sni
                            if (sample.passed && sample.delayMs != null && reportedRoute != route && profile != null &&
                                supportsScheduledRoute(service, profile, core = currentAether) &&
                                candidate != null && candidate.transport == com.v2ray.ang.enums.AetherTransport.HTTP2 && sni != null &&
                                AetherNetworkMemory.endpointReportingEnabled()
                            ) {
                                reportedRoute = route
                                aetherScope.launch {
                                    if (AetherCoreManager.routeSnapshot() == route) {
                                        reportEndpointObservation(service, network, profile, candidate, sni, sample.delayMs)
                                    }
                                }
                            }
                        }
                        checkSoon = sample?.tlsMs?.let(trend::observe) == true
                        val stalls = AetherCoreManager.stalledFlows()
                        if (checkSoon || stalls > 0) {
                            VpnDiagnosticJournal.record("heal_watch tls_rising=$checkSoon stalled=$stalls tls_ms=${sample?.tlsMs}")
                        }
                        val canRepair = currentConfig?.supportsSessionRepair() == true
                        if (!canRepair) window.reset()
                        if (canRepair && sample != null) {
                            val repeatedFailure = window.add(sample.passed)
                            if (!sample.passed && (sample.urgent || repeatedFailure) && healJob?.isActive != true) {
                                window.reset()
                                healJob = aetherScope.launch {
                                    runHealLadder(service, sampledGeneration, network, route, sample.instagramFailed)
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    VpnDiagnosticJournal.record("heal_skipped reason=monitor_error error=${error.javaClass.simpleName}")
                }
                val cadence = when {
                    service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true -> 60_000L
                    checkSoon -> 2_000L
                    else -> AetherCoreManager.activityInterval()
                }
                val remaining = cadence - (SystemClock.elapsedRealtime() - sampleStarted)
                withTimeoutOrNull(remaining.coerceAtLeast(500L)) { wakeSignal.receive() }
            }
        }
    }

    private fun healNetworkState(service: Service, network: Network): InstagramDiagnostics.NetworkState {
        return try {
            if (debugReportUplink(service) != network) return InstagramDiagnostics.NetworkState.OFFLINE
            val manager = service.getSystemService(ConnectivityManager::class.java)
                ?: return InstagramDiagnostics.NetworkState.UNKNOWN
            val caps = manager.getNetworkCapabilities(network) ?: return InstagramDiagnostics.NetworkState.UNKNOWN
            when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ||
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ||
                    !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
                    InstagramDiagnostics.NetworkState.OFFLINE
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ->
                    InstagramDiagnostics.NetworkState.VALIDATED
                else -> InstagramDiagnostics.NetworkState.UNVALIDATED
            }
        } catch (error: Exception) {
            VpnDiagnosticJournal.record("heal_skipped reason=network_state_error error=${error.javaClass.simpleName}")
            InstagramDiagnostics.NetworkState.UNKNOWN
        }
    }

    private fun bootId(service: Service): Int = runCatching {
        android.provider.Settings.Global.getInt(service.contentResolver, "boot_count", -1)
    }.getOrDefault(-1)

    private fun requestInstagramRestartLocked(
        service: CoreVpnService, network: Network, route: AetherCoreManager.RouteSnapshot, generation: Long,
        reason: String, target: String,
    ): Boolean {
        if (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null) {
            VpnDiagnosticJournal.recordOperational("instagram_tls_reconnect outcome=skipped reason=refresh_in_progress target=$target")
            return false
        }
        if (!ownsRoute(service, generation, network) || isReloading || pendingAetherHandover.get() != null ||
            !InstagramDiagnostics.enabled(InstagramDiagnostics.AUTO_HEAL_TRIGGER) ||
            healNetworkState(service, network) == InstagramDiagnostics.NetworkState.OFFLINE
        ) {
            VpnDiagnosticJournal.record("instagram_tls_reconnect outcome=skipped reason=connection_context target=$target")
            return false
        }
        if (AetherCoreManager.routeSnapshot() != route) {
            VpnDiagnosticJournal.record("instagram_tls_reconnect outcome=skipped reason=route_changed target=$target")
            return false
        }
        if (currentProfileGuid == null) return false
        val now = SystemClock.elapsedRealtime()
        if (now - sessionStartedAtMs < 30_000L) {
            VpnDiagnosticJournal.recordOperational("heal_skipped reason=startup_grace")
            return false
        }
        if (!healBudget.tryReconnect(now)) {
            val wait = healBudget.restartWaitMs(now)
            VpnDiagnosticJournal.recordOperational(if (wait > 0L)
                "heal_skipped reason=restart_cooldown remaining_ms=$wait"
            else "heal_skipped reason=restart_budget")
            return false
        }
        if (!MmkvManager.encodeSettings(healReconnectHistoryKey, "${bootId(service)}:" + healBudget.savedReconnects().joinToString(","))) return false
        MessageHelper.sendMsg2Service(service, AppConfig.MSG_STATE_RESTART, "$INSTAGRAM_TLS_RESTART_PREFIX$generation")
        VpnDiagnosticJournal.recordOperational(
            "instagram_tls_reconnect reason=$reason target=$target outcome=restart_requested endpoint_port=${route.candidate?.endpoint?.port}",
        )
        return true
    }

    private data class ActiveHealthSample(
        val passed: Boolean, val urgent: Boolean, val delayMs: Long?,
        val instagramFailed: Boolean, val tlsMs: Long?,
    )

    private suspend fun healSample(
        service: Service, network: Network, phase: String,
    ): ActiveHealthSample? {
        if (currentConfig?.configType == EConfigType.CUSTOM) return null
        val port = liveHttpPort()
        val route = AetherCoreManager.routeSnapshot() ?: return null
        val generation = aetherGeneration.get()
        if (!ownsRoute(service, generation, network) || isReloading ||
            service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true
        ) return null
        if (port == null) {
            val profile = currentConfig ?: return null
            val relay = AetherCoreManager.relayPort() ?: return null
            return withTimeoutOrNull(5_000L) {
                AetherRouteRefresh.withInstagramDiagnosticProxy(service, profile, relay) { socks ->
                    measureHealSample(service, network, generation, route, phase, relayClient(socks), "relay_socks")
                }
            }
        }
        val client = HttpUtil.connectionTestClient(UrlContentRequest(
            url = null, timeout = 4_000, httpPort = port,
            proxyUsername = SettingsManager.getSocksUsername(), proxyPassword = SettingsManager.getSocksPassword(),
        ), followRedirects = false)
        return measureHealSample(service, network, generation, route, phase, client, "xray_live_http")
    }

    private fun relayClient(port: Int) = okhttp3.OkHttpClient.Builder()
        .proxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress(AppConfig.LOOPBACK, port)))
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(4_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private suspend fun measureHealSample(
        service: Service, network: Network, generation: Long, route: AetherCoreManager.RouteSnapshot,
        phase: String, client: okhttp3.OkHttpClient, path: String,
    ): ActiveHealthSample? {
        val sample = SystemClock.elapsedRealtime()
        val serviceDelay = java.util.concurrent.atomic.AtomicLong()
        val tlsDelay = java.util.concurrent.atomic.AtomicLong()
        val urgent = java.util.concurrent.atomic.AtomicBoolean(false)
        var instagramFailed = false
        val (passed, pageTls) = coroutineScope {
            val pageProbe = async {
                if (!BuildConfig.DEBUG) return@async InstagramDiagnostics.PageTls.OTHER_FAILURE
                InstagramDiagnostics.logPageHealth(client) { result ->
                    VpnDiagnosticJournal.record(
                        "instagram_page_probe sample=$sample path=$path endpoint_port=${route.candidate?.endpoint?.port} $result",
                    )
                    if ("error=SSLHandshakeException " in result) {
                        VpnDiagnosticJournal.recordOperational("instagram_tls_failure sample=$sample target=page error=SSLHandshakeException")
                    }
                }
            }
            val healthy = InstagramDiagnostics.measureHealth(client,
                onInstagramTlsFailure = { urgent.set(true) },
                onInstagramFailure = { instagramFailed = true; urgent.set(true) },
                onBothFailed = { urgent.set(true) },
            ) {
                VpnDiagnosticJournal.record("heal_probe sample=$sample phase=$phase $it")
                if ("outcome=passed " in it) {
                    it.substringAfter(" tls_ms=", "").substringBefore(' ').toLongOrNull()?.let { ms ->
                        tlsDelay.updateAndGet { current -> maxOf(current, ms) }
                    }
                    val elapsed = it.substringAfter(" total_ms=", "").substringBefore(' ').toLongOrNull()
                    if (elapsed != null) serviceDelay.updateAndGet { current -> maxOf(current, elapsed) }
                }
                if ("outcome=failed " in it || "outcome=http_error " in it) {
                    val outcome = it.substringBefore(" stage=").substringBefore(" dns_ms=")
                    VpnDiagnosticJournal.recordOperational("active_service_failure sample=$sample phase=$phase $outcome delay_ms=-1")
                }
            }
            healthy to pageProbe.await()
        }
        if (!ownsRoute(service, generation, network) || isReloading || AetherCoreManager.routeSnapshot() != route) return null
        val handshakeFailed = !passed && pageTls == InstagramDiagnostics.PageTls.HANDSHAKE_FAILED
        VpnDiagnosticJournal.record("heal_sample sample=$sample phase=$phase passed=${passed && !handshakeFailed}")
        return ActiveHealthSample(passed && !handshakeFailed, urgent.get() || handshakeFailed,
            serviceDelay.get().takeIf { it > 0 }, instagramFailed || handshakeFailed, tlsDelay.get().takeIf { it > 0 })
    }

    private suspend fun healSwitchRoute(service: CoreVpnService, sameRoute: Boolean, valid: () -> Boolean): Boolean {
        val active = currentAether ?: return false
        val profile = currentConfig?.takeIf { it.supportsSessionRepair() } ?: return false
        val guid = currentProfileGuid ?: return false
        val original = MmkvManager.decodeServerConfig(guid) ?: return false
        val ipv6Only = AetherRouteRefresh.read().ipv6Only
        val arguments = AetherCoreManager.activeRoute(active).arguments
        val snapshot = AetherCoreManager.routeSnapshot() ?: return false
        val current = snapshot.candidate ?: AetherRouteHistory.candidateOf(arguments) ?: return false
        val sni = ManagedConnectionPolicy.effectiveManualMasqueSni(original)
            ?: debugReportUplink(service)?.let { AetherNetworkMemory.cached(service, it)?.asn }
                ?.let(AetherNetworkMemory::cachedPanelSni)
            ?: snapshot.sni ?: AetherCoreManager.valueAfter(arguments, "--masque-sni") ?: current.masqueSni
        val commands = if (sameRoute) {
            val pinned = AetherRouteHistory.argumentsWithCandidate(arguments, current) ?: return false
            listOf(AetherNetworkMemory.withPanelSni(pinned, sni))
        } else {
            val options = AetherRouteRefresh.savedAlternatives(original, ipv6Only)
            AetherRouteHistory.recoveryArguments(arguments, current, options, ipv6Only).filter {
                AetherRouteHistory.candidateOf(it)?.endpoint != current.endpoint
            }.take(3) + listOf(AetherCoreManager.freshScanArguments(arguments, ipv6Only))
        }
        val keys = currentAetherKeys ?: AetherIdentityManager.workDir(service)
        val trace = AetherRouteRefresh.Companion.Trace("heal-ladder")
        for (command in commands.map { AetherNetworkMemory.withPanelSni(it, sni) }.distinct()) {
            if (!valid()) return false
            val core = active.copy(arguments = command, alternatives = emptyList())
            val live = try {
                AetherCoreManager.startLiveRoute(core, keys) ?: continue
            } catch (error: java.io.IOException) {
                VpnDiagnosticJournal.recordOperational("heal_candidate_failed reason=start_failed same_route=$sameRoute")
                continue
            }
            var committed = false
            try {
                val ready = AetherCoreManager.awaitReady(5_000L, 100L, { valid() && live.process.isAlive }) {
                    AetherCoreManager.answersSocks(live.port)
                }
                if (!ready || !valid()) {
                    VpnDiagnosticJournal.recordOperational("heal_candidate_failed ready=$ready same_route=$sameRoute")
                    continue
                }
                val candidate = live.observedRoute ?: AetherRouteHistory.candidateOf(command) ?: continue
                val matches = candidate.endpoint == current.endpoint && candidate.innerHop == current.innerHop
                if (matches != sameRoute) continue
                val route = candidate.copy(masqueSni = AetherCoreManager.valueAfter(command, "--masque-sni"))
                if (!valid() || !validateTrial(service, profile, live, core, route, trace)) continue
                val reason = if (sameRoute) "heal_same_endpoint" else "heal_new_endpoint"
                withContext(Dispatchers.Main.immediate) {
                    if (valid() && currentAether === active && AetherCoreManager.routeSnapshot() == snapshot &&
                        AetherCoreManager.commitLiveRoute(live, core, route, reason = reason, recovery = true)
                    ) {
                        committed = true
                        currentAether = core
                        currentAetherKeys = keys
                    }
                }
                if (!committed) return false
                if (!sameRoute && valid() && currentAether === core) {
                    val updated = original.copy().also { AetherScanner.applyScan(it, route) }
                    if (saveSharedLiveEndpoint(guid, original, updated, route, ipv6Only, trace) {
                            valid() && currentAether === core
                        }
                    ) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
                }
                return true
            } finally {
                if (!committed) AetherCoreManager.discardTrial(live)
            }
        }
        return false
    }

    private suspend fun controlProbePassed(network: Network): Boolean = try {
        withTimeoutOrNull(2_700L) { HttpUtil.checkHealUplink(network) } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        VpnDiagnosticJournal.recordOperational("heal_control error=${error.javaClass.simpleName}")
        false
    }

    private suspend fun runHealLadder(
        service: CoreVpnService, generation: Long, network: Network, initialRoute: AetherCoreManager.RouteSnapshot,
        initialInstagramFailure: Boolean,
    ) {
        if (!aetherSwitchMutex.tryLock()) {
            VpnDiagnosticJournal.record("heal_skipped reason=route_switch_busy")
            return
        }
        var started: Long? = null
        var solved = 0
        var lastStep = 0
        val owner = networkMonitor
        val guid = currentProfileGuid
        fun current() = owner != null && networkMonitor === owner && ownsRoute(service, generation, network) &&
            !isReloading && !pingBusy() && pendingAetherHandover.get() == null && !isAetherWarmingUp() &&
            currentProfileGuid == guid && currentConfig?.supportsSessionRepair() == true &&
            !AetherCardRefreshGuard.active() && immediateRouteRefresh.get() == null &&
            service.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
        try {
            if (!current() || initialRoute != AetherCoreManager.routeSnapshot()) return
            val profile = currentConfig ?: return
            val active = currentAether ?: return
            if (guid == null || initialRoute.candidate == null &&
                AetherRouteHistory.candidateOf(AetherCoreManager.activeRoute(active).arguments) == null
            ) {
                VpnDiagnosticJournal.recordOperational("heal_skipped reason=unknown_active_route")
                return
            }
            val (_, unresolved) = CoreConfigContextBuilder.resolveAetherOutrole(
                com.v2ray.ang.dto.entities.ProfileEntry(guid, profile), SettingsManager::findProfileEntryViaRemarks,
            )
            if (unresolved != null) {
                VpnDiagnosticJournal.recordOperational("heal_skipped reason=outrole_unresolved")
                return
            }
            val now = SystemClock.elapsedRealtime()
            val fullRepair = healBudget.canStart(now)
            if (!fullRepair && !healBudget.canRepairXray(now)) {
                VpnDiagnosticJournal.record("heal_skipped reason=xray_backoff")
                return
            }
            val history = MmkvManager.decodeSettingsString(healReconnectHistoryKey).orEmpty()
            val timestamps = history.substringAfter(':').split(',').mapNotNull(String::toLongOrNull)
            val restored = when {
                ':' !in history -> timestamps.map { now - (System.currentTimeMillis() - it) }
                history.substringBefore(':').toIntOrNull() == bootId(service) -> timestamps
                else -> emptyList()
            }
            healBudget.restoreReconnects(restored, now)
            val health = coroutineScope {
                val check = async { controlProbePassed(network) }
                val proxy = async { probeLocalProxy() }
                delay(750L)
                val confirmation = if (current()) healSample(service, network, "confirm") else null
                if (confirmation == null || confirmation.passed || (initialInstagramFailure &&
                        !InstagramDiagnostics.StandbyPolicy.confirmed(initialInstagramFailure, confirmation.instagramFailed))) {
                    VpnDiagnosticJournal.recordOperational("heal_skipped reason=instagram_not_confirmed")
                    check.cancel()
                    proxy.cancel()
                    return@coroutineScope null
                }
                if (!check.await()) {
                    proxy.cancel()
                    VpnDiagnosticJournal.recordOperational("heal_skipped reason=underlay_unavailable")
                    return@coroutineScope null
                }
                proxy.await()
            } ?: return
            if (!current() || initialRoute != AetherCoreManager.routeSnapshot()) return
            started = SystemClock.elapsedRealtime()
            VpnDiagnosticJournal.recordOperational("heal_ladder_started trigger_reason=confirmed_social_failure")
            if (InstagramDiagnostics.savedRouteRecoveryNeeded(health.listenerOpen, health.controlPassed)) {
                if (!fullRepair) return
                lastStep = 1
                val trace = AetherRouteRefresh.Companion.Trace("blocked-tunnel-saved")
                VpnDiagnosticJournal.recordOperational("heal_saved_route outcome=started reason=listener_open_traffic_blocked")
                val attemptsFinished = withTimeoutOrNull(24_000L) {
                    recoverTunnelRoute(service, guid, network, profile, active, trace,
                        valid = { current() && currentAether === active && initialRoute == AetherCoreManager.routeSnapshot() },
                        handover = false, savedOnly = true)
                    true
                } == true
                if (!current()) return
                if (currentAether !== active || AetherCoreManager.routeSnapshot() != initialRoute) {
                    solved = 1
                    VpnDiagnosticJournal.recordOperational("heal_saved_route outcome=switched")
                    return
                }

                val finalSample = healSample(service, network, "before_saved_restart") ?: return
                if (finalSample.passed || initialInstagramFailure && !finalSample.instagramFailed) return
                val beforeRestart = coroutineScope {
                    val uplink = async { controlProbePassed(network) }
                    val stillBlocked = probeLocalProxy()?.controlPassed == false
                    uplink.await() && stillBlocked
                }
                VpnDiagnosticJournal.recordOperational("heal_saved_route outcome=exhausted budget_expired=${!attemptsFinished} still_blocked=$beforeRestart")
                if (!beforeRestart || !current() || initialRoute != AetherCoreManager.routeSnapshot() ||
                    healNetworkState(service, network) != InstagramDiagnostics.NetworkState.VALIDATED
                ) return
                lastStep = 3
                requestInstagramRestartLocked(service, network, initialRoute, generation,
                    "saved_routes_exhausted", "blocked_tunnel")
                return
            }
            if (!health.localFault) {
                VpnDiagnosticJournal.recordOperational("heal_skipped reason=local_listener_responsive_or_unconfirmed")
                return
            }
            if (owner != null) {
                if (!healBudget.canRepairXray(SystemClock.elapsedRealtime())) {
                    VpnDiagnosticJournal.recordOperational("heal_skipped reason=xray_backoff")
                    return
                }
                if (!controlProbePassed(network) || !current() || !claimReload(owner)) return
                healBudget.markXrayAttempt(SystemClock.elapsedRealtime())
                val reloaded = reloadCore(owner, preserveVpnOnFailure = true)
                VpnDiagnosticJournal.recordOperational("heal_xray_only restored=$reloaded reason=listener_down")
                if (!reloaded || !current()) return
                val checked = healSample(service, network, "xray_only") ?: return
                if (checked.passed || (initialInstagramFailure && !checked.instagramFailed)) {
                    VpnDiagnosticJournal.recordOperational("heal_xray_only recovered=true")
                    return
                }
            }
            if (!fullRepair) {
                VpnDiagnosticJournal.recordOperational("heal_deferred reason=full_ladder_cooldown")
                return
            }
            if (current() && AetherCoreManager.stalledFlows() > 0 && controlProbePassed(network) && current()) {
                val closed = AetherCoreManager.stalledFlows(close = true)
                VpnDiagnosticJournal.recordOperational("heal_stalled sockets_closed=$closed")
                if (closed > 0 && healSample(service, network, "after_stall")?.passed == true) return
            }
            for (step in 1..3) {
                fun valid() = current() && healNetworkState(service, network).permits(step)
                if (!valid()) break
                val direct = controlProbePassed(network)
                val state = healNetworkState(service, network)
                VpnDiagnosticJournal.recordOperational("heal_control path=underlay step=$step direct204=$direct state=$state")
                if (!state.permitsRepair(step, direct)) {
                    VpnDiagnosticJournal.recordOperational("heal_skipped reason=control_failed step=$step")
                    break
                }
                if (!valid()) break
                lastStep = step
                if (step == 3) {
                    val route = AetherCoreManager.routeSnapshot() ?: break
                    val finalCheck = healSample(service, network, "before_restart") ?: break
                    if (!valid() || finalCheck.passed ||
                        initialInstagramFailure && !finalCheck.instagramFailed) {
                        VpnDiagnosticJournal.recordOperational("heal_skipped reason=restart_not_confirmed")
                        break
                    }
                    if (probeLocalProxy()?.localFault != true || !valid()) {
                        VpnDiagnosticJournal.recordOperational("heal_skipped reason=no_confirmed_local_fault")
                        break
                    }
                    if (requestInstagramRestartLocked(service, network, route, generation, "repair_exhausted", "local_listener")) {
                        VpnDiagnosticJournal.recordOperational("heal_ladder_step step=3 restart_requested=true")
                    }
                    break
                }
                val stepStarted = SystemClock.elapsedRealtime()
                val committed = try {
                    healSwitchRoute(service, sameRoute = step == 1, valid = ::valid)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    VpnDiagnosticJournal.recordOperational("heal_skipped reason=repair_error step=$step error=${error.javaClass.simpleName}")
                    if (step == 1) continue
                    break
                }
                VpnDiagnosticJournal.recordOperational("heal_ladder_step step=$step committed=$committed elapsed_ms=${SystemClock.elapsedRealtime() - stepStarted}")
                if (!valid()) break
                val first = healSample(service, network, "step_$step") ?: break
                if (!committed && !first.passed) continue
                delay(3_000L)
                if (!valid()) break
                val second = healSample(service, network, "step_$step") ?: break
                if (second.passed) {
                    if (first.passed) solved = step
                    break
                }
                if (first.passed) {
                    delay(1_000L)
                    if (!valid() || healSample(service, network, "step_${step}_retry")?.passed != false) break
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            VpnDiagnosticJournal.record("heal_skipped reason=ladder_error error=${error.javaClass.simpleName}")
        } finally {
            started?.let {
                val finished = SystemClock.elapsedRealtime()
                if (lastStep > 0) healBudget.finish(finished)
                VpnDiagnosticJournal.recordOperational("heal_ladder_done last_step=$lastStep solved_step=$solved started_ms=$it elapsed_ms=${finished - it} " +
                    "reconnects_hour=${healBudget.reconnectCount(SystemClock.elapsedRealtime())}")
            }
            aetherSwitchMutex.unlock()
        }
    }

    private fun startLegacyInstagramDiagnostics(service: Service, generation: Long) {
        if (!BuildConfig.DEBUG || service !is CoreVpnService || currentAether == null) return
        instagramDiagnosticJob?.cancel()
        instagramDiagnosticJob = aetherScope.launch {
            val trace = AetherRouteRefresh.Companion.Trace("instagram-monitor")
            var lastRoute: AetherCoreManager.RouteSnapshot? = null
            var lastNetwork: Network? = null
            var lastStatus: List<String>? = null
            var lastSampleAt = -1L
            var lastDnsAt = -1L
            var sample = 0
            trace.log("monitor_started generation=$generation interval_ms=10000 dns_resolver=google_doh")
            try {
                while (isActive && getService() === service && isRunning()) {
                    if (InstagramDiagnostics.enabled(InstagramDiagnostics.AUTO_HEAL_TRIGGER)) {
                        startInstagramDiagnostics(service, aetherGeneration.get())
                        return@launch
                    }
                    if (!isReloading && debugReportUplink(service) != null) {
                        val now = SystemClock.elapsedRealtime()
                        val route = AetherCoreManager.routeSnapshot()
                        val network = debugReportUplink(service)
                        val changed = route != lastRoute || network != lastNetwork
                        val core = currentAether
                        val profile = currentConfig
                        if (core != null && profile != null &&
                            (changed || lastSampleAt < 0L || now - lastSampleAt >= 10_000L)
                        ) {
                            lastSampleAt = now
                            lastRoute = route
                            lastNetwork = network
                            val includeDns = changed || lastDnsAt < 0L || now - lastDnsAt >= 30_000L
                            if (includeDns) lastDnsAt = now
                            val id = ++sample
                                val sampleGeneration = aetherGeneration.get()
                            val power = service.getSystemService(android.os.PowerManager::class.java)
                            val networkId = network?.networkHandle?.toString() ?: "na"
                            val routeId = route?.candidate?.let { trace.routeId(it.copy(candidates = emptyList())) } ?: "na"
                            val sni = route?.sni ?: AppConfig.AETHER_MASQUE_SNI
                            val httpPort = SettingsManager.getHttpPort().takeIf {
                                SettingsManager.isLocalProxyKept() && it in 1..65535
                            }
                            val path = if (httpPort != null) "xray_live_http" else "active_aether_relay"
                            trace.log("sample=$id start generation=$sampleGeneration path=$path route=$routeId endpoint_port=${route?.candidate?.endpoint?.port} " +
                                "transport=${route?.candidate?.transport?.type} sni_id=${sni.hashCode().toUInt().toString(16)} " +
                                "network=$networkId asn=${network?.let { AetherNetworkMemory.cached(service, it)?.asn }} " +
                                "screen_interactive=${power?.isInteractive} route_or_network_changed=$changed dns_sample=$includeDns")
                            fun report(message: String) = trace.log("sample=$id $message")
                            val result = try {
                                withTimeoutOrNull(7_000L) {
                                    if (httpPort != null) {
                                        val client = HttpUtil.connectionTestClient(UrlContentRequest(
                                            url = null, timeout = 4_000, httpPort = httpPort,
                                            proxyUsername = SettingsManager.getSocksUsername(),
                                            proxyPassword = SettingsManager.getSocksPassword(),
                                        ), followRedirects = false)
                                        InstagramDiagnostics.measure(client, includeDns, ::report)
                                    } else null
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                report("outcome=probe_error error=${error.javaClass.simpleName}")
                                null
                            }
                            if (!ownsRoute(service, sampleGeneration, null) || currentAether !== core ||
                                AetherCoreManager.routeSnapshot() != route || debugReportUplink(service) != network
                            ) {
                                report("outcome=discarded reason=route_changed_during_sample")
                            } else if (result == null) {
                                report("outcome=incomplete reason=deadline_or_proxy_unavailable")
                            } else {
                                val status = result.take(4)
                                report("outcome=complete status_changed=${status != lastStatus} ${result.joinToString(" ")}")
                                lastStatus = status
                            }
                        }
                    }
                    delay(1_000L)
                }
            } finally {
                trace.log("monitor_stopped generation=$generation")
            }
        }
    }

    private fun saveSharedLiveEndpoint(
        activeGuid: String, source: ProfileItem, updatedActive: ProfileItem,
        candidate: AetherScanResult, ipv6Only: Boolean, trace: AetherRouteRefresh.Companion.Trace,
        canSave: () -> Boolean,
    ): Boolean {
        val effectiveSource = ManagedConnectionPolicy.effectiveProfile(source)
        repeat(2) { attempt ->
            if (!canSave()) return false
            val profiles = MmkvManager.readServerGroup("").distinctBy { it.guid }
            val updates = mutableMapOf(activeGuid to (source to updatedActive))
            for ((guid, original) in profiles) {
                if (guid == activeGuid) continue
                val scanProfile = AetherRouteRefresh.forEndpointScan(ManagedConnectionPolicy.effectiveProfile(original), ipv6Only)
                if (!AetherRouteRefresh.canShareEndpoint(effectiveSource, scanProfile, candidate)) continue
                val policy = ManagedConnectionPolicy.read(original.subscriptionId)
                val shared = if (candidate.sharedMasqueSni ||
                    candidate.masqueSni in policy?.automaticMasqueSniCandidates(original, scheduled = true).orEmpty()
                ) {
                    candidate.copy(masqueSniRevision = policy?.panelMasqueSniRevision)
                } else candidate.copy(
                    masqueSni = original.aetherTestedMasqueSni,
                    masqueSniRevision = original.aetherTestedMasqueSniRevision,
                    sharedMasqueSni = original.aetherSharedMasqueSni,
                )
                val updated = original.copy().also { AetherScanner.applyScan(it, shared, replaceUserSni = candidate.sharedMasqueSni) }
                if (updated != original) updates[guid] = original to updated
            }
            if (!canSave()) return false
            val saved = MmkvManager.updateAetherEndpoints(updates)
            trace.log("shared_live_endpoint attempt=${attempt + 1} profiles=${profiles.size} updates=${updates.size} saved=$saved")
            if (saved) return true
            if (MmkvManager.decodeServerConfig(activeGuid) != source) {
                trace.log("shared_live_endpoint skipped=profile_changed")
                return false
            }
        }
        VpnDiagnosticJournal.recordOperational("shared_live_endpoint persisted=false retry=active_only")
        return canSave() && MmkvManager.updateAetherEndpoint(activeGuid, source, updatedActive)
    }

    private fun subscriptionReplacement(activeGuid: String, activeProfile: ProfileItem): Pair<String, ProfileItem>? {
        val selected = MmkvManager.getSelectServer()?.takeIf { it != activeGuid } ?: return null
        val subscription = activeProfile.subscriptionId.takeIf(String::isNotBlank) ?: return null
        if (activeGuid in MmkvManager.decodeServerList(subscription)) return null
        val profile = MmkvManager.decodeServerConfig(selected) ?: return null
        if (profile.subscriptionId != subscription) return null
        return selected to profile
    }

    private suspend fun applyRadarWinner(
        service: Service, guid: String, network: Network, expected: AetherCore?,
        route: AetherScanResult, ids: Set<String>,
    ): Boolean {
        fun current() = getService() === service && currentProfileGuid == guid && !isReloading &&
            debugReportUplink(service) == network && immediateRouteRefresh.get() == null && isRunning()
        if (!current() || expected == null || currentAether !== expected) return false
        if (guid !in ids) return true
        val liveRoute = AetherCoreManager.routeSnapshot()?.candidate
        if (liveRoute != null && liveRoute.endpoint == route.endpoint && liveRoute.innerHop == route.innerHop) {
            VpnDiagnosticJournal.recordOperational("radar_result outcome=unchanged_live_endpoint")
            return false
        }
        val original = MmkvManager.decodeServerConfig(guid) ?: return false
        val asn = route.verifiedSniAsn
        if (asn != null && AetherNetworkMemory.cached(service, network)?.asn != asn) return false
        val args = AetherRouteHistory.argumentsWithCandidate(AetherCoreManager.activeRoute(expected).arguments, route)
            ?: return false
        val core = expected.copy(arguments = AetherNetworkMemory.withPanelSni(args, route.masqueSni), alternatives = emptyList())
        val prepared = AetherRouteRefresh.Companion.Prepared(core,
            currentAetherKeys ?: AetherIdentityManager.workDir(service), route)
        return aetherSwitchMutex.withLock {
            if (!current() || currentAether !== expected || MmkvManager.decodeServerConfig(guid) != original) return@withLock false
            switchScheduledRoute(service, guid, prepared, network, AetherRouteRefresh.Companion.Trace("radar"),
                null, 14_000L, persist = false) { current() && currentAether === expected }
            current() && currentAether === core
        }
    }

    // Serialized by the refresh owner. Never stop the service to apply a card/panel result.
    private suspend fun switchScheduledRoute(
        service: Service, guid: String, candidate: AetherRouteRefresh.Companion.Prepared,
        network: Network, trace: AetherRouteRefresh.Companion.Trace, deadlineMs: Long?,
        validationCapMs: Long, persist: Boolean = true, canSwitch: () -> Boolean,
    ) {
        val profile = currentConfig ?: return
        val original = MmkvManager.decodeServerConfig(guid) ?: return
        val generation = aetherGeneration.get()
        val limit = minOf(deadlineMs ?: Long.MAX_VALUE,
            SystemClock.elapsedRealtime() + validationCapMs.coerceIn(5_000L, 30_000L))
        fun valid() = canSwitch() && ownsRoute(service, generation, network) && currentProfileGuid == guid &&
            currentConfig === profile && pendingAetherHandover.get() == null && SystemClock.elapsedRealtime() < limit
        if (!valid() || !AetherCoreManager.supportsLiveSwitch() || candidate.scanFallback) return
        val live = AetherCoreManager.startLiveRoute(candidate.core, candidate.keys) ?: return
        var committed = false
        try {
            val ok = withTimeoutOrNull(limit - SystemClock.elapsedRealtime()) {
                AetherRouteRefresh.confirmLiveRoute(service, profile, live, trace) != null &&
                    valid() && validateTrial(service, profile, live, candidate.core, candidate.result, trace)
            } == true
            if (!ok || !valid() || MmkvManager.decodeServerConfig(guid) != original) return
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (!valid() || !AetherCoreManager.commitLiveRoute(live, candidate.core, candidate.result,
                        reason = "interactive_refresh")) return@withContext
                committed = true
                currentAether = candidate.core
                currentAetherKeys = candidate.keys
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_AETHER_ROUTE_SWITCHED, AetherScanner.encode(candidate.result), guid)
            }
            if (!committed || !persist) return
            val updated = original.copy().also { AetherScanner.applyScan(it, candidate.result, replaceUserSni = true) }
            val saved = saveSharedLiveEndpoint(guid, original, updated, candidate.result, AetherRouteRefresh.read().ipv6Only, trace) {
                ownsRoute(service, generation, network) && currentAether === candidate.core
            }
            trace.log("interactive_refresh committed=true saved=$saved")
            if (saved) MessageHelper.sendMsg2UI(service, AppConfig.MSG_SERVERS_CHANGED, "")
            else VpnDiagnosticJournal.recordOperational("route_persistence outcome=conflict source=interactive")
        } finally {
            if (!committed) AetherCoreManager.discardTrial(live)
        }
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
            val network = debugReportUplink(service)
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

    private fun retryNextExit(guid: String, generation: Long, reason: String): Boolean {
        val service = getService() ?: return false
        val owner = networkMonitor ?: return false
        val exit = currentAether?.exit ?: return false
        if (currentConfig?.configType != EConfigType.AETHER || currentProfileGuid != guid ||
            MmkvManager.getSelectServer() != guid || generation != aetherGeneration.get() ||
            exitSession?.plan?.pinned == true || directExitFallbackGuid == guid ||
            (exit.node == null && exit.embeddedNode == null) ||
            !claimReload(owner)) return false
        val session = exitSession
        session?.advance()
        if (session?.node == null) directExitFallbackGuid = guid
        VpnDiagnosticJournal.recordOperational("aether_startup fallback reason=$reason direct=${session?.node == null}")
        reloadCore(owner)
        return true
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
        if (retryNextExit(guid, generation, "exit")) return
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
        stopWithDiagnosticReason(control, "aether_exit_unrecovered")
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        healJob?.cancel()
        healJob = null
        connectionTestScope.coroutineContext.cancelChildren()
        val service = getService() ?: return false
        // Invalidate readiness already queued on the main executor before tearing anything down.
        val stoppedGeneration = aetherGeneration.incrementAndGet()
        quotaWatch?.cancel()
        quotaWatch = null
        exitSession = null
        ManagedExits.markActive(null)
        AetherRouteRefresh.daemonMonitor = null
        networkMonitor?.unregister()
        networkMonitor = null
        currentVpnInterface = null
        currentCoreContent = null
        activeProxyPort = null
        // First, so that nothing further down posts the notification again: the proxy-only and the
        // root service tear down in onDestroy, out of the foreground already, where a post outlives them.
        NotificationManager.cancelNotification()
        cancelAetherWarmUp()
        routeDiagnostics = null
        AetherCoreManager.stop()

        if (isRunning()) {
            aetherScope.launch {
                try {
                    synchronized(coreController) {
                        if (aetherGeneration.get() == stoppedGeneration && isRunning()) {
                            flushDecoyQuota(service)
                            coreController.stopLoop()
                        }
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

        if (silentTlsRestartFor(currentProfileGuid) == null) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
        }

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
            deferHandover = { monitor ->
                val profile = currentConfig
                if (networkMonitor === monitor && profile != null &&
                    supportsScheduledRoute(service, profile, currentAether) && AetherCoreManager.supportsLiveSwitch() &&
                    aetherTunnelRecoveryJob?.isActive == true
                ) {
                    pendingAetherHandover.set(monitor to aetherGeneration.get())
                    smartRecoveryBudget.reset()
                    true
                } else false
            },
            describe = { "$runMode, guid=${MmkvManager.getSelectServer()}" },
        ).also { it.register(); AetherRouteRefresh.daemonMonitor = it }
    }

    /**
     * Claims the reload a handover seen by [askedBy] asks for, and marks it under way, so that a second
     * handover does not begin one as well: only while [askedBy] is the service's monitor still, Xray runs
     * and no reload is under way. The handover rule of NetworkMonitor: it calls this under the gate its
     * unregister() closes first, so no reload is claimed once that has returned, and it has to be short. A
     * stop unregisters and clears the monitor and a new start brings its own, so a handover of an earlier
     * monitor reloads nothing; a stop that comes during the reload is told by goesOn and afterwards.
     */
    @Synchronized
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
    private fun reloadCore(askedBy: NetworkMonitor, preserveVpnOnFailure: Boolean = false): Boolean {
        val service = getService() ?: run {
            isReloading = false
            return false
        }

        if (preserveVpnOnFailure) return reloadActiveXrayForHeal(askedBy)
        try {
            val tunFd = currentVpnInterface

            connectionTestScope.coroutineContext.cancelChildren()
            VpnDiagnosticJournal.record("xray_reload_started generation=${aetherGeneration.get()}")
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            synchronized(coreController) {
                flushDecoyQuota(service)
                coreController.stopLoop()
            }
            if (launchCore(service, tunFd, isReload = true, goesOn = { ReloadOutcome.goesOn(askedBy = askedBy, current = networkMonitor) })) {
                LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
                VpnDiagnosticJournal.record("xray_reload_finished running=${isRunning()}")
            } else {
                LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload given up, the service was stopped while the configuration was built or the Aether ports were checked")
            }
        } catch (e: Exception) {
            VpnDiagnosticJournal.record("xray_reload_failed error=${e.javaClass.simpleName}")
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

    private fun reloadActiveXrayForHeal(owner: NetworkMonitor): Boolean {
        try {
            val content = currentCoreContent ?: return false
            val tunnel = currentVpnInterface ?: return false
            val generation = aetherGeneration.get()
            val fd = if (SettingsManager.isUsingHevTun()) 0 else tunnel.fd
            return synchronized(coreController) {
                if (networkMonitor !== owner || aetherGeneration.get() != generation || currentVpnInterface !== tunnel) {
                    return@synchronized false
                }
                xrayReloadEpoch.incrementAndGet()
                VpnDiagnosticJournal.record("xray_reload_started generation=$generation reason=heal_ladder")
                if (quotaSession != null) queryAllOutboundTrafficStats()
                coreController.stopLoop()
                repeat(2) { attempt ->
                    if (networkMonitor !== owner || aetherGeneration.get() != generation || currentVpnInterface !== tunnel) {
                        return@synchronized false
                    }
                    try {
                        coreController.startLoop(content, fd)
                        if (isRunning()) {
                            VpnDiagnosticJournal.record("xray_reload_finished running=true reason=heal_ladder")
                            return@synchronized true
                        }
                    } catch (error: Exception) {
                        VpnDiagnosticJournal.record("heal_reload_restore attempt=${attempt + 1} error=${error.javaClass.simpleName}")
                        if (isRunning()) return@synchronized true
                    }
                }
                VpnDiagnosticJournal.record("xray_reload_finished running=false reason=heal_ladder")
                false
            }
        } catch (error: Exception) {
            VpnDiagnosticJournal.record("heal_reload_restore error=${error.javaClass.simpleName}")
            return false
        } finally {
            isReloading = false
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
            stopWithDiagnosticReason(control, "xray_reload_left_core_stopped")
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
                synchronized(coreController) {
                    flushDecoyQuota(service)
                    coreController.stopLoop()
                }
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
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> = synchronized(coreController) {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return@synchronized emptyList()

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
        quotaSession?.let { session ->
            val bytes = result.filter { it.tag in session.tags }.sumOf { it.value.coerceAtLeast(0L) }
            DecoyDailyQuota.add(session.key, bytes)
        }
        result
    }

    private fun managedDecoyQuota(profile: ProfileItem, content: String): QuotaSession? {
        if (profile.configType != EConfigType.VLESS && profile.configType != EConfigType.POLICYGROUP) return null
        val scope = DecoyDailyQuota.scope(profile.subscriptionId.orEmpty()) ?: return null
        val outbounds = org.json.JSONObject(content).optJSONArray("outbounds") ?: return null
        val tags = buildSet {
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(index) ?: continue
                val tag = outbound.optString("tag")
                if (tag != AppConfig.TAG_PROXY && !tag.startsWith("${AppConfig.TAG_PROXY}-${AppConfig.TAG_PROXY}-")) continue
                val mode = outbound.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optString("dialMode")
                if (DecoyCompatibility.isDecoyMode(mode)) add(tag)
            }
        }
        return if (tags.isEmpty()) null else QuotaSession(scope, DecoyDailyQuota.storageKey(scope), tags)
    }

    private fun enableQuotaStats(content: String): String = org.json.JSONObject(content).apply {
        put("stats", optJSONObject("stats") ?: org.json.JSONObject())
        val policy = optJSONObject("policy") ?: org.json.JSONObject().also { put("policy", it) }
        val system = policy.optJSONObject("system") ?: org.json.JSONObject().also { policy.put("system", it) }
        system.put("statsOutboundUplink", true).put("statsOutboundDownlink", true)
    }.toString()

    private fun watchDecoyQuota(service: Service, session: QuotaSession?, generation: Long) {
        quotaWatch?.cancel()
        quotaWatch = session?.let { quota ->
            aetherScope.launch {
                while (isActive && aetherGeneration.get() == generation) {
                    synchronized(coreController) {
                        if (quotaSession === quota && aetherGeneration.get() == generation &&
                            !NotificationManager.isSpeedNotificationRunning()) queryAllOutboundTrafficStats()
                    }
                    val status = withTimeoutOrNull(8_000L) { DecoyDailyQuota.refresh(service, quota.scope, reportKey = quota.key) }
                    if (status?.reached == true || (status == null && DecoyDailyQuota.reachedLocally(quota.scope))) {
                        withContext(Dispatchers.Main.immediate) {
                            if (getService() === service && aetherGeneration.get() == generation) {
                                stopWithDiagnosticReason(serviceControl?.get(), "decoy_daily_limit")
                                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE,
                                    service.getString(R.string.decoy_daily_reached))
                            }
                        }
                        return@launch
                    }
                    val nearLimit = status != null && status.limit > 0 && status.limit - status.used < 250_000_000L
                    delay(if (nearLimit) 5_000L else 15_000L)
                }
            }
        }
    }

    private fun flushDecoyQuota(service: Service) {
        val quota = quotaSession ?: return
        try {
            queryAllOutboundTrafficStats()
        } catch (error: Exception) {
            LogUtil.w(AppConfig.TAG, "Unable to sample final Decoy usage", error)
        } finally {
            quotaSession = null
        }
        quotaSyncScope.launch {
            withTimeoutOrNull(8_000L) { DecoyDailyQuota.refresh(service.applicationContext, quota.scope, reportKey = quota.key) }
        }
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests the primary URL first, with a fallback, while resolving the exit IP independently.
     */
    private fun measureV2rayDelay(requestId: String, afterScheduledSwitch: Boolean = false, afterTlsRestart: Boolean = false) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        if (afterScheduledSwitch || afterTlsRestart) {
            if (afterTlsRestart) {
                connectionTestScope.coroutineContext.cancelChildren()
            } else if (isAetherWarmingUp() || connectionTestScope.coroutineContext[Job]?.children?.any { it.isActive } == true) {
                return
            }
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_STARTED, "", requestId)
        } else {
            connectionTestScope.coroutineContext.cancelChildren()
        }
        connectionTestScope.launch {
            if (!afterTlsRestart && currentAether != null && isAetherWarmingUp()) {
                val reason = if (AetherCoreManager.isRunning) R.string.aether_core_connecting else R.string.aether_core_stopped
                val stalled = ConnectionTestResult(delayMillis = -1L, errorMessage = service.getString(reason))
                withContext(Dispatchers.Main.immediate) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, stalled, requestId)
                }
                return@launch
            }

            val startedAt = android.os.SystemClock.elapsedRealtime()
            val generation = aetherGeneration.get()
            val testedEpoch = xrayReloadEpoch.get()
            val testedProfile = currentConfig
            val testedGuid = currentProfileGuid
            val isAether = testedProfile?.configType == EConfigType.AETHER
            val isSniSpoof = !isAether && testedProfile?.dialMode?.trim()
                ?.startsWith("Decoy222.", ignoreCase = true) == true
            val route = AetherCoreManager.routeSnapshot().takeIf { isAether }
            val network = routeLearningNetwork
            val core = currentAether
            val probeTimeout = when {
                core != null -> AETHER_CONNECTION_TEST_TIMEOUT_MS
                testedProfile?.let {
                    it.security == AppConfig.TLS &&
                        (it.network == "ws" || (it.network == "xhttp" && it.serverPort == "2096"))
                } == true -> 6_000
                else -> QUICK_CONNECTION_TEST_TIMEOUT_MS
            }
            if (isAether) {
                // Do not sample a trial backend or cross an in-flight repair.
                if (withTimeoutOrNull(4_500L) { aetherSwitchMutex.withLock { true } } != true) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@launch
                }
                if (testedEpoch != xrayReloadEpoch.get() || currentAether !== core || isReloading ||
                    !isRunning() || generation != aetherGeneration.get()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@launch
                }
            }
            var measuredDelay = -1L
            var exitReady = false
            measureConnectionResults(
                requireTargetDelay = isAether,
                measureDelay = {
                    if (afterScheduledSwitch) {
                        withTimeoutOrNull(QUICK_CONNECTION_TEST_TIMEOUT_MS.toLong()) { measureCurrentDelay() }
                            ?: ConnectionTestResult(delayMillis = -1L)
                    } else {
                        val original = measureCurrentDelay(timeoutMs = probeTimeout)
                        if (original.delayMillis < 0 && isAether && exitSession?.node != null &&
                            core != null && currentAether === core && testedEpoch == xrayReloadEpoch.get() &&
                            ownsRoute(service, generation, null)) {
                            measureCurrentDelay(timeoutMs = probeTimeout, managedRouteFallback = true)
                        } else original
                    }
                },
                measureEndpoint = {
                    if (afterScheduledSwitch) null else SpeedtestManager.getRemoteIPInfo(
                        timeoutMs = if (isAether) EXIT_IP_TEST_TIMEOUT_MS else minOf(probeTimeout, 3_000),
                    ).also {
                        exitReady = it?.ipAddress != null
                        if (isAether) VpnDiagnosticJournal.recordOperational(
                            "exit_ip_lookup ready=$exitReady elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} timeout_ms=$EXIT_IP_TEST_TIMEOUT_MS",
                        )
                    }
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
                        aetherGeneration.get() == generation && currentConfig === testedProfile && currentAether === core &&
                        testedEpoch == xrayReloadEpoch.get()
                    ) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                        LogUtil.i(AppConfig.TAG, "Connection test: elapsed_ms=$elapsed delay_ms=${result.delayMillis} " +
                            "delay_ready=${!result.delayPending} exit_ip_ready=${result.ipAddress != null}")
                        if (afterScheduledSwitch) {
                            LogUtil.i(AppConfig.TAG, "Scheduled route: post-switch probe passed=${result.delayMillis >= 0}, elapsed=${elapsed}ms")
                        }
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT,
                            result.copy(isAether = isAether, isSniSpoof = isSniSpoof), requestId)
                        if (!result.delayPending && result.delayMillis >= 0) measuredDelay = result.delayMillis
                    } else {
                        LogUtil.i(AppConfig.TAG, "Connection test: result discarded reason=connection_changed")
                        MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    }
                }
            }
            if (!afterScheduledSwitch && isAether && ownsRoute(service, generation, null) && currentAether === core) {
                val pingEvent = "card_ping generation=$generation result=${if (measuredDelay >= 0L) "passed" else "failed"} " +
                    "delay_ms=$measuredDelay elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
                if (afterTlsRestart) VpnDiagnosticJournal.recordOperational(pingEvent)
                else VpnDiagnosticJournal.record(pingEvent)
            }
            if (testedEpoch != xrayReloadEpoch.get() || currentAether !== core) return@launch
            if (isAether && !afterScheduledSwitch && !exitReady) {
                VpnDiagnosticJournal.recordOperational("card_ping exit_ip_ready=false delay_ms=$measuredDelay history=skipped")
            }
            if (measuredDelay >= 0 && exitReady && route != null && core != null &&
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
                            AetherRouteHistory.forNetwork(identity.asn, core.protocol, transport)
                                ?.recordSuccess(candidate.copy(masqueSni = route.sni), delay)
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
        managedRouteFallback: Boolean = false,
    ): ConnectionTestResult {
        val proxyPort = if (quick && activeProxyPort != null) activeProxyPort else if (quick &&
            currentConfig?.configType != EConfigType.CUSTOM && SettingsManager.isLocalProxyKept()
        ) {
            SettingsManager.getHttpPort().takeIf { it in 1..65535 }
        } else null
        val primary = SettingsManager.getDelayTestUrl()
        val fallback = SettingsManager.getDelayTestUrl(true)
        val profile = currentConfig
        val switchedPort = AetherCoreManager.switchedRoutePort()
        val targets = listOf(primary, fallback, AppConfig.DELAY_TEST_URL_CLOUDFLARE).distinct()
        if (quick && profile?.configType == EConfigType.AETHER &&
            (managedRouteFallback || (proxyPort == null && switchedPort != null))) {
            val routePort = switchedPort ?: currentAether?.port
                ?: return ConnectionTestResult(delayMillis = -1L)
            val service = getService() ?: return ConnectionTestResult(delayMillis = -1L)
            val urls = targets
            val trace = AetherRouteRefresh.Companion.Trace("live-card-ping")
            val routeLabel = AetherCoreManager.routeSnapshot()?.candidate?.let(trace::routeId) ?: "active"
            fun report(message: String) {
                LogUtil.i(AppConfig.TAG, "Aether card ping: route=$routeLabel backend_port=$routePort $message")
            }
            report("start timeout_ms=$timeoutMs")
            val result = try {
                withTimeoutOrNull(timeoutMs.toLong()) {
                    AetherRouteRefresh.measureLiveRoutePing(service, profile, routePort, urls, timeoutMs, ::report)
                } ?: run {
                    report("probe_failed reason=deadline")
                    -1L
                }
            } catch (cancelled: CancellationException) {
                report("cancelled")
                throw cancelled
            } catch (error: Exception) {
                report("probe_failed reason=${error.javaClass.simpleName}")
                -1L
            }
            report("finished outcome=${if (result >= 0L) "passed" else "failed"} delay_ms=$result")
            return ConnectionTestResult(delayMillis = if (result == 0L) 1L else result)
        }
        if (proxyPort != null) {
            val username = SettingsManager.getSocksUsername()
            val password = SettingsManager.getSocksPassword()
            val urls = targets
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

        for (url in targets) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            try {
                val delay = coreController.measureDelay(url)
                if (delay >= 0) return ConnectionTestResult(delayMillis = delay.coerceAtLeast(1L))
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

    private fun stopWithDiagnosticReason(control: ServiceControl?, reason: String) {
        if (control is CoreVpnService) control.stopWithReason(reason) else control?.stopService()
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
                        if (warmingUp && silentTlsRestartFor(currentProfileGuid) == null) {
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
                    silentTlsRestart = null
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    stopWithDiagnosticReason(serviceControl, "stop_command")
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                }

                AppConfig.MSG_STATE_RESTART -> {
                    val restartMarker = intent.getStringExtra("content").orEmpty()
                    val tlsRestart = restartMarker.startsWith(INSTAGRAM_TLS_RESTART_PREFIX)
                    val restartGuid = if (tlsRestart) currentProfileGuid ?: return else null
                    if (tlsRestart && (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null)) {
                        VpnDiagnosticJournal.recordOperational("instagram_tls_reconnect outcome=skipped reason=refresh_in_progress")
                        return
                    }
                    if (tlsRestart && (serviceControl !is CoreVpnService || !isRunning() ||
                        restartMarker.removePrefix(INSTAGRAM_TLS_RESTART_PREFIX).toLongOrNull() != aetherGeneration.get() ||
                        MmkvManager.getSelectServer() != restartGuid)
                    ) {
                        VpnDiagnosticJournal.record("instagram_tls_reconnect outcome=skipped reason=session_changed")
                        return
                    }
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    val quietRestart = restartGuid?.let { SilentTlsRestart(it, SystemClock.elapsedRealtime() + 90_000L) }
                    if (quietRestart != null) silentTlsRestart = quietRestart
                    aetherScope.launch {
                        try {
                            if (tlsRestart && (silentTlsRestart !== quietRestart || !isRunning() || isReloading ||
                                restartGuid != currentProfileGuid || pendingAetherHandover.get() != null ||
                                restartMarker.removePrefix(INSTAGRAM_TLS_RESTART_PREFIX).toLongOrNull() != aetherGeneration.get())) {
                                if (silentTlsRestart === quietRestart) silentTlsRestart = null
                                return@launch
                            }
                            if (tlsRestart && (AetherCardRefreshGuard.active() || immediateRouteRefresh.get() != null)) {
                                if (silentTlsRestart === quietRestart) silentTlsRestart = null
                                VpnDiagnosticJournal.recordOperational("instagram_tls_reconnect outcome=skipped reason=refresh_in_progress")
                                return@launch
                            }
                            stopWithDiagnosticReason(serviceControl, if (tlsRestart) "instagram_tls_restart" else "restart_command")
                            delay(500L)
                            if (!tlsRestart || (silentTlsRestart === quietRestart && MmkvManager.getSelectServer() == restartGuid)) {
                                LauncherManager.startService(serviceControl.getService(), restartGuid, silentStart = tlsRestart)
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_AETHER_CONNECTED_RADAR -> {
                    val parts = intent.getStringExtra("content")?.split('|', limit = 4) ?: return
                    if (parts.size < 3) return
                    val mode = com.v2ray.ang.enums.AetherScanMode.values().firstOrNull { it.name == parts[1] } ?: return
                    val radar = RadarRequest(parts[0], mode, parts[2] == "true", parts.getOrNull(3))
                    val service = serviceControl.getService()
                    if (radar.guid != currentProfileGuid || !isRunning()) {
                        radar.finish(service, "session_changed")
                        return
                    }
                    if (!pendingRadar.compareAndSet(null, radar)) {
                        radar.finish(service, "busy")
                        return
                    }
                    // A completed refresh worker must not leave the request without a consumer.
                    val profile = currentConfig
                    if (aetherRefreshJob?.isActive != true && !isAetherWarmingUp() && !isReloading &&
                        profile != null && supportsScheduledRoute(service, profile, currentAether)) {
                        startRouteRefresh(service, radar.guid)
                    }
                    aetherScope.launch {
                        while (pendingRadar.get() === radar && SystemClock.elapsedRealtime() < radar.expires) {
                            if (getService() !== service || currentProfileGuid != radar.guid) break
                            delay(250L)
                        }
                        if (pendingRadar.compareAndSet(radar, null)) radar.finish(service, "queue_timeout")
                    }
                }

                AppConfig.MSG_MANAGED_RADAR_APPLY -> {
                    if (isRunning() && intent.getStringExtra("content") == currentProfileGuid) {
                        pendingPanelRoute.set(currentProfileGuid)
                    }
                }

                AppConfig.MSG_AETHER_ACTIVE_SNI -> {
                    val core = currentAether
                    if (isOrderedBroadcast && core != null && isRunning() && !isReloading && !isAetherWarmingUp() &&
                        intent.getStringExtra("content") == currentProfileGuid
                    ) {
                        val active = AetherCoreManager.routeSnapshot()?.sni
                            ?: AetherCoreManager.valueAfter(AetherCoreManager.activeRoute(core).arguments, "--masque-sni")
                        active?.let {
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

                AppConfig.MSG_AETHER_LIVE_SWITCH -> {
                    if (BuildConfig.DEBUG && aetherRefreshJob?.isActive == true && AetherCoreManager.supportsLiveSwitch()) {
                        requestLiveSwitch.set(true)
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
                    wakeSignal.trySend(Unit)
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    wakeSignal.trySend(Unit)
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}





