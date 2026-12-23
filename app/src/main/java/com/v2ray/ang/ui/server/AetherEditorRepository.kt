package com.v2ray.ang.ui.server

import android.content.Context
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.AetherExit
import com.v2ray.ang.core.AetherExitNode
import com.v2ray.ang.core.AetherIdentityManager
import com.v2ray.ang.core.AetherIdentityStatus
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.core.ExitNodeOutbound
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherKeyKind
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.ControlPanelRepository
import com.v2ray.ang.handler.ProSubscriptionStore
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.proGroupNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The daemon's live Aether session; [protocol] is null when only its listener could be seen. */
data class AetherSession(val protocol: AetherProtocol?) {

    /** A scan opens a second tunnel on the scanned protocol's key, which disturbs a session using that key. */
    fun disturbedByScanOf(protocol: AetherProtocol): Boolean =
        this.protocol == null || AetherIdentityManager.sharesIdentity(protocol, this.protocol)

    /**
     * Whether the session uses a key that new keys of [kind] would replace; one whose protocol is unknown
     * may use any. The keys of the other protocols can change under it.
     */
    fun usesKeysOf(kind: AetherKeyKind): Boolean =
        protocol == null || AetherIdentityManager.filesOf(protocol).any { it in AetherIdentityManager.filesOf(kind) }
}

interface AetherEditorSource {
    suspend fun isCoreAvailable(): Boolean
    suspend fun syncConnectionPolicy(group: String) = Unit
    suspend fun scanMasqueSni(profile: ProfileItem, names: List<String>): Pair<AetherScanResult, List<Pair<String, Long>>>? = null

