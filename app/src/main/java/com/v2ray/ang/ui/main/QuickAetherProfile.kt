package com.v2ray.ang.ui.main

import android.content.Context
import androidx.annotation.StringRes
import com.v2ray.ang.R
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.core.AetherKeys
import com.v2ray.ang.core.AetherExit
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherRouteRefresh
import com.v2ray.ang.core.AetherRouteHistory
import com.v2ray.ang.core.AetherRouteRefresh.Companion.matchesEndpointFamily
import com.v2ray.ang.core.AetherKeysSettings
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.AetherIdentityManager
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.AetherSpeedSettings
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.core.ExitNodeOutbound
import com.v2ray.ang.core.VpnDiagnosticJournal
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherKeyKind
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanNetwork
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.ProfileStorageException
import com.v2ray.ang.ui.server.AetherEditorRepository
import com.v2ray.ang.ui.server.AetherEditorSource
import com.v2ray.ang.ui.server.AetherKeysRepository
import com.v2ray.ang.ui.server.AetherKeysSource
import com.v2ray.ang.ui.server.ProfileEditorRepository
import com.v2ray.ang.ui.server.ProfileEditorSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.AppConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

class QuickAetherProfile internal constructor(
    private val keys: AetherKeysSource,
    private val editor: AetherEditorSource,
    private val profiles: ProfileEditorSource,
    private val storeImported: suspend (ProfileItem) -> Boolean = {
        !profiles.storeProfile("", it).isNullOrEmpty()
    },
    private val validateOutrole: (ProfileItem) -> Boolean = {
        CoreOutboundBuilder.outroleOutboundOf(CoreOutboundBuilder.convert(it)) is ExitNodeOutbound.Built
    },
    private val storeRefreshed: (String, ProfileItem, ProfileItem) -> Boolean = MmkvManager::updateAetherEndpoint,
    private val prepareScanNetwork: suspend () -> Boolean = { true },
    private val storeBatchRefreshed: (Map<String, Pair<ProfileItem, ProfileItem>>) -> Boolean = MmkvManager::updateAetherEndpoints,
    private val prepareProfileActionNetwork: suspend () -> Boolean = prepareScanNetwork,
    private val prepareStartupNetwork: suspend () -> Boolean = { true },
    private val prepareManagedRadarNetwork: suspend () -> Boolean = prepareStartupNetwork,
    private val saveVerifiedNetworkSni: suspend (Long, String) -> Boolean = { _, _ -> false },
) {
    constructor(context: Context, allowVpnDisconnect: Boolean = true) : this(
        AetherKeysRepository(context),
        AetherEditorRepository(context),
        ProfileEditorRepository(),
        prepareScanNetwork = { AetherScanner.prepareNetwork(context, allowVpnDisconnect) },
        prepareProfileActionNetwork = { AetherScanner.prepareNetwork(context, allowVpnDisconnect, stopOwnService = true) },
        prepareStartupNetwork = { AetherScanner.prepareNetwork(context, allowVpnDisconnect = false) },
        prepareManagedRadarNetwork = { AetherRouteRefresh.directNetwork(context) != null },
        saveVerifiedNetworkSni = { asn, name ->
            val network = AetherRouteRefresh.directNetwork(context)
            network != null && com.v2ray.ang.core.AetherNetworkMemory.cached(context, network)?.asn == asn &&
                com.v2ray.ang.core.AetherNetworkMemory.saveVerifiedSni(asn, name)
        },
    )

    companion object {
        internal const val GLOBAL_SCAN_TIMEOUT_MS = AetherScanner.SCAN_TIMEOUT_MS
        internal fun canRefresh(profile: ProfileItem): Boolean =
            profile.configType == EConfigType.AETHER &&
                profile.aetherCommand.isNullOrBlank() &&
                !AetherFmt.usesRemovedCarrier(profile)
    }

    /** Returns the error to show, or null after the scanned profile has been saved. */
    @StringRes
    suspend fun create(onProgress: (Int) -> Unit = {}): Int? {
        if (!prepareScanNetwork()) return R.string.aether_scan_disconnect_vpn
        renewKeys(AetherKeyKind.ALL, onProgress)?.let { return it }
        val profile = ProfileItem.create(EConfigType.AETHER).apply {
            remarks = "Aether WARP"
            aetherProtocol = AetherProtocol.MASQUE.type
            aetherTransport = AetherTransport.HTTP2.type
            aetherIpVersion = AetherIpVersion.DUAL.type
            aetherScanMode = AetherScanMode.BALANCED.type
        }
        onProgress(R.string.aether_action_scanning)
        scan(profile)?.let { return it }
        onProgress(R.string.aether_progress_saving)
        return if (profiles.storeProfile("", profile).isNullOrEmpty()) R.string.toast_failure else null
    }

    @StringRes
    internal suspend fun refresh(guid: String, onProgress: (Int) -> Unit): Int? = refresh(guid, false, onProgress = onProgress)

    internal suspend fun refresh(
        guid: String, rebuild: Boolean, startedNanos: Long = System.nanoTime(), onProgress: (Int) -> Unit,
    ): Int? {
        val original = withContext(Dispatchers.IO) { profiles.loadProfile(guid) } ?: return R.string.toast_failure
        if (!canRefresh(original)) return R.string.toast_failure
        val policy = ManagedConnectionPolicy.read(original.subscriptionId)
        val usesSniRace = policy?.masqueSniCandidates(original).orEmpty().isNotEmpty()
        if (policy?.flag(if (rebuild) "lightningEnabled" else "cardEnabled") == false) return R.string.aether_card_route_kept
        fun remainingMs() = AetherSpeedSettings.superTurbo.cycleTimeoutMs -
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        suspend fun preparationError(): Int = when {
            usesSniRace -> if (prepareStartupNetwork()) 0 else R.string.aether_scan_disconnect_vpn
            !prepareProfileActionNetwork() -> R.string.aether_scan_disconnect_vpn
            !awaitProfileScanReady(original) -> R.string.aether_scan_blocked
            else -> 0
        }
        val error = if (rebuild) preparationError() else withTimeoutOrNull(remainingMs()) { preparationError() }
        if (error == null) return R.string.aether_scan_failed
        if (error != 0) return error
        val exit = original.aetherExitNode?.trim().orEmpty()
        if (exit.isNotEmpty() && editor.findExitNode(exit) !is ExitNodeOutbound.Built) {
            return R.string.aether_scan_failed
        }

        onProgress(R.string.aether_import_progress_working)
        val updated = original.copy()
        if (rebuild) {
            if (policy?.flag("lightningRenewKeys") != false && (!usesSniRace || editor.activeSession() == null)) {
                val keyKind = keyKindFor(original) ?: return R.string.toast_failure
                renewKeys(keyKind, onProgress)?.let { return it }
            }
            onProgress(R.string.aether_action_scanning)
            updated.aetherEndpointCount = AetherRouteRefresh.LIGHTNING_CANDIDATES
            updated.aetherScanMode = AetherScanMode.TURBO.type
        } else {
            val needed = AetherIdentityManager.filesNeededBy(AetherCoreManager.buildArguments(original, 0, scan = true))
            if (editor.missingKeys(needed).isNotEmpty()) return R.string.aether_scan_failed
        }
        val result = if (rebuild) editor.scanFromLightning(updated)
        else withTimeoutOrNull(remainingMs()) {
            editor.scanForCardRefresh(updated, (remainingMs() - 250L).coerceAtLeast(0L))
        }
        if (result == null) {
            return R.string.aether_scan_failed
        }
        AetherScanner.applyScan(updated, result)
        // A verified route can still be selected if the cycle ends before three routes pass.
        onProgress(R.string.aether_progress_saving)
        val saved = withContext(Dispatchers.IO) { storeRefreshed(guid, original, updated) }
        return R.string.toast_failure.takeUnless { saved }
    }

    internal data class ImportResult(val count: Int, @StringRes val error: Int? = null)

    internal suspend fun prepareConverterProfile(template: ProfileItem): ProfileItem? {
        if (!prepareScanNetwork()) return null
        val kind = keyKindFor(template) ?: return null
        if (renewKeys(kind) != null) {
            LogUtil.w(AppConfig.TAG, "Converter key renewal failed for ${template.remarks}")
            return null
        }
        val profile = template.copy(aetherEndpointCount = 5, aetherScanMode = AetherScanMode.IRONCLAD.type)
        val result = editor.scanForConverter(profile)
        if (result == null) {
            LogUtil.w(AppConfig.TAG, "Converter endpoint scan found no result for ${template.remarks}")
            return null
        }
        AetherScanner.applyScan(profile, result)
        return profile
    }

    internal suspend fun importLinks(lines: List<String>, onProgress: (Int) -> Unit): ImportResult =
        importLinks(lines, null, onProgress)

    internal suspend fun importLinks(lines: List<String>, subscriptionId: String?, onProgress: (Int) -> Unit): ImportResult {
        val links = setupLinks(lines, deferEmbeddedValidation = true)
        if (links.isEmpty()) return ImportResult(0, R.string.toast_failure)
        val (embedded, ordinary) = links.partition { it.profile.aetherEmbeddedExitNode != null }
        var imported = 0
        for ((profile, outrole) in embedded) {
            currentCoroutineContext().ensureActive()
            onProgress(R.string.aether_import_progress_finishing)
            if (storeImported(profile.copy(
                    aetherOutrole = null,
                    aetherEmbeddedOutrole = outrole,
                    aetherSetupPending = !hasEndpoint(profile),
                    subscriptionId = subscriptionId ?: profile.subscriptionId,
                ))) imported++
        }
        if (ordinary.isEmpty()) {
            return ImportResult(imported, R.string.toast_failure.takeIf { imported != lines.size })
        }
        val result = scanAndImportLinks(
            lines.filterNot { AetherSetupLink.parse(it)?.profile?.aetherEmbeddedExitNode != null },
            ordinary, subscriptionId, onProgress,
        )
        return ImportResult(imported + result.count,
            result.error ?: R.string.toast_failure.takeIf { imported != embedded.size })
    }

    private suspend fun setupLinks(lines: List<String>, deferEmbeddedValidation: Boolean = false) = withContext(Dispatchers.IO) {
        lines.mapNotNull { line ->
            val link = AetherSetupLink.parse(line) ?: return@mapNotNull null
            if (AetherFmt.usesRemovedCarrier(link.profile)) return@mapNotNull null
            val outrole = link.outrole
            link.takeIf {
                outrole == null || (deferEmbeddedValidation && link.profile.aetherEmbeddedExitNode != null) || runCatching {
                    validateOutrole(outrole)
                }.getOrDefault(false)
            }
        }
    }

    internal suspend fun stageSubscriptionLinks(
        lines: List<String>,
        subscriptionId: String,
        previous: List<ProfileItem>,
    ): Boolean = stageSubscriptionLinks(lines, subscriptionId, previous, skipInvalid = false) != null

    internal suspend fun stageHomeSubscriptionLinks(
        lines: List<String>, subscriptionId: String, preparedRoutes: List<AetherScanResult>, skipInvalid: Boolean,
    ): Int? = stageSubscriptionLinks(lines, subscriptionId, emptyList(), skipInvalid, preparedRoutes)

    private suspend fun stageSubscriptionLinks(
        lines: List<String>,
        subscriptionId: String,
        previous: List<ProfileItem>,
        skipInvalid: Boolean,
        preparedRoutes: List<AetherScanResult> = emptyList(),
    ): Int? {
        val parsed = setupLinks(lines, deferEmbeddedValidation = true)
        if (!skipInvalid && parsed.size != lines.size) return null
        val links = if (com.v2ray.ang.handler.publicGlobalIdForGroup(subscriptionId) != null ||
            com.v2ray.ang.handler.proCustomIdForGroup(subscriptionId)?.startsWith("shared-") == true
        ) parsed.asReversed() else parsed
        val reusable = previous.filter { canRefresh(it) && it.aetherSetupPending != true && hasEndpoint(it) }
            .groupBy(::scanGroup)
        for ((profile, outrole) in links) {
            currentCoroutineContext().ensureActive()
            if (!hasEndpoint(profile)) {
                homeSetupRoute(profile, preparedRoutes)?.let { AetherScanner.applyScan(profile, it) }
            }
            val donor = reusable[scanGroup(profile)]?.firstOrNull()
            if (donor != null && !hasEndpoint(profile)) {
                profile.server = donor.server
                profile.serverPort = donor.serverPort
                profile.aetherWiwOuter = donor.aetherWiwOuter
                profile.aetherWiwInner = donor.aetherWiwInner
                profile.aetherEndpoints = donor.aetherEndpoints?.take(AetherScanner.endpointCount(profile))
                profile.description = AngConfigManager.generateDescription(profile)
            }
            profile.aetherSetupPending = !hasEndpoint(profile)
            if (!storeImported(profile.copy(
                    aetherOutrole = null,
                    aetherEmbeddedOutrole = outrole,
                    subscriptionId = subscriptionId,
                ))) return null
        }
        return links.size
    }

    private suspend fun awaitProfileScanReady(profile: ProfileItem): Boolean {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        return withTimeoutOrNull(2_500L) {
            while (editor.activeSession()?.disturbedByScanOf(protocol) == true) delay(100L)
            true
        } == true
    }

    internal suspend fun prepareHomeSetup(): List<String>? {
        val profile = commonScanProfile(AetherProtocol.MASQUE, AetherRouteRefresh.REFRESH_CANDIDATES)
        if (editor.activeSession() != null || !keys.isCoreAvailable() || !prepareStartupNetwork()) return null
        if (editor.missingKeys(requiredKeys(profile)).isNotEmpty() && renewKeys(AetherKeyKind.MASQUE) != null) return null
        return editor.scanForHomeSetup(profile).map(AetherScanner::encode).takeIf { it.isNotEmpty() }
    }

    /** Validate newly staged managed routes before the subscription replaces its previous profiles. */
    internal suspend fun verifyProEndpoints(guids: Collection<String>, onProgress: (Int) -> Unit): Boolean {
        val originals = withContext(Dispatchers.IO) {
            guids.mapNotNull { guid -> profiles.loadProfile(guid)?.takeIf(::canRefresh)?.let { guid to it } }
        }
        if (originals.isEmpty()) return true
        if (!prepareProfileActionNetwork()) return false
        onProgress(R.string.aether_import_progress_working)
        val updates = linkedMapOf<String, Pair<ProfileItem, ProfileItem>>()
        for (members in originals.groupBy { scanGroup(it.second) }.values) {
            currentCoroutineContext().ensureActive()
            val template = members.first().second
            if (!awaitProfileScanReady(template)) return false
            val kind = keyKindFor(template)
            if (kind != null && editor.missingKeys(requiredKeys(template)).isNotEmpty() && renewKeys(kind, onProgress) != null) {
                return false
            }
            onProgress(R.string.aether_action_scanning)
            val result = editor.scanForProfileAction(template, rebuild = true) ?: return false
            members.forEach { (guid, original) ->
                val updated = original.copy().also { AetherScanner.applyScan(it, result) }
                updates[guid] = original to updated
            }
        }
        return withContext(Dispatchers.IO) { storeBatchRefreshed(updates) }
    }

    internal suspend fun applyHomeSetupRoute(guid: String, routes: List<AetherScanResult>): Boolean =
        withContext(Dispatchers.IO) {
            val original = profiles.loadProfile(guid) ?: return@withContext false
            if (hasEndpoint(original)) return@withContext true
            val route = homeSetupRoute(original, routes) ?: run {
                if (!canRefresh(original) || editor.activeSession() != null || !prepareStartupNetwork()) {
                    return@withContext false
                }
                val kind = keyKindFor(original)
                if (kind != null && editor.missingKeys(requiredKeys(original)).isNotEmpty() && renewKeys(kind) != null) {
                    return@withContext false
                }
                editor.scanForHomeSetup(original).firstOrNull() ?: return@withContext false
            }
            val updated = original.copy().also { AetherScanner.applyScan(it, route) }
            storeRefreshed(guid, original, updated)
        }

    internal suspend fun reuseProEndpoints(staged: Set<String>, existing: List<String>, ipv6Only: Boolean) =
        withContext(Dispatchers.IO) {
            val storedRoutes = (existing.toSet() - staged).mapNotNull { guid ->
                val donor = profiles.loadProfile(guid)?.takeIf { canRefresh(it) && hasEndpoint(it) } ?: return@mapNotNull null
                val configured = ManagedConnectionPolicy.effectiveProfile(donor)
                val route = AetherRouteHistory.candidateOf(AetherCoreManager.buildArguments(configured, 0))
                    ?.takeIf { it.matchesEndpointFamily(AetherRouteRefresh.endpointScanFamily(ipv6Only, configured.aetherIpVersion)) } ?: return@mapNotNull null
                configured to route
            }
            if (storedRoutes.isEmpty()) return@withContext
            for (guid in staged) {
                currentCoroutineContext().ensureActive()
                val profile = profiles.loadProfile(guid)?.takeIf { canRefresh(it) && !hasEndpoint(it) } ?: continue
                val target = AetherRouteRefresh.forEndpointScan(ManagedConnectionPolicy.effectiveProfile(profile), ipv6Only)
                val route = storedRoutes.firstOrNull { (source, route) ->
                    AetherRouteRefresh.canShareEndpoint(source, target, route)
                }?.second ?: continue
                storeRefreshed(guid, profile, profile.copy().also { AetherScanner.applyScan(it, route) })
            }
        }

    private fun homeSetupRoute(profile: ProfileItem, routes: List<AetherScanResult>): AetherScanResult? {
        if (routes.isEmpty() || !canRefresh(profile) || AetherProtocol.fromString(profile.aetherProtocol) != AetherProtocol.MASQUE) {
            return null
        }
        val argumentsByTransport = AetherScanner.scanTransports(profile).associateWith { transport ->
            AetherCoreManager.buildArguments(profile.copy(aetherTransport = transport.type), 0, scan = true)
        }
        val compatible = routes.map { it.copy(transport = it.transport ?: AetherTransport.HTTP2) }
            .filter { route ->
                argumentsByTransport[route.transport]?.let { arguments ->
                    AetherRouteHistory.argumentsWithCandidate(arguments, route) != null
                } == true
            }
        val selected = compatible.firstOrNull() ?: return null
        return selected.copy(candidates = compatible.filter { it.transport == selected.transport }.map(AetherScanner::encode))
    }

    private fun hasEndpoint(profile: ProfileItem): Boolean {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        return if (protocol.twoHops) !profile.aetherWiwOuter.isNullOrBlank() && !profile.aetherWiwInner.isNullOrBlank()
        else !profile.server.isNullOrBlank() && !profile.serverPort.isNullOrBlank()
    }

    private suspend fun scanAndImportLinks(
        lines: List<String>,
        links: List<AetherSetupLink>,
        subscriptionId: String?,
        onProgress: (Int) -> Unit,
    ): ImportResult {
        onProgress(R.string.aether_import_progress_working)
        if (!prepareScanNetwork()) return ImportResult(0, R.string.aether_scan_disconnect_vpn)
        // Identity files belong to the device/protocol, not to each imported card.
        val keyErrors = linkedMapOf<AetherKeyKind, Int?>()
        for (link in links) {
            val kind = keyKindFor(link.profile) ?: continue
            if (kind !in keyErrors) {
                keyErrors[kind] = if (editor.missingKeys(requiredKeys(link.profile)).isEmpty()) null else renewKeys(kind)
            }
        }
        val ready = links.filter { keyErrors[keyKindFor(it.profile)] == null }
        val scans = linkedMapOf<ScanGroup, Pair<AetherScanResult?, Int?>>()
        for ((group, members) in ready.groupBy { scanGroup(it.profile) }) {
            currentCoroutineContext().ensureActive()
            val template = members.maxBy { AetherScanner.endpointCount(it.profile) }.profile
            onProgress(R.string.aether_import_progress_working)
            scans[group] = boundedScan(template)
        }
        var count = 0
        var firstError = keyErrors.values.firstOrNull { it != null }
            ?: R.string.toast_failure.takeIf { links.size != lines.size }
        for ((profile, outrole) in links) {
            currentCoroutineContext().ensureActive()
            if (keyErrors[keyKindFor(profile)] != null) continue
            val (result, scanError) = scans[scanGroup(profile)] ?: continue
            if (scanError != null || result == null) {
                if (firstError == null) firstError = scanError ?: R.string.aether_scan_failed
                continue
            }
            AetherScanner.applyScan(profile, result)

            onProgress(R.string.aether_import_progress_finishing)
            val prepared = profile.copy(
                aetherOutrole = null,
                aetherEmbeddedOutrole = outrole,
                subscriptionId = subscriptionId ?: profile.subscriptionId,
            )
            val saved = try {
                storeImported(prepared)
            } catch (_: ProfileStorageException) {
                false
            }
            if (saved) count++ else if (firstError == null) firstError = R.string.toast_failure
        }
        return ImportResult(count, firstError)
    }

    private fun keyKindFor(profile: ProfileItem): AetherKeyKind? {
        if (!AetherSetupLink.requiresWarp(profile)) return null
        return when (AetherProtocol.fromString(profile.aetherProtocol)) {
            AetherProtocol.MASQUE -> AetherKeyKind.MASQUE
            AetherProtocol.WIREGUARD -> AetherKeyKind.WIREGUARD
            AetherProtocol.GOOL -> AetherKeyKind.GOOL
            AetherProtocol.MIM -> AetherKeyKind.MIM
            AetherProtocol.WG_OVER_MASQUE -> AetherKeyKind.WG_OVER_MASQUE
        }
    }

    @StringRes
    private suspend fun renewKeys(kind: AetherKeyKind, onProgress: (Int) -> Unit = {}): Int? {
        val settings = AetherKeysSettings(kind = kind)
        if (!keys.isCoreAvailable()) return R.string.aether_unsupported_abi
        if (keys.activeSession()?.usesKeysOf(settings.kind) == true) return R.string.aether_renew_blocked

        onProgress(R.string.aether_action_renewing_key)
        val arguments = AetherKeys.runArguments(settings)
        val renewed = keys.renew(settings.kind, arguments, settings.exit) {}
        if (renewed.isNullOrEmpty() || renewed.any { it.identity == null }) {
            return R.string.aether_log_key_renew_failed
        }
        return null
    }

    internal data class RefreshResult(
        val guids: List<String>, @StringRes val error: Int? = null, val failedGuids: List<String> = emptyList(),
        val verifiedNetworkSni: Boolean = false,
    )

    internal suspend fun needsPreparation(guid: String): Boolean {
        val profile = withContext(Dispatchers.IO) { profiles.loadProfile(guid) } ?: return false
        return canRefresh(profile) && (!hasEndpoint(profile) || profile.aetherSetupPending == true ||
            editor.missingKeys(requiredKeys(profile)).isNotEmpty())
    }

    internal suspend fun refreshAll(guids: List<String>, onProgress: (Int) -> Unit): RefreshResult =
        refreshAll(guids, AetherScanMode.BALANCED, onProgress = onProgress)

    /** Radar scans each compatible family of profiles and publishes its winner to those cards. */
    internal suspend fun refreshAll(
        guids: List<String>, mode: AetherScanMode, ipv6Only: Boolean = false,
        startedNanos: Long = System.nanoTime(), keepConnection: Boolean = false, onProgress: (Int) -> Unit,
    ): RefreshResult = refreshGroups(
        guids, mode, ipv6Only, startedNanos, if (keepConnection) prepareManagedRadarNetwork else prepareScanNetwork, onProgress = onProgress,
    )

    internal suspend fun refreshActivatedPro(
        guids: Set<String>, ipv6Only: Boolean, missingOnly: Boolean = true,
    ): RefreshResult =
        refreshGroups(guids.toList(), AetherScanMode.TURBO, ipv6Only, System.nanoTime(), prepareStartupNetwork,
            proActivation = true, missingOnly = missingOnly) {}

    internal suspend fun refreshManagedRadar(
        guids: List<String>, mode: AetherScanMode, ipv6Only: Boolean,
        beforeSave: (suspend (AetherScanResult, Set<String>) -> Boolean)? = null,
    ): RefreshResult = refreshGroups(guids, mode, ipv6Only, System.nanoTime(), prepareManagedRadarNetwork,
        verifiedOnly = true, beforeSave = beforeSave) {}

    private suspend fun refreshGroups(
        guids: List<String>, mode: AetherScanMode, ipv6Only: Boolean, startedNanos: Long,
        prepareNetwork: suspend () -> Boolean, verifiedOnly: Boolean = false,
        beforeSave: (suspend (AetherScanResult, Set<String>) -> Boolean)? = null,
        proActivation: Boolean = false,
        missingOnly: Boolean = false,
        onProgress: (Int) -> Unit,
    ): RefreshResult {
        if (mode != AetherScanMode.TURBO && mode != AetherScanMode.IRONCLAD) {
            return refreshBatch(guids, mode, ipv6Only, startedNanos, prepareNetwork, verifiedOnly, beforeSave, onProgress)
        }
        val groupedProfiles = withContext(Dispatchers.IO) {
            guids.distinct().mapNotNull { guid ->
                profiles.loadProfile(guid)?.takeIf { canRefresh(it) && (!missingOnly || !hasEndpoint(it)) }?.let { guid to it }
            }
                .groupBy { (_, profile) ->
                    val effective = ManagedConnectionPolicy.effectiveProfile(profile)
                    val protocol = AetherProtocol.fromString(effective.aetherProtocol)
                    Triple(protocol, AetherTransport.fromString(effective.aetherTransport).takeIf { protocol.overMasque },
                        AetherRouteRefresh.endpointScanFamily(ipv6Only, effective.aetherIpVersion))
                }.values.map { group -> group.toMap() }
        }
        val scanGroups = groupedProfiles
        if (scanGroups.size <= 1) {
            return refreshBatch(guids, mode, ipv6Only, startedNanos, prepareNetwork, verifiedOnly, beforeSave, onProgress,
                scanGroups.firstOrNull().orEmpty(), proActivation)
        }
        if (!prepareNetwork()) return RefreshResult(emptyList(), R.string.aether_scan_disconnect_vpn)
        val results = mutableListOf<RefreshResult>()
        val hasWireGuard = scanGroups.any { group -> group.values.any { AetherProtocol.fromString(it.aetherProtocol) == AetherProtocol.WIREGUARD } }
        val scanEnds = startedNanos + TimeUnit.SECONDS.toNanos(if (hasWireGuard) AetherRouteRefresh.WIREGUARD_SCAN_SECONDS else 60L)
        results += kotlinx.coroutines.coroutineScope {
            scanGroups.map { group ->
                async {
                    val leftMs = TimeUnit.NANOSECONDS.toMillis(scanEnds - System.nanoTime())
                    if (leftMs <= 0L) RefreshResult(emptyList(), R.string.aether_scan_failed, group.keys.toList())
                    else withTimeoutOrNull(leftMs) {
                        refreshBatch(group.keys.toList(), mode, ipv6Only, System.nanoTime(), { true }, verifiedOnly, beforeSave, onProgress, group, proActivation)
                    } ?: RefreshResult(emptyList(), R.string.aether_scan_failed, group.keys.toList())
                }
            }.map { it.await() }
        }
        val saved = results.flatMap { it.guids }
        return RefreshResult(saved, if (saved.isEmpty()) results.firstNotNullOfOrNull { it.error } else null,
            results.flatMap { it.failedGuids }, results.any { it.verifiedNetworkSni })
    }

    private suspend fun refreshBatch(
        guids: List<String>, mode: AetherScanMode, ipv6Only: Boolean, startedNanos: Long,
        prepareNetwork: suspend () -> Boolean, verifiedOnly: Boolean = false,
        beforeSave: (suspend (AetherScanResult, Set<String>) -> Boolean)? = null,
        onProgress: (Int) -> Unit,
        loadedProfiles: Map<String, ProfileItem>? = null,
        proActivation: Boolean = false,
    ): RefreshResult = coroutineScope {
        val originals = loadedProfiles ?: withContext(Dispatchers.IO) {
            guids.distinct().mapNotNull { guid -> profiles.loadProfile(guid)?.takeIf(::canRefresh)?.let { guid to it } }.toMap()
        }
        if (originals.isEmpty()) return@coroutineScope RefreshResult(emptyList(), R.string.aether_refresh_none)
        val startingSniRevisions = if (mode == AetherScanMode.IRONCLAD) {
            originals.values.map { it.subscriptionId }.distinct().associateWith {
                ManagedConnectionPolicy.read(it)?.panelMasqueSniRevision
            }
        } else emptyMap()
        val representative = originals.entries.firstOrNull { (_, profile) ->
            val effective = ManagedConnectionPolicy.effectiveProfile(profile)
            com.v2ray.ang.core.ManagedExits.configured(profile) || AetherExit.of(effective).let { it.node != null || it.embeddedNode != null }
        } ?: if (mode == AetherScanMode.IRONCLAD) {
            originals.entries.firstOrNull { (_, profile) ->
                ManagedConnectionPolicy.read(profile.subscriptionId)?.verifiedMasqueSniCandidates(profile).orEmpty().isNotEmpty()
            } ?: originals.entries.first()
        } else originals.entries.first()
        val sourcePolicy = ManagedConnectionPolicy.read(representative.value.subscriptionId)
        val scanMode = if (mode == AetherScanMode.BALANCED &&
            sourcePolicy?.masqueSniCandidates(representative.value).orEmpty().isNotEmpty())
            AetherScanMode.TURBO else mode
        val radarBudgetMs = AetherSpeedSettings.radarTimeoutMs(scanMode)?.let {
            editor.radarBudgetMs(representative.value, scanMode == AetherScanMode.IRONCLAD)
        }
        val prepared = if (radarBudgetMs != null) {
            val remaining = radarBudgetMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
            withTimeoutOrNull(remaining) { prepareNetwork() }
                ?: return@coroutineScope RefreshResult(emptyList(), R.string.aether_scan_disconnect_vpn.takeIf { verifiedOnly })
        } else prepareNetwork()
        if (!prepared) return@coroutineScope RefreshResult(emptyList(), R.string.aether_scan_disconnect_vpn)
        onProgress(R.string.aether_import_progress_working)
        if (radarBudgetMs != null) {
            val verified = scanMode == AetherScanMode.IRONCLAD
            val (representativeGuid, scanProfile) = representative
            val remaining = radarBudgetMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
            val budget = minOf(remaining, editor.radarBudgetMs(scanProfile, verified))
            if (verifiedOnly && budget <= 250) {
                return@coroutineScope RefreshResult(emptyList(), R.string.aether_scan_disconnect_vpn)
            }
            val scanned = if (verifiedOnly) {
                val attempt = withTimeoutOrNull(budget) {
                    Result.success(editor.scanVerifiedFromRadar(scanProfile, verified, ipv6Only, budget - 250))
                } ?: run {
                    VpnDiagnosticJournal.recordOperational("radar_result outcome=scan_timeout eligible=${originals.size}")
                    return@coroutineScope RefreshResult(emptyList(), R.string.aether_scan_disconnect_vpn)
                }
                attempt.getOrNull()
            } else if (budget > 250) withTimeoutOrNull(budget) {
                if (proActivation) editor.scanProActivation(scanProfile, ipv6Only, budget - 250)
                else editor.scanFromRadar(scanProfile, verified, ipv6Only, budget - 250)
            } else null
            val route = scanned ?: run {
                if (proActivation) VpnDiagnosticJournal.recordOperational(
                    "pro_activation_endpoints outcome=no_candidate protocol=${scanProfile.aetherProtocol} eligible=${originals.size}",
                )
                if (verified) VpnDiagnosticJournal.recordOperational("radar_result outcome=no_verified_route eligible=${originals.size}")
                return@coroutineScope RefreshResult(emptyList(), R.string.toast_failure.takeIf { verified }, originals.keys.toList())
            }
            val source = ManagedConnectionPolicy.effectiveProfile(scanProfile)
            val updates = originals.mapNotNull { (guid, original) ->
                val targetPolicy = ManagedConnectionPolicy.read(original.subscriptionId)
                val targetNames = targetPolicy?.automaticMasqueSniCandidates(original).orEmpty()
                val target = AetherRouteRefresh.forEndpointScan(ManagedConnectionPolicy.effectiveProfile(original), ipv6Only)
                if ((proActivation || guid != representativeGuid) &&
                    !AetherRouteRefresh.canShareEndpoint(source, target, route)) return@mapNotNull null
                val updated = original.copy().also {
                    val verifiedScan = mode == AetherScanMode.IRONCLAD
                    val sharedWinner = route.verifiedSniAsn == null && route.masqueSni != null && verifiedScan &&
                        startingSniRevisions[original.subscriptionId] == targetPolicy?.panelMasqueSniRevision
                    val applied = if (sharedWinner || !verifiedScan && route.masqueSni in targetNames) {
                        route.copy(masqueSniRevision = targetPolicy?.panelMasqueSniRevision, sharedMasqueSni = sharedWinner)
                    } else {
                        route.copy(
                            masqueSni = original.aetherTestedMasqueSni,
                            masqueSniRevision = original.aetherTestedMasqueSniRevision,
                            sharedMasqueSni = original.aetherSharedMasqueSni,
                        )
                    }
                    AetherScanner.applyScan(it, applied, replaceUserSni = sharedWinner)
                }
                guid to (original to updated)
            }.toMap()
            val saved = withContext(Dispatchers.IO) {
                val asn = route.verifiedSniAsn
                val name = route.masqueSni
                if (asn != null && name == null) return@withContext emptyList<String>()
                suspend fun unchanged(batch: Map<String, Pair<ProfileItem, ProfileItem>>) =
                    batch.filter { (id, pair) -> profiles.loadProfile(id) == pair.first }
                // Do not switch a card edited while the scan was running.
                var batch = if (verified || proActivation) unchanged(updates) else updates
                if (batch.isEmpty()) {
                    if (verified) VpnDiagnosticJournal.recordOperational("radar_result outcome=profiles_changed eligible=${updates.size}")
                    return@withContext emptyList<String>()
                }
                if (beforeSave != null && !beforeSave(route, batch.keys)) {
                    if (verified) VpnDiagnosticJournal.recordOperational("radar_result outcome=live_apply_rejected eligible=${batch.size}")
                    return@withContext emptyList<String>()
                }
                // Keep the storage compare-and-set. Retry only conflicts, never repeat the live switch.
                while (!storeBatchRefreshed(batch)) {
                    if (!verified && !proActivation) return@withContext emptyList<String>()
                    val remaining = unchanged(batch)
                    if (remaining.isEmpty() || remaining.size == batch.size) {
                        val cause = if (remaining.isEmpty()) "profiles_changed" else "endpoint_write_failed"
                        VpnDiagnosticJournal.recordOperational("radar_result outcome=$cause eligible=${batch.size}")
                        return@withContext emptyList<String>()
                    }
                    batch = remaining
                }
                if (asn != null && name != null && !saveVerifiedNetworkSni(asn, name)) {
                    val restored = storeBatchRefreshed(batch.mapValues { (_, pair) -> pair.second to pair.first })
                    VpnDiagnosticJournal.recordOperational("radar_result outcome=sni_save_failed rollback=$restored")
                    return@withContext emptyList<String>()
                }
                batch.keys.toList()
            }
            val committed = saved.isNotEmpty()
            if (proActivation) VpnDiagnosticJournal.recordOperational(
                "pro_activation_endpoints outcome=complete protocol=${scanProfile.aetherProtocol} eligible=${originals.size} compatible=${updates.size} saved=${saved.size}",
            )
            if (verified) VpnDiagnosticJournal.recordOperational(
                "radar_persistence committed=$committed eligible=${originals.size} compatible=${updates.size} saved=${saved.size}",
            )
            return@coroutineScope RefreshResult(saved, R.string.toast_failure.takeIf { (verifiedOnly || verified) && !committed },
                (originals.keys - saved.toSet()).toList(), verifiedNetworkSni = committed && route.verifiedSniAsn != null)
        }
        val groups = originals.entries.groupBy { referenceKey(it.value) }
            .mapValues { (_, entries) ->
                entries.groupBy {
                    val effective = ManagedConnectionPolicy.effectiveProfile(it.value)
                    AetherRouteRefresh.endpointScanFamily(ipv6Only, effective.aetherIpVersion)
                }
            }
        val session = editor.activeSession()
        val references = aetherReferenceProfiles.flatMap { reference ->
            groups[referenceKey(reference)].orEmpty().mapNotNull { (family, members) ->
                val diagnostic = members.all { it.value.subscriptionId == AETHER_DIAGNOSTIC_GROUP }
                val template = reference.copy(
                    subscriptionId = if (diagnostic) AETHER_DIAGNOSTIC_GROUP else reference.subscriptionId,
                    aetherScanMode = mode.type,
                    aetherIpVersion = family.type,
                    aetherEndpointCount = when {
                        diagnostic -> 1
                        mode == AetherScanMode.IRONCLAD -> members.maxOf { AetherScanner.endpointCount(it.value) } * 2
                        else -> members.maxOf { AetherScanner.endpointCount(it.value) }
                    },
                )
                val protocol = AetherProtocol.fromString(template.aetherProtocol)
                if (session?.disturbedByScanOf(protocol) == true ||
                    editor.missingKeys(requiredKeys(template)).isNotEmpty()) return@mapNotNull null
                template to members
            }
        }
        val saved = linkedSetOf<String>()
        val writeLock = kotlinx.coroutines.sync.Mutex()
        var writeFailed = false
        editor.scanReferences(references.map { it.first }) { index, scanResult ->
            val filtered = scanResult?.matchingEndpoints(AetherIpVersion.fromString(references[index].first.aetherIpVersion))
            val result = if (mode == AetherScanMode.IRONCLAD && filtered != null) {
                editor.rankEndpoints(references[index].first, filtered)
            } else filtered
            if (result != null) writeLock.withLock {
                val members = references[index].second
                val updates = members.associate { (guid, original) ->
                    val updated = original.copy(
                        aetherEndpointCount = when {
                            original.subscriptionId == AETHER_DIAGNOSTIC_GROUP -> 1
                            else -> original.aetherEndpointCount
                        },
                    )
                    AetherScanner.applyScan(updated, result)
                    guid to (original to updated)
                }
                if (withContext(Dispatchers.IO) { storeBatchRefreshed(updates) }) saved.addAll(updates.keys)
                else writeFailed = true
            }
        }
        val failed = originals.keys - saved
        RefreshResult(saved.toList(), when {
            writeFailed -> R.string.toast_failure
            failed.isNotEmpty() -> R.string.aether_scan_failed
            else -> null
        }, failed.toList())
    }

    private fun AetherScanResult.matchingEndpoints(family: AetherIpVersion): AetherScanResult? {
        val matches = candidates.ifEmpty { listOf(AetherScanner.encode(this)) }
            .mapNotNull(AetherScanner::decode)
            .filter { it.matchesEndpointFamily(family) }
        return matches.firstOrNull()?.copy(candidates = matches.map(AetherScanner::encode))
    }

    private fun referenceKey(profile: ProfileItem): Pair<AetherProtocol, AetherTransport> {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        val transport = if (protocol.overMasque) AetherTransport.fromString(profile.aetherTransport)
            else AetherTransport.HTTP3
        return protocol to transport
    }

    internal fun commonScanProfile(protocol: AetherProtocol, count: Int, mode: AetherScanMode = AetherScanMode.TURBO): ProfileItem =
        ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = protocol.type, aetherScanMode = mode.type,
            aetherIpVersion = AetherIpVersion.DUAL.type, aetherEndpointCount = count,
            aetherScanNetwork = if (protocol.overMasque) AetherScanNetwork.BOTH.type else AetherScanNetwork.UDP.type,
            aetherTransport = if (protocol.overMasque) AetherTransport.HTTP2.type else AetherTransport.HTTP3.type,
        )

    private fun requiredKeys(profile: ProfileItem): List<String> =
        AetherIdentityManager.filesNeededBy(AetherCoreManager.buildArguments(profile, 0, scan = true))

    private data class ScanGroup(val arguments: Set<List<String>>, val exit: AetherExit)

    private fun scanGroup(profile: ProfileItem): ScanGroup = ScanGroup(
        AetherScanner.scanTransports(profile).map { transport ->
            AetherCoreManager.buildArguments(profile.copy(aetherTransport = transport.type), 0, scan = true)
        }.toSet(),
        AetherExit.of(profile),
    )

    @StringRes
    private suspend fun scan(profile: ProfileItem): Int? {
        val (result, error) = boundedScan(profile)
        if (result == null) return error ?: R.string.aether_scan_failed
        AetherScanner.applyScan(profile, result)
        return null
    }

    private suspend fun boundedScan(profile: ProfileItem, networkPrepared: Boolean = false): Pair<AetherScanResult?, Int?> {
        val partial = AtomicReference<List<String>>(emptyList())
        var error: Int? = R.string.aether_scan_failed
        val result = withTimeoutOrNull(GLOBAL_SCAN_TIMEOUT_MS) {
            val (value, problem) = scanResult(profile, onCandidates = { partial.set(it.toList()) }, networkPrepared = networkPrepared)
            error = problem ?: R.string.aether_scan_failed
            value
        } ?: partial.get().mapNotNull(AetherScanner::decode).firstOrNull()?.copy(candidates = partial.get())
        return if (result == null) null to error else result to null
    }

    private suspend fun scanResult(profile: ProfileItem, onCandidates: ((List<String>) -> Unit)? = null,
        networkPrepared: Boolean = false): Pair<AetherScanResult?, Int?> {
        if (!networkPrepared && !prepareScanNetwork()) return null to R.string.aether_scan_disconnect_vpn
        val exit = profile.aetherExitNode?.trim().orEmpty()
        if (exit.isNotEmpty() && editor.findExitNode(exit) !is ExitNodeOutbound.Built) return null to R.string.aether_scan_failed
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        if (editor.activeSession()?.disturbedByScanOf(protocol) == true) return null to R.string.aether_scan_blocked
        val result = (if (onCandidates == null) editor.scan(profile) {}
            else editor.scanMany(profile, {}, onCandidates)) ?: return null to R.string.aether_scan_failed
        return result to null
    }
}