    /** The daemon's live Aether session, scanning or connected, or null; every Aether profile shares its key files. */
    suspend fun activeSession(): AetherSession?
    suspend fun scan(profile: ProfileItem, onOutput: (String) -> Unit): AetherScanResult?
    suspend fun scanMany(profile: ProfileItem, onOutput: (String) -> Unit, onCandidates: (List<String>) -> Unit): AetherScanResult? =
        scan(profile, onOutput)
    suspend fun scanForConverter(profile: ProfileItem): AetherScanResult? = scan(profile) {}
    fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long =
        java.util.concurrent.TimeUnit.SECONDS.toMillis(AetherSpeedSettings.radarTimeoutSeconds(verified))
    suspend fun scanFromRadar(profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? = null
    suspend fun scanProActivation(profile: ProfileItem, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? = null
    suspend fun scanVerifiedFromRadar(profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? = null
    suspend fun scanFromLightning(profile: ProfileItem): AetherScanResult? = null
    suspend fun scanForHomeSetup(profile: ProfileItem): List<AetherScanResult> = emptyList()
    suspend fun scanForProfileAction(profile: ProfileItem, rebuild: Boolean): AetherScanResult? = null
    suspend fun scanForCardRefresh(profile: ProfileItem, budgetMs: Long): AetherScanResult? =
        scanForProfileAction(profile, rebuild = false)
    suspend fun rankEndpoints(profile: ProfileItem, result: AetherScanResult): AetherScanResult? = null
    suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) {
        kotlinx.coroutines.coroutineScope {
            profiles.forEachIndexed { index, profile ->
                launch { onResult(index, kotlinx.coroutines.withTimeoutOrNull(10_000L) { scanMany(profile, {}, {}) }) }
            }
        }
    }
    suspend fun identityStatus(protocol: AetherProtocol): AetherIdentityStatus

    /** Which of [files], key files of the identity folder, are not there or not readable as keys. */
    suspend fun missingKeys(files: List<String>): List<String>

    /** The Aether listen port of the settings, which every core of a profile listens on. */
    suspend fun listenPort(): Int

    /**
     * The loopback ports the core of a profile cannot listen on, see [AetherFmt.normalize]: the local proxy's, and the
     * port of the inbound the core dials out through.
     */
    suspend fun takenPorts(): Set<Int>

    /** The names of the profiles a core can dial out through in place of freedom, see [AetherExit.nodes]. */
    suspend fun exitNodes(): List<AetherExitNode>

    /** What the profile named [name] gives as the exit-node now, see [CoreOutboundBuilder.toOutboundOfNode]. */
    suspend fun findExitNode(name: String): ExitNodeOutbound

    /** What the profile named [name] gives as the Outrole now, see [CoreOutboundBuilder.toOutboundOfOutrole]. */
    suspend fun findOutrole(name: String): ExitNodeOutbound
}

class AetherEditorRepository(private val context: Context) : AetherEditorSource {

    override suspend fun isCoreAvailable(): Boolean =
        withContext(Dispatchers.IO) { AetherCoreManager.isSupported(context) }

    // The daemon is the only authority on its state, so this looks for its core process and its
    // listener instead of a UI-side flag; see [sessionOf].
    override suspend fun activeSession(): AetherSession? = withContext(Dispatchers.IO) {
        sessionOf(AetherCoreManager.sessionProtocol(context), AetherCoreManager.canListProcesses()) {
            AetherCoreManager.answersSocks(AetherCoreManager.socksPort)
        }
    }

    override suspend fun scan(profile: ProfileItem, onOutput: (String) -> Unit): AetherScanResult? =
        AetherScanner.scan(context, profile, onOutput)

    override suspend fun scanMany(profile: ProfileItem, onOutput: (String) -> Unit, onCandidates: (List<String>) -> Unit): AetherScanResult? =
        AetherScanner.scan(context, profile, onOutput, onCandidates)

    override suspend fun scanForConverter(profile: ProfileItem): AetherScanResult? =
        AetherScanner.scan(context, profile, timeoutMs = 35_000L)

    override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long =
        AetherRouteRefresh.radarBudgetMs(profile, verified)

    override suspend fun syncConnectionPolicy(group: String) {
        val token = ProSubscriptionStore.tokenFor(group)
        if (proGroupNumber(group) > 0 && token == null) return
        val panel = ControlPanelRepository(context, AetherRouteRefresh.directNetwork(context))
        val data = withTimeoutOrNull(4_000L) { panel.syncConnectionPolicy(token, receipt = null) } ?: return
        if (ProSubscriptionStore.tokenFor(group) != token) return
        val previous = ManagedConnectionPolicy.read(group)
        val updated = ManagedConnectionPolicy.receive(data, previous, System.currentTimeMillis())
        if (updated != null && updated != previous) updated.save(group)
    }

    override suspend fun scanMasqueSni(profile: ProfileItem, names: List<String>): Pair<AetherScanResult, List<Pair<String, Long>>>? =
        AetherRouteRefresh.scanEditorMasqueSni(context, profile, names)

    override suspend fun scanFromRadar(profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? =
        AetherRouteRefresh.scanForProfileAction(context, profile, verified, ipv6Only, radarBudgetMs = budgetMs, allowUnverified = false)

    override suspend fun scanProActivation(profile: ProfileItem, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? =
        AetherRouteRefresh.scanForProfileAction(context, profile, false, ipv6Only,
            radarBudgetMs = budgetMs, allowUnverified = false, managedExitOnly = true)

    override suspend fun scanVerifiedFromRadar(profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long): AetherScanResult? {
        val network = AetherRouteRefresh.directNetwork(context) ?: throw java.io.IOException("No direct network for panel scan")
        val route = AetherRouteRefresh.scanForProfileAction(
            context, profile, verified, ipv6Only, radarBudgetMs = budgetMs, allowUnverified = false, panelScan = true,
        )
        if (AetherRouteRefresh.directNetwork(context) != network) throw java.io.IOException("Network changed during panel scan")
        return route
    }

    override suspend fun scanFromLightning(profile: ProfileItem): AetherScanResult? =
        AetherRouteRefresh.scanForProfileAction(context, profile, rebuild = true, quickLightning = true, allowUnverified = false)

    override suspend fun scanForHomeSetup(profile: ProfileItem): List<AetherScanResult> {
        val speed = AetherSpeedSettings.quickScanDefaults.forQuickScan(30).forRouteHealth()
        return AetherRouteRefresh.testProfile(context, profile, speed,
            targetCount = AetherRouteRefresh.REFRESH_CANDIDATES, useProfileKeys = true,
            trigger = "home-setup", fallbackPing = false, requireFullDownload = true, allowScanFallback = true)
            .filter { it.points != null || it.scanFallback }
            .map { it.route }
    }

    override suspend fun scanForProfileAction(profile: ProfileItem, rebuild: Boolean): AetherScanResult? =
        AetherRouteRefresh.scanForProfileAction(context, profile, rebuild)

    override suspend fun scanForCardRefresh(profile: ProfileItem, budgetMs: Long): AetherScanResult? =
        AetherRouteRefresh.scanForProfileAction(context, profile, rebuild = false, actionBudgetMs = budgetMs)

    override suspend fun rankEndpoints(profile: ProfileItem, result: AetherScanResult): AetherScanResult? =
        AetherScanner.rankEndpoints(context, profile, result)

    override suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) =
        AetherScanner.scanReferences(context, profiles, onResult)

    override suspend fun identityStatus(protocol: AetherProtocol): AetherIdentityStatus =
        AetherIdentityManager.status(context, protocol)

    override suspend fun missingKeys(files: List<String>): List<String> = AetherIdentityManager.missing(context, files)

    companion object {
        /**
         * The live session told by the [protocol] its core process names, which covers the scanning
         * phase, before the listener exists. Only where the processes cannot be listed does a listener
         * on the Aether port, which [listenerAnswers] tells, stand in for it, and then the protocol stays
         * unknown: elsewhere that listener is the core of a latency test, which listens on the same port.
         */
        internal fun sessionOf(protocol: AetherProtocol?, processesListed: Boolean, listenerAnswers: () -> Boolean): AetherSession? =
            protocol?.let(::AetherSession) ?: AetherSession(protocol = null).takeIf { !processesListed && listenerAnswers() }
    }

    override suspend fun listenPort(): Int = withContext(Dispatchers.IO) { AetherCoreManager.socksPort }

    override suspend fun takenPorts(): Set<Int> =
        withContext(Dispatchers.IO) { SettingsManager.getLocalProxyPorts() + AetherCoreManager.secondarySocksPort }

    override suspend fun exitNodes(): List<AetherExitNode> = withContext(Dispatchers.IO) { AetherExit.nodes() }

    override suspend fun findExitNode(name: String): ExitNodeOutbound =
        withContext(Dispatchers.IO) { CoreOutboundBuilder.toOutboundOfNode(name) }

    override suspend fun findOutrole(name: String): ExitNodeOutbound =
        withContext(Dispatchers.IO) { CoreOutboundBuilder.toOutboundOfOutrole(name) }
}
