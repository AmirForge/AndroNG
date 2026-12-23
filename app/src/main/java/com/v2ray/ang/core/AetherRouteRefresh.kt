package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherKeyKind
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.AetherScanNetwork
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.ManagedSubscriptionUpdate
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

data class AetherRouteRefresh(
    val intervalMinutes: Int = DEFAULT_MINUTES,
    val anchorMs: Long = 0,
    val ipv6Only: Boolean = false,
    val debugDueMs: Long = 0L,
) {
    val enabled: Boolean get() = anchorMs > 0

    fun pendingDebugDue(now: Long): Long? = debugDueMs.takeIf { it > now }

    fun nextDue(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        pendingDebugDue(now)?.let { return it }
        val interval = intervalMinutes * 60_000L
        val anchor = Instant.ofEpochMilli(anchorMs).atZone(zone).truncatedTo(ChronoUnit.MINUTES)
        val quarterHour = anchor.withMinute(anchor.minute - anchor.minute % MIN_MINUTES)
            .toInstant().toEpochMilli()
        val elapsed = now.coerceAtLeast(anchorMs) - quarterHour
        return quarterHour + (elapsed / interval + 1) * interval
    }

    companion object {
        const val PREPARE_AHEAD_MS = 90_000L
        const val PREPARATION_RESERVE_MS = 10_000L
        private const val PREPARATION_CLEANUP_MS = 2_000L
        const val MIN_MINUTES = 15
        const val DEFAULT_MINUTES = 60
        const val MAX_MINUTES = 1440
        private const val KEY = "aether_route_refresh_schedule"
        internal const val REFRESH_CANDIDATES = 5
        internal const val LIGHTNING_CANDIDATES = 3
        private const val LIGHTNING_SCAN_SECONDS = 30L
        private const val IRONCLAD_BUDGET_MS = 15_000L
        private const val TURBO_BUDGET_MS = 8_000L
        private val manualTests = Mutex()

        internal fun preparationLeadMs(cycleTimeoutMs: Long): Long {
            val margin = PREPARATION_RESERVE_MS + PREPARATION_CLEANUP_MS
            return maxOf(PREPARE_AHEAD_MS, cycleTimeoutMs.coerceAtMost(Long.MAX_VALUE - margin) + margin)
        }

        internal fun notificationTimeLeftMs(deadlineMs: Long, nowMs: Long): Long =
            (deadlineMs - nowMs).coerceAtLeast(0L)

        internal fun scheduledSwitchDue(dueMs: Long, nowMs: Long): Boolean =
            nowMs >= dueMs && nowMs - dueMs <= 1_500L

        internal fun scheduledBudgetMs(cycleTimeoutMs: Long, timeUntilDueMs: Long): Long =
            minOf(cycleTimeoutMs, (timeUntilDueMs - PREPARATION_RESERVE_MS - PREPARATION_CLEANUP_MS).coerceAtLeast(0))

        fun read(): AetherRouteRefresh = decode(MmkvManager.decodeSettingsString(KEY), includeDebugTime = BuildConfig.DEBUG)

        internal fun nextDebugTime(hour: Int, minute: Int, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
            if (hour !in 0..23 || minute !in 0..59) return null
            val localNow = Instant.ofEpochMilli(now).atZone(zone)
            val chosen = LocalTime.of(hour, minute)
            val today = localNow.toLocalDate()
            val todayAt = today.atTime(chosen).atZone(zone).toInstant().toEpochMilli()
            val due = if (todayAt > now) todayAt else today.plusDays(1).atTime(chosen).atZone(zone).toInstant().toEpochMilli()
            return due.takeIf { it - now >= PREPARATION_RESERVE_MS + PREPARATION_CLEANUP_MS + 3_000L }
        }

        internal fun decode(
            saved: String?, zone: ZoneId = ZoneId.systemDefault(), includeDebugTime: Boolean = false,
        ): AetherRouteRefresh {
            val values = saved?.split(':') ?: return AetherRouteRefresh(
                anchorMs = LocalDate.of(2020, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli(),
            )
            val minutes = values.getOrNull(0)?.toIntOrNull()?.coerceIn(MIN_MINUTES, MAX_MINUTES) ?: DEFAULT_MINUTES
            val debugDue = if (includeDebugTime) values.getOrNull(3)?.toLongOrNull() ?: 0L else 0L
            return AetherRouteRefresh(minutes, values.getOrNull(1)?.toLongOrNull() ?: 0, values.getOrNull(2) == "true", debugDue)
        }

        private fun encode(value: AetherRouteRefresh): String {
            val recurring = "${value.intervalMinutes}:${value.anchorMs}:${value.ipv6Only}"
            return if (BuildConfig.DEBUG) "$recurring:${value.debugDueMs}" else recurring
        }

        fun write(value: AetherRouteRefresh): Boolean =
            MmkvManager.encodeSettings(KEY, encode(value))

        private fun choiceKey(group: String) = "${KEY}_choice:$group"

        internal fun groupSchedule(group: String): ManagedRouteRefreshSchedule {
            val panel = ManagedConnectionPolicy.read(group)?.managedRouteRefreshSchedule()
                ?: ManagedRouteRefreshSchedule(null, null, 0)
            val saved = MmkvManager.decodeSettingsString(choiceKey(group)) ?: return panel
            val revision = saved.substringBefore('|')
            val value = saved.substringAfter('|', "")
            if (value.isBlank()) return panel
            return panel.withChoice(revision, decode(value, includeDebugTime = BuildConfig.DEBUG))
        }

        internal fun effective(group: String): AetherRouteRefresh = groupSchedule(group).applyTo(read())

        internal fun writeChoice(group: String, revision: String, value: AetherRouteRefresh): Boolean =
            MmkvManager.encodeSettings(choiceKey(group), "$revision|${encode(value)}")

        internal fun endpointScanFamily(ipv6Only: Boolean, configured: String?): AetherIpVersion =
            if (ipv6Only) AetherIpVersion.V6 else AetherIpVersion.fromString(configured)

        internal fun forEndpointScan(profile: ProfileItem, ipv6Only: Boolean): ProfileItem =
            profile.copy(aetherIpVersion = endpointScanFamily(ipv6Only, profile.aetherIpVersion).type)

        internal fun AetherScanResult.matchesEndpointFamily(family: AetherIpVersion): Boolean = when (family) {
            AetherIpVersion.V4 -> ':' !in endpoint.host && (innerHop == null || ':' !in innerHop.host)
            AetherIpVersion.V6 -> ':' in endpoint.host && (innerHop == null || ':' in innerHop.host)
            AetherIpVersion.DUAL -> true
        }

        internal fun canShareEndpoint(source: ProfileItem, target: ProfileItem, candidate: AetherScanResult): Boolean {
            if (target.configType != EConfigType.AETHER || !target.aetherCommand.isNullOrBlank() ||
                AetherFmt.usesRemovedCarrier(target)
            ) return false
            val protocol = AetherProtocol.fromString(target.aetherProtocol)
            if (protocol != AetherProtocol.fromString(source.aetherProtocol)) return false
            val arguments = AetherCoreManager.buildArguments(target, 0)
            return AetherRouteHistory.argumentsWithCandidate(arguments, candidate) != null
        }

        internal fun savedAlternatives(profile: ProfileItem, ipv6Only: Boolean): List<AetherScanResult> {
            val arguments = AetherCoreManager.buildArguments(forEndpointScan(profile, ipv6Only), 0)
            val current = AetherRouteHistory.candidateOf(arguments)
            return AetherScanner.candidates(profile).filter { route ->
                (route.endpoint != current?.endpoint || route.innerHop != current?.innerHop) &&
                    AetherRouteHistory.argumentsWithCandidate(arguments, route) != null
            }
        }

        @Volatile internal var daemonMonitor: com.v2ray.ang.service.NetworkMonitor? = null

        internal fun directNetwork(context: Context): Network? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            val capabilities = manager.getNetworkCapabilities(network) ?: return null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return network
            // Only the running daemon knows which physical network owns its VPN.
            return daemonMonitor?.currentUpstream?.takeIf { uplink ->
                val caps = manager.getNetworkCapabilities(uplink) ?: return@takeIf false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            }
        }

        internal data class Prepared(
            val core: AetherCore, val keys: File, val result: AetherScanResult, val fromHistory: Boolean = false,
            val scanFallback: Boolean = false,
        )

        internal const val DIAGNOSTIC_LOG_TAG = "AndroNGRouteDiag"

        internal class Trace(private val trigger: String) {
            private val id = nextTraceId.incrementAndGet()
            private val started = SystemClock.elapsedRealtime()
            private val routeNumbers = mutableMapOf<AetherScanResult, Int>()

            fun routeId(route: AetherScanResult): String =
                "candidate-" + routeNumbers.getOrPut(route) { routeNumbers.size + 1 }

            fun log(message: String) {
                if (!BuildConfig.DEBUG) return
                Log.i(DIAGNOSTIC_LOG_TAG, "AetherRefresh[$id/$trigger +${SystemClock.elapsedRealtime() - started}ms] $message")
                if (trigger in setOf("instagram-monitor", "network-handover", "tunnel-recovery", "radar-live", "scheduled-live")) {
                    VpnDiagnosticJournal.record("trace=$id trigger=$trigger $message")
                }
            }

            fun settings(speed: AetherSpeedSettings, target: Int, budgetMs: Long) {
                if (speed.latencyOnly) {
                    log("cycle_start target=$target cycle_budget_ms=$budgetMs configured_cycle_ms=${speed.cycleTimeoutMs} " +
                        "tunnel_ready_timeout_ms=${speed.connectTimeoutMs} route_probe_timeout_ms=${speed.timeoutMs} " +
                        "initial_scan=${speed.initialScan.type} refill_scan=${speed.secondaryScan.type}")
                    return
                }
                log("cycle_start target=$target cycle_budget_ms=$budgetMs configured_cycle_ms=${speed.cycleTimeoutMs} " +
                    "connect_ms=${speed.connectTimeoutMs} transfer_timeout_ms=${speed.timeoutMs} " +
                    "first_byte_timeout_ms=${speed.firstByteTimeoutMs} max_ping_ms=${speed.maxPingMs} " +
                    "download_bytes=${speed.downloadBytes} upload_bytes=${speed.uploadBytes} " +
                    "initial_scan=${speed.initialScan.type} refill_scan=${speed.secondaryScan.type}")
            }

            fun sample(label: String, sample: AetherSpeedSample, speed: AetherSpeedSettings) {
                val outcome = when {
                    sample.tunnelUnavailable -> "tunnel_unavailable"
                    sample.connectionMs == null -> "no_first_byte"
                    speed.calibrationMode != null -> if (speed.calibrationMode.accepts(sample)) "accepted" else "social_failed"
                    speed.latencyOnly -> if (speed.accepts(sample)) "accepted" else "outside_limits"
                    sample.downloadMbps == null -> "download_failed"
                    speed.uploadKb > 0 && sample.uploadMbps == null -> "upload_failed"
                    sample.pingMs == null -> "ping_missing"
                    speed.accepts(sample) -> "accepted"
                    speed.acceptsEmergency(sample) -> "accepted_emergency"
                    else -> "outside_limits"
                }
                log("probe_result route=$label result=$outcome connect_ms=${sample.connectionMs} ping_ms=${sample.pingMs} " +
                    "download_mbps=${sample.downloadMbps} download_status=${sample.downloadStatus} " +
                    "download_http=${sample.downloadHttpError} downloaded_bytes=${sample.downloadedBytes} " +
                    "upload_mbps=${sample.uploadMbps} upload_status=${sample.uploadStatus} " +
                    "upload_http=${sample.uploadHttpError} uploaded_bytes=${sample.uploadedBytes}" +
                    (if (BuildConfig.DEBUG) " instagram=${sample.instagramPassed}" else ""))
            }
        }

        private val nextTraceId = AtomicLong()

        internal suspend fun prepare(
            context: Context, profile: ProfileItem, active: AetherCore, activeKeys: File?, ipv6Only: Boolean,
            speed: AetherSpeedSettings, asn: Long? = null,
            replacement: Boolean = false, budgetMs: Long = speed.cycleTimeoutMs,
            targetCount: Int = REFRESH_CANDIDATES, trace: Trace, compareActive: Boolean = true,
            cardRefresh: Boolean = false, scheduledComparison: Boolean = false,
            activeProfile: ProfileItem? = null, requireFullDownload: Boolean = false,
            profileGuid: String? = null,
            testMasqueSni: Boolean = false,
            canMeasure: () -> Boolean,
        ): Prepared? {
            trace.settings(speed, targetCount, budgetMs)
            trace.log("context ipv6_only=$ipv6Only subscription_replacement=$replacement")
            val policy = ManagedConnectionPolicy.read(profile.subscriptionId)
            val storedProfile = profileGuid?.let(MmkvManager::decodeServerConfig) ?: profile
            val manualSni = ManagedConnectionPolicy.effectiveManualMasqueSni(storedProfile, policy)
            val sniNames = when {
                manualSni != null -> emptyList()
                scheduledComparison -> policy?.masqueSniCandidates(storedProfile, scheduled = true).orEmpty()
                testMasqueSni -> policy?.automaticMasqueSniCandidates(storedProfile).orEmpty()
                else -> emptyList()
            }
            val deadline = cycleDeadline(budgetMs)
            val discoveryBudget = if (sniNames.isNotEmpty()) budgetMs - AetherMasqueSniRace.RANKING_BUDGET_MS else budgetMs
            val outrole = speedOutrole(profile, trace).getOrElse { return null }
            val forceNewRoute = !speed.firstValidPing && (scheduledComparison || requireFullDownload)
            val compare = !speed.firstValidPing && (compareActive || scheduledComparison || cardRefresh)
            val baselineOutrole = if (activeProfile == null) outrole else speedOutrole(activeProfile, trace).getOrElse { return null }
            val protocol = AetherProtocol.fromString(profile.aetherProtocol)
            val kind = AetherKeyKind.fromString(protocol.type)
            val first = AetherIdentityManager.refreshSlot(context, 0)
            val slot = if (speed.firstValidPing) activeKeys ?: AetherIdentityManager.workDir(context)
                else if (activeKeys == first) AetherIdentityManager.refreshSlot(context, 1) else first
            val live = AetherCoreManager.activeRoute(active)
            val base = if (replacement) AetherCore.of(profile, live.port) else live
            val effectiveSni = manualSni ?: asn?.let(AetherNetworkMemory::cachedPanelSni)
                ?: policy?.masqueSni(storedProfile)
            val transport = AetherTransport.fromString(profile.aetherTransport)
            val network = directNetwork(context)
            val profileHistory = if (profileGuid != null && network != null && profile.aetherCommand.isNullOrBlank()) {
                AetherRouteHistory.forProfileNetwork(context, network, profileGuid, base.arguments)
            } else null
            val remembered = (profileHistory?.candidates().orEmpty() +
                asn?.let { AetherRouteHistory.forNetwork(it, protocol, transport) }?.candidates().orEmpty())
                .distinctBy(AetherScanner::encode).filter { it.matchesEndpointFamily(endpointScanFamily(ipv6Only, profile.aetherIpVersion)) }
            val activeRoute = AetherCoreManager.routeSnapshot()?.candidate ?: AetherRouteHistory.candidateOf(live.arguments)
            val baseArguments = effectiveSni?.let { AetherMasqueSniRace.argumentsWithSni(base.arguments, it) } ?: base.arguments
            val arguments = AetherCoreManager.withoutOption(baseArguments, "--ip") +
                listOf("--ip", endpointScanFamily(ipv6Only, profile.aetherIpVersion).type)
            var fallback: Pair<Prepared, Long>? = null
            val scanOnly = linkedMapOf<String, Prepared>()
            val candidates = mutableListOf<Pair<Prepared, AetherSpeedSample>>()
            var baseline: AetherSpeedSample? = null
            val instagramDeadline = cycleDeadline(budgetMs)
            val instagramReel = policy?.settings?.get("autoInstagramReelUrl").takeIf { scheduledComparison }
            val end = try {
                withTimeoutOrNull(discoveryBudget) {
                    if (!canMeasure()) return@withTimeoutOrNull "context_changed"
                    if (!speed.firstValidPing && !AetherIdentityManager.ensureRefreshKeys(context, kind, slot)) {
                        return@withTimeoutOrNull "identity_unavailable"
                    }
                    trace.log("identity_ready")
                    val seen = mutableSetOf<String>()
                    activeRoute?.let { seen += AetherScanner.encode(it) }
                    if (forceNewRoute && activeRoute == null) {
                        trace.log("baseline_skipped reason=active_route_unknown")
                        baseline = AetherSpeedSample()
                    } else if (compare && (scheduledComparison || cardRefresh || activeRoute?.matchesEndpointFamily(endpointScanFamily(ipv6Only, profile.aetherIpVersion)) != false)) {
                        val currentRoute = activeRoute ?: return@withTimeoutOrNull "active_route_unknown"
                        val pinnedLive = AetherRouteHistory.argumentsWithCandidate(live.arguments, currentRoute)
                            ?: return@withTimeoutOrNull "active_route_incompatible"
                        val baselineCore = live.copy(arguments = pinnedLive, alternatives = emptyList())
                        val baselineSpeed = if (cardRefresh) speed.copy(connectTimeoutSeconds = speed.timeoutSeconds) else speed
                        var current = withTimeoutOrNull((budgetMs / 3).coerceAtLeast(1L)) {
                            probe(context, baselineCore, slot, baselineSpeed, baselineOutrole, ping = false,
                                trace = trace, label = "active", instagramDeadline = instagramDeadline, instagramReel = instagramReel)
                        } ?: AetherSpeedSample()
                        trace.sample("active", current, baselineSpeed)
                        repeat(policy?.number("refreshBaselineRetries", 0..5) ?: 1) {
                            if (!forceNewRoute && !cardRefresh && !speed.hasCompleteMeasurement(current) && canMeasure()) {
                                trace.log("baseline_retry reason=incomplete_measurement")
                                current = probe(context, baselineCore, slot, speed, baselineOutrole, ping = false,
                                    trace = trace, label = "active-retry", instagramDeadline = instagramDeadline, instagramReel = instagramReel)
                                trace.sample("active-retry", current, speed)
                            }
                        }
                        baseline = current
                        if (activeProfile == null && speed.accepts(current) &&
                            profileHistory != null && canMeasure() && directNetwork(context) == network
                        ) {
                            current.connectionMs?.let { profileHistory.recordSuccess(currentRoute, it) }
                        }
                    } else if (compare) {
                        trace.log("baseline_skipped reason=active_route_ip_family_mismatch")
                        baseline = AetherSpeedSample()
                    }
                    val alreadyPassed = if (!forceNewRoute && !cardRefresh && baseline?.let(speed::accepts) == true) 1 else 0
                    trace.log("baseline_counted passed=$alreadyPassed total_target=$targetCount")
                    runCandidateCycle(targetCount, speed, seen, canMeasure, trace = trace, alreadyPassed = alreadyPassed,
                        remembered = remembered,
                        scan = scan@{ mode, count, excluded, initial ->
                            if (cardRefresh && initial && remembered.isNotEmpty()) {
                                val recent = remembered.filter { AetherScanner.encode(it) !in excluded }.take(3)
                                if (recent.isNotEmpty()) return@scan recent.map { it to true }
                            }
                            val scanProfile = speedScanProfile(profile, mode, ipv6Only, count).let { scan ->
                                effectiveSni?.let { scan.copy(aetherMasqueSni = it) } ?: scan
                            }
                            val discovered = discover(context, scanProfile, slot, count, scanBudget(mode), excluded)
                            val backups = if (initial) emptyList() else remembered.filter {
                                AetherScanner.encode(it) !in excluded && it !in discovered
                            }.take((count - discovered.size).coerceAtLeast(0))
                            discovered.map { it to false } + backups.map { it to true }
                        },
                        test = test@{ route, fromHistory ->
                            val label = trace.routeId(route)
                            if (!route.matchesEndpointFamily(endpointScanFamily(ipv6Only, profile.aetherIpVersion))) {
                                trace.log("probe_skipped route=$label reason=ip_family_mismatch")
                                return@test false
                            }
                            if (activeRoute != null && route.endpoint == activeRoute.endpoint && route.innerHop == activeRoute.innerHop) {
                                trace.log("probe_skipped route=$label reason=matches_active")
                                return@test false
                            }
                            val pinned = AetherRouteHistory.argumentsWithCandidate(arguments, route)
                            if (pinned == null) {
                                trace.log("probe_skipped route=$label reason=incompatible_protocol_or_family")
                                return@test false
                            }
                            val core = base.copy(arguments = AetherNetworkMemory.withPanelSni(pinned, effectiveSni),
                                alternatives = emptyList())
                            if (forceNewRoute || sniNames.isNotEmpty()) {
                                scanOnly[AetherScanner.encode(route)] = Prepared(core, slot, route, fromHistory, scanFallback = true)
                            }
                            val sample = probe(
                                context, core, slot, speed, outrole, ping = false, trace = trace, label = label,
                                instagramDeadline = instagramDeadline,
                                instagramAttempts = if (baseline?.instagramPassed == true) 2 else 1,
                                instagramReel = instagramReel,
                            )
                            trace.sample(label, sample, speed)
                            if (baseline?.rejectInstagramRegression(sample) == true) {
                                trace.log("ranking_excluded route=$label reason=instagram_regression")
                            }
                            val accepted = if (speed.firstValidPing) speed.accepts(sample) else if (cardRefresh) {
                                speed.acceptsCardRefresh(sample, baseline?.downloadMbps, baseline?.pingMs).also {
                                    trace.log("card_comparison route=$label active_ping_ms=${baseline?.pingMs} accepted=$it")
                                }
                            } else if (requireFullDownload) speed.acceptsCardRefresh(sample) else speed.accepts(sample)
                            if (accepted && baseline?.rejectInstagramRegression(sample) != true &&
                                profileHistory != null && canMeasure() && directNetwork(context) == network
                            ) {
                                sample.connectionMs?.let { profileHistory.recordSuccess(route, it) }
                            }
                            val latency = sample.pingMs?.takeIf { it > 0 } ?: sample.connectionMs
                            if (!requireFullDownload && sample.connectionMs?.let { it > 0 } == true && latency != null &&
                                latency < (fallback?.second ?: Long.MAX_VALUE)
                            ) {
                                fallback = Prepared(core, slot, route, fromHistory) to latency
                            }
                            if (accepted || speed.accepts(sample) || speed.acceptsEmergency(sample)) {
                                candidates += Prepared(core, slot, route, fromHistory) to sample
                            }
                            accepted
                        })
                } ?: "cycle_timeout"
            } catch (cancelled: CancellationException) {
                trace.log("cycle_end reason=cancelled rankable=${candidates.size}")
                throw cancelled
            }
            val current = baseline
            val activeRankable = current != null && (speed.accepts(current) || speed.acceptsEmergency(current))
            val rankable = candidates.size + if (activeRankable) 1 else 0
            trace.log("cycle_end reason=$end rankable=$rankable alternatives=${candidates.size}")
            if (compare && !forceNewRoute && current == null && sniNames.isEmpty()) return null
            if (!canMeasure()) {
                trace.log("selection_skipped reason=context_changed")
                return null
            }
            fun reportRanking(reason: String, ranking: List<Pair<Int, Int>>) {
                val scores = ranking.joinToString(",") { (index, points) ->
                    val label = if (index == 0) "active" else trace.routeId(candidates[index - 1].first.result)
                    "$label:$points"
                }
                trace.log("rank reason=$reason scores=$scores")
            }
            val chosen = when {
                speed.firstValidPing -> candidates.firstOrNull { speed.accepts(it.second) }?.first
                forceNewRoute -> pickNewScoredRoute(speed, current, candidates) { it.second }?.first
                compare && current != null -> speed.selectReplacement(
                    current, candidates, ::reportRanking,
                ) { it.second }?.first
                else -> {
                    val ranked = speed.rank(candidates) { it.second }
                    trace.log("rank scores=" + ranked.joinToString(",") { (entry, points) -> "${trace.routeId(entry.first.result)}:$points" })
                    ranked.firstOrNull()?.first?.first
                }
            }
            if (speed.firstValidPing) return chosen
            val savedFallback = if (forceNewRoute && chosen == null && scanOnly.isEmpty()) {
                (remembered + savedAlternatives(profile, ipv6Only)).shuffled().firstNotNullOfOrNull { route ->
                    if (route.endpoint == activeRoute?.endpoint && route.innerHop == activeRoute?.innerHop) return@firstNotNullOfOrNull null
                    AetherRouteHistory.argumentsWithCandidate(arguments, route)?.let { pinned ->
                        Prepared(base.copy(arguments = pinned, alternatives = emptyList()), slot, route, scanFallback = true)
                    }
                }
            } else null
            val replacement = chosen ?: scanOnly.values.randomOrNull() ?: savedFallback
                ?: fallback?.first?.takeIf { !scheduledComparison && !requireFullDownload && candidates.isEmpty() }
            if (sniNames.isNotEmpty()) {
                if (replacement == null || !canMeasure()) return null
                val name = AetherMasqueSniRace.selectFastest(
                    context, replacement.core, replacement.keys, sniNames, deadline - SystemClock.elapsedRealtime(),
                ) ?: return null
                if (!canMeasure()) return null
                val finalRoute = replacement.result.copy(
                    candidates = emptyList(), masqueSni = name, masqueSniRevision = policy?.panelMasqueSniRevision,
                    sharedMasqueSni = scheduledComparison,
                )
                if (!canMeasure()) return null
                return replacement.copy(
                    core = replacement.core.copy(arguments = AetherMasqueSniRace.argumentsWithSni(replacement.core.arguments, name)),
                    result = finalRoute,
                )
            }
            if (chosen == null && replacement != null)
                trace.log("selection reason=${if (replacement.scanFallback) "scan_only" else "connection_only"}")
            trace.log("selection route=${replacement?.let { trace.routeId(it.result) } ?: "active"}")
            return replacement
        }

        internal suspend fun readyForSwitch(
            context: Context, profile: ProfileItem, candidate: Prepared, speed: AetherSpeedSettings, budgetMs: Long, trace: Trace,
        ): Boolean {
            if (!candidate.scanFallback) return true
            val outrole = speedOutrole(profile, trace).getOrElse { return false }
            if (budgetMs <= 0L) return false
            val quick = speed.forRouteHealth()
            return withTimeoutOrNull(budgetMs) {
                probe(context, candidate.core, candidate.keys, quick, outrole, ping = false,
                    trace = trace, label = "fallback-preflight", instagramDeadline = 0L).connectionMs?.let { it > 0 } == true
            } == true
        }

        internal fun <T> pickNewScoredRoute(
            speed: AetherSpeedSettings, current: AetherSpeedSample?, candidates: List<T>, sample: (T) -> AetherSpeedSample,
        ): T? =
            current?.let { speed.selectReplacement(it, candidates, sampleOf = sample) }
                ?: speed.rank(candidates, sample).firstOrNull()?.first

        internal const val WIREGUARD_SCAN_SECONDS = 90L

        internal fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long =
            if (AetherProtocol.fromString(profile.aetherProtocol) == AetherProtocol.WIREGUARD) WIREGUARD_SCAN_SECONDS * 1000L
            else if (ManagedExits.configured(profile) || AetherExit.of(ManagedConnectionPolicy.effectiveProfile(profile)).let { it.node != null || it.embeddedNode != null }) 60_000L
            else radarSpeed(ManagedConnectionPolicy.read(profile.subscriptionId), verified).cycleTimeoutMs

        private fun radarSpeed(managed: ManagedConnectionPolicy?, verified: Boolean): AetherSpeedSettings {
            val speed = profileActionSpeed(managed, verified = false)
            return if (verified) speed.forVerifiedRadar() else speed.forSuperTurbo()
        }

        private fun profileActionSpeed(
            managed: ManagedConnectionPolicy?, verified: Boolean,
            defaults: AetherSpeedSettings = if (verified) AetherSpeedSettings.read() else AetherSpeedSettings.quickScanDefaults,
        ): AetherSpeedSettings {
            return managed?.speed(managed.speed(defaults), if (verified) "lightning" else "card") ?: defaults
        }

        internal suspend fun scanForProfileAction(
            context: Context, profile: ProfileItem, rebuild: Boolean, ipv6Only: Boolean = read().ipv6Only,
            radarBudgetMs: Long? = null,
            quickLightning: Boolean = false,
            actionBudgetMs: Long = Long.MAX_VALUE,
            allowUnverified: Boolean = true,
            panelScan: Boolean = false,
            managedExitOnly: Boolean = false,
        ): AetherScanResult? {
            val startedAt = SystemClock.elapsedRealtime()
            val managed = ManagedConnectionPolicy.read(profile.subscriptionId)
            val wireGuard = AetherProtocol.fromString(profile.aetherProtocol) == AetherProtocol.WIREGUARD
            val radar = radarBudgetMs != null
            val effective = ManagedConnectionPolicy.effectiveProfile(profile)
            val exit = AetherExit.of(effective)
            val exitPlan = ManagedExits.plan(context, effective)
            if (managedExitOnly && exitPlan?.nodes.isNullOrEmpty()) return null
            val hasExitNode = exitPlan != null || exit.node != null || exit.embeddedNode != null
            val verifiedRadar = radar && rebuild
            if (verifiedRadar && ManagedSubscriptionUpdate.handles(effective.subscriptionId) && !hasExitNode) {
                Trace("profile-refresh").log("scan_skipped reason=missing_exit_node group=${effective.subscriptionId}")
                return null
            }
            if (wireGuard || hasExitNode && (radar || quickLightning)) {
                val network = directNetwork(context) ?: return null
                val budget = minOf(if (wireGuard) WIREGUARD_SCAN_SECONDS * 1000L else 60_000L, radarBudgetMs ?: Long.MAX_VALUE, actionBudgetMs)
                if (budget <= 0L) return null
                val scanProfile = effective.copy(
                    aetherOutrole = null,
                    aetherEmbeddedOutrole = if (managedExitOnly) null else effective.aetherEmbeddedOutrole,
                    aetherExitLoc = if (managedExitOnly) null else effective.aetherExitLoc,
                    aetherScanMode = AetherScanMode.TURBO.type,
                    aetherScanNetwork = if ((!managedExitOnly && wireGuard) || AetherTransport.fromString(effective.aetherTransport) == AetherTransport.HTTP3)
                        AetherScanNetwork.UDP.type else AetherScanNetwork.TCP.type,
                    aetherEndpointCount = 1,
                )
                VpnDiagnosticJournal.recordOperational(
                    "aether_discovery mode=turbo exit=${if (hasExitNode) "configured" else "freedom"} budget_ms=$budget",
                )
                return AetherScanner.scan(context, scanProfile, timeoutMs = budget, candidateLimit = 1, ipv6Only = ipv6Only,
                    allowDirectFallback = !managedExitOnly && (exitPlan != null || !verifiedRadar),
                    requireManagedExit = managedExitOnly,
                    onOutput = { line ->
                        if (line == "Aether: exit node scan returned no endpoint; retrying with Freedom") {
                            VpnDiagnosticJournal.recordOperational("aether_discovery outcome=retry_freedom")
                        }
                    })
                    ?.takeIf { directNetwork(context) == network }
            }
            val verifiedNetwork = if (radar && rebuild) directNetwork(context) else null
            val verifiedAsn = verifiedNetwork?.let { network ->
                val identity = AetherNetworkMemory.cached(context, network)
                    ?: withTimeoutOrNull(1_200L) { AetherNetworkMemory.identify(context, network) }
                AetherNetworkMemory.syncSniDirectory(context, network)
                identity?.asn?.also { AetherNetworkMemory.panelSni(context, network, it) }
            }
            val asnNames = verifiedAsn?.let(AetherNetworkMemory::sniCandidates).orEmpty().takeIf {
                profile.aetherCommand.isNullOrBlank() && AetherProtocol.fromString(profile.aetherProtocol).overMasque
            }.orEmpty()
            val globalNames = if (verifiedNetwork != null && profile.aetherCommand.isNullOrBlank() &&
                AetherProtocol.fromString(profile.aetherProtocol).overMasque
            ) AetherNetworkMemory.sniCandidates(0) else emptyList()
            val directoryNames = (asnNames + globalNames).distinct()
            val quickScan = radar || quickLightning || !rebuild
            val firstValidPing = !rebuild || (radar && !allowUnverified)
            val speed = when {
                radar -> radarSpeed(managed, verified = rebuild)
                quickLightning -> profileActionSpeed(managed, verified = true, defaults = AetherSpeedSettings.quickScanDefaults)
                    .forQuickScan(LIGHTNING_SCAN_SECONDS)
                !rebuild -> profileActionSpeed(managed, verified = false).forSuperTurbo()
                else -> profileActionSpeed(managed, rebuild)
            }.forRouteHealth(firstValidPing)
            val count = when {
                firstValidPing -> 1
                radar && rebuild -> LIGHTNING_CANDIDATES
                radar || !rebuild -> 1
                quickLightning -> LIGHTNING_CANDIDATES
                else -> managed?.endpointCount("lightning") ?: REFRESH_CANDIDATES
            }
            val lockedSni = ManagedConnectionPolicy.effectiveManualMasqueSni(profile, managed)
                ?: directNetwork(context)?.let { network ->
                    AetherNetworkMemory.cached(context, network)?.asn?.let(AetherNetworkMemory::cachedPanelSni)
                }
            val profileNames = ManagedConnectionPolicy.parseMasqueSniList(profile.aetherMasqueSni.orEmpty()).takeIf { it.size > 1 }
            val scanProfile = if (lockedSni == null || profileNames != null) effective else effective.copy(aetherMasqueSni = lockedSni)
            val sniNames = if (!rebuild) emptyList() else if (radar && rebuild) {
                profileNames ?: directoryNames.ifEmpty { managed?.verifiedMasqueSniCandidates(profile).orEmpty() }
            }
                else if (lockedSni != null) emptyList() else managed?.automaticMasqueSniCandidates(profile).orEmpty()
            val sniBudget = if (radar && rebuild && profileNames != null) 20_000L else if (radar && rebuild) AetherMasqueSniRace.RANKING_BUDGET_MS else AetherMasqueSniRace.BUDGET_MS
            val budget = minOf(speed.cycleTimeoutMs, radarBudgetMs ?: Long.MAX_VALUE, actionBudgetMs) -
                (SystemClock.elapsedRealtime() - startedAt)
            if (budget <= 0L) return null
            val deadline = cycleDeadline(budget)
            val network = if (!allowUnverified || firstValidPing || sniNames.isNotEmpty()) {
                directNetwork(context) ?: return null
            } else null
            if (verifiedNetwork != null && network != verifiedNetwork) return null
            val verifiedTrace = if (verifiedRadar) Trace("verified-asn-sni") else null
            verifiedTrace?.log("sni_candidates asn=$verifiedAsn asn_count=${asnNames.size} total=${sniNames.size}")
            val current = if (panelScan || verifiedRadar) {
                val core = AetherCore.of(scanProfile)
                AetherRouteHistory.candidateOf(core.arguments)
                    ?: core.alternatives.firstNotNullOfOrNull(AetherRouteHistory::candidateOf)
            } else null
            val confirmBudget = speed.connectTimeoutMs + speed.timeoutMs
            val hasGlobalFallback = asnNames.isNotEmpty() && globalNames.any { it !in asnNames }
            val sniPhaseBudget = sniBudget + confirmBudget + if (hasGlobalFallback) confirmBudget else 0L
            suspend fun verifySni(route: AetherScanResult, phase: String, phaseDeadline: Long): AetherScanResult? {
                if (directNetwork(context) != network) return null
                val trace = verifiedTrace ?: return null
                val remaining = phaseDeadline - SystemClock.elapsedRealtime()
                trace.log("sni_phase phase=$phase asn=$verifiedAsn candidates=${sniNames.size} budget_ms=$remaining")
                return withTimeoutOrNull(remaining) {
                    val pinned = scanProfile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
                    val core = AetherCore.of(pinned).copy(alternatives = emptyList())
                    val keys = AetherIdentityManager.speedTestSlot(context)
                    val outrole = speedOutrole(scanProfile, trace).getOrElse { return@withTimeoutOrNull null }
                    if (!AetherIdentityManager.ensureRefreshKeys(context, AetherKeyKind.fromString(core.protocol.type), keys)) {
                        trace.log("sni_phase phase=$phase outcome=identity_unavailable")
                        return@withTimeoutOrNull null
                    }
                    if (directNetwork(context) != network) return@withTimeoutOrNull null
                    val fallbackNames = sniNames.filterNot(asnNames::contains)
                    val tiers = profileNames?.let { listOf(it) } ?: listOf(asnNames, fallbackNames).filter { it.isNotEmpty() }
                    for ((tierIndex, names) in tiers.withIndex()) {
                        val tierBudget = phaseDeadline - SystemClock.elapsedRealtime() -
                            if (tierIndex < tiers.lastIndex) confirmBudget else 0L
                        val winner = withTimeoutOrNull(tierBudget) tier@{
                            val rankBudget = minOf(sniBudget, (tierBudget - confirmBudget).coerceAtLeast(0L))
                            val ranked = AetherMasqueSniRace.rankWithinBudget(context, core, keys, names, rankBudget)
                            trace.log("sni_ranked phase=$phase tier=$tierIndex passed=${ranked.size}")
                            (ranked + names).distinct().firstOrNull { name ->
                                if (directNetwork(context) != network) return@tier null
                                val finalCore = core.copy(arguments = AetherMasqueSniRace.argumentsWithSni(core.arguments, name))
                                val sample = probe(context, finalCore, keys, speed, outrole, ping = false,
                                    trace = trace, label = "selected-sni", instagramDeadline = 0L)
                                trace.sample("selected-sni", sample, speed)
                                speed.accepts(sample) && directNetwork(context) == network
                            }
                        }
                        if (winner != null) {
                            trace.log("verified_asn_sni asn=$verifiedAsn sni=$winner outcome=passed phase=$phase")
                            return@withTimeoutOrNull route.copy(candidates = emptyList(), masqueSni = winner,
                                masqueSniRevision = managed?.panelMasqueSniRevision,
                                verifiedSniAsn = verifiedAsn.takeIf { profileNames == null && directoryNames.isNotEmpty() })
                        }
                    }
                    null
                }
            }

            // Verified refresh must discover a different endpoint before ranking its SNI.
            val requireNewEndpoint = panelScan || verifiedRadar
            val scanBudget = deadline - SystemClock.elapsedRealtime() - when {
                sniNames.isEmpty() -> 0L
                verifiedRadar -> sniPhaseBudget
                else -> sniBudget
            }
            if (scanBudget <= 0L) return null
            val results = testProfile(
                context, scanProfile, speed, count, useProfileKeys = sniNames.isEmpty(),
                trigger = if (rebuild && !radar) "lightning" else "profile-refresh",
                budgetMs = scanBudget,
                fallbackPing = !quickScan,
                requireFullDownload = quickScan,
                ipv6Only = ipv6Only,
                allowScanFallback = allowUnverified || sniNames.isNotEmpty(),
                excludeCurrent = requireNewEndpoint,
                expectedNetwork = network.takeIf { verifiedRadar },
            ).filterNot {
                requireNewEndpoint && current != null &&
                    it.route.endpoint == current.endpoint && it.route.innerHop == current.innerHop
            }
            val verified = results.firstOrNull { it.points != null }
            if (firstValidPing && sniNames.isEmpty()) return verified?.route?.takeIf { directNetwork(context) == network }
            if (sniNames.isNotEmpty()) {
                val route = verified?.route ?: results.firstOrNull { it.scanFallback }?.route ?: return null
                if (directNetwork(context) != network) return null
                if (verifiedRadar) return verifySni(route, "discovered-endpoint", deadline)
                val pinned = scanProfile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
                val core = AetherCore.of(pinned).copy(alternatives = emptyList())
                val keys = AetherIdentityManager.speedTestSlot(context)
                val remaining = deadline - SystemClock.elapsedRealtime() -
                    (if (allowUnverified) 0L else speed.connectTimeoutMs + speed.timeoutMs)
                val name = AetherMasqueSniRace.select(context, core, keys, sniNames, remaining)
                if (name == null) return (verified?.route?.takeUnless { allowUnverified } ?: route.takeIf {
                    allowUnverified && (panelScan || !(radar && rebuild))
                })?.takeIf {
                    directNetwork(context) == network
                }
                val finalRoute = route.copy(
                    candidates = emptyList(), masqueSni = name, masqueSniRevision = managed?.panelMasqueSniRevision,
                )
                if (!allowUnverified) {
                    val trace = Trace("profile-action-final-sni")
                    val outrole = speedOutrole(scanProfile, trace).getOrElse { return null }
                    val finalCore = core.copy(arguments = AetherMasqueSniRace.argumentsWithSni(core.arguments, name))
                    val passed = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                        val sample = probe(context, finalCore, keys, speed, outrole, ping = false,
                            trace = trace, label = "selected-sni", instagramDeadline = 0L)
                        trace.sample("selected-sni", sample, speed)
                        speed.accepts(sample)
                    } == true
                    if (!passed) return verified?.route?.takeIf { directNetwork(context) == network }
                }
                return finalRoute.takeIf { directNetwork(context) == network }
            }
            if (!allowUnverified) return verified?.route
            val scanFallback = results.firstOrNull { it.scanFallback }?.route
            if (verified != null || quickScan) return verified?.route ?: scanFallback
            return results.filter { it.sample.connectionMs?.let { time -> time > 0 } == true }
                .minByOrNull { it.sample.pingMs?.takeIf { ping -> ping > 0 } ?: Long.MAX_VALUE }
                ?.route ?: scanFallback
        }

        internal suspend fun scanEditorMasqueSni(
            context: Context, profile: ProfileItem, names: List<String>,
        ): Pair<AetherScanResult, List<Pair<String, Long>>>? = manualTests.withLock {
            val trace = Trace("editor-sni")
            fun skipped(reason: String): Nothing? {
                trace.log("scan_skipped reason=$reason")
                return null
            }
            if (names.isEmpty()) return@withLock skipped("no_names")
            if (!profile.aetherCommand.isNullOrBlank()) return@withLock skipped("custom_command")
            val network = directNetwork(context) ?: return@withLock skipped("no_direct_network")
            val protocol = AetherProtocol.fromString(profile.aetherProtocol)
            if (!protocol.overMasque) return@withLock skipped("unsupported_protocol")
            val slot = AetherIdentityManager.speedTestSlot(context)
            if (withTimeoutOrNull(18_000L) {
                    AetherIdentityManager.ensureRefreshKeys(context, AetherKeyKind.fromString(protocol.type), slot)
                } != true
            ) {
                return@withLock skipped("no_test_identity")
            }
            val original = AetherCore.of(profile)
            val route = AetherRouteHistory.candidateOf(original.arguments)
                ?: original.alternatives.firstNotNullOfOrNull(AetherRouteHistory::candidateOf)
                ?: withTimeoutOrNull(30_000L) {
                    discover(context, speedScanProfile(profile.copy(aetherMasqueSni = names.joinToString(",")), AetherScanMode.IRONCLAD, read().ipv6Only, 1),
                        slot, count = 1, timeout = 30_000L).firstOrNull()
                }
                ?: return@withLock skipped("no_endpoint")
            if (directNetwork(context) != network) return@withLock skipped("network_changed")
            val pinned = profile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
            val core = AetherCore.of(pinned).copy(alternatives = emptyList())
            trace.log("scan_start names=${names.size}")
            val passed = AetherMasqueSniRace.scanAll(context, core, slot, names)
            if (directNetwork(context) != network) return@withLock skipped("network_changed")
            trace.log("scan_end passed=${passed.size}")
            val passedNames = passed.mapTo(mutableSetOf()) { it.first }
            val winner = route.copy(masqueSni = passed.firstOrNull()?.first)
            winner to
                (passed + names.filterNot(passedNames::contains).map { it to 0L })
        }

        internal suspend fun testRegisteredProfile(
            context: Context, profile: ProfileItem, speed: AetherSpeedSettings, mode: AetherRegistrationMode,
        ): List<AetherSpeedResult>? = manualTests.withLock {
            if (!BuildConfig.DEBUG || AetherProtocol.fromString(profile.aetherProtocol) != AetherProtocol.MASQUE ||
                !profile.aetherCommand.isNullOrBlank() || AetherFmt.usesRemovedCarrier(profile)
            ) return@withLock null
            val network = directNetwork(context) ?: return@withLock emptyList()
            val transport = AetherTransport.fromString(profile.aetherTransport)
            val (keys, routes) = AetherRegistrationExperiment.prepareTest(context, mode, transport)
                ?: return@withLock null
            val trace = Trace("manual-${mode.value}")
            val outrole = speedOutrole(profile, trace).getOrElse { return@withLock emptyList() }
            val deadline = cycleDeadline(speed.cycleTimeoutMs)
            val results = mutableListOf<AetherSpeedResult>()
            withTimeoutOrNull(speed.cycleTimeoutMs) {
                for (route in routes) {
                    if (directNetwork(context) != network) break
                    val config = profile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
                    val label = trace.routeId(route)
                    val sample = probe(context, AetherCore.of(config), keys, speed, outrole,
                        ping = true, trace = trace, label = label, instagramDeadline = deadline)
                    trace.sample(label, sample, speed)
                    results += AetherSpeedResult(route, sample)
                }
            }
            if (directNetwork(context) != network) return@withLock emptyList()
            val ranked = speed.rank(results) { it.sample }
            val rankedRoutes = ranked.map { it.first.route }.toSet()
            ranked.map { (result, points) -> result.copy(points = points) } + results.filter { it.route !in rankedRoutes }
        }

        internal suspend fun testProfile(
            context: Context, profile: ProfileItem, speed: AetherSpeedSettings,
            targetCount: Int = AetherScanner.endpointCount(profile),
            useProfileKeys: Boolean = false, trigger: String = "manual",
            budgetMs: Long = speed.cycleTimeoutMs,
            fallbackPing: Boolean = true,
            requireFullDownload: Boolean = false,
            ipv6Only: Boolean = read().ipv6Only,
            allowScanFallback: Boolean = false,
            excludeCurrent: Boolean = false,
            onProbe: (AetherSpeedSample) -> Unit = {},
            expectedNetwork: Network? = null,
        ): List<AetherSpeedResult> = manualTests.withLock {
            val network = directNetwork(context) ?: return@withLock emptyList()
            if (expectedNetwork != null && network != expectedNetwork) return@withLock emptyList()
            val protocol = AetherProtocol.fromString(profile.aetherProtocol)
            val scanProfile = forEndpointScan(profile, ipv6Only)
            val base = AetherCore.of(scanProfile)
            if (!profile.aetherCommand.isNullOrBlank() ||
                AetherCoreManager.torModeOf(base.arguments) != com.v2ray.ang.enums.AetherTor.OFF ||
                AetherCoreManager.psiphonModeOf(base.arguments) != com.v2ray.ang.enums.AetherPsiphon.OFF
            ) return@withLock emptyList()
            val slot = if (useProfileKeys) AetherIdentityManager.workDir(context) else AetherIdentityManager.speedTestSlot(context)
            val count = targetCount
            val transport = AetherTransport.fromString(profile.aetherTransport)
            val remembered = AetherNetworkMemory.cached(context, network)?.asn?.let {
                AetherRouteHistory.forNetwork(it, protocol, transport)
                    ?.candidates()
            }.orEmpty()
            val results = mutableListOf<AetherSpeedResult>()
            val scanOnly = linkedSetOf<AetherScanResult>()
            var baseline: AetherSpeedSample? = null
            val trace = Trace(trigger)
            trace.settings(speed, count, budgetMs)
            val outrole = speedOutrole(profile, trace).getOrElse { return@withLock emptyList() }
            val pinned = speed.downloadConnections?.takeUnless { excludeCurrent }?.let {
                AetherCore.of(profile).copy(alternatives = emptyList())
            }
            val route = pinned?.let { AetherRouteHistory.candidateOf(it.arguments) }
            if (pinned != null && route != null) {
                val sample = withTimeoutOrNull(budgetMs) {
                    if (!useProfileKeys && !AetherIdentityManager.ensureRefreshKeys(context, AetherKeyKind.fromString(protocol.type), slot)) {
                        return@withTimeoutOrNull null
                    }
                    probe(context, pinned, slot, speed, outrole, ping = false, trace = trace,
                        label = "pinned", instagramDeadline = 0L)
                } ?: return@withLock emptyList()
                trace.sample("pinned", sample, speed)
                return@withLock listOf(AetherSpeedResult(route, sample))
            }
            val instagramDeadline = cycleDeadline(budgetMs)
            val end = try {
                withTimeoutOrNull(budgetMs) {
                    if (!useProfileKeys && !AetherIdentityManager.ensureRefreshKeys(context, AetherKeyKind.fromString(protocol.type), slot)) {
                        return@withTimeoutOrNull "identity_unavailable"
                    }
                    val seen = mutableSetOf<String>()
                    if (excludeCurrent) {
                        AetherCoreManager.routeSnapshot()?.candidate?.let { seen += AetherScanner.encode(it) }
                    }
                    if (useProfileKeys || excludeCurrent) {
                        AetherRouteHistory.candidateOf(base.arguments)?.let { seen += AetherScanner.encode(it) }
                    }
                    if (!speed.firstValidPing && allowScanFallback && !excludeCurrent && seen.isNotEmpty()) {
                        baseline = withTimeoutOrNull((budgetMs / 3).coerceAtMost(speed.connectTimeoutMs + speed.timeoutMs)) {
                            probe(context, base.copy(alternatives = emptyList()), slot, speed, outrole, ping = false,
                                trace = trace, label = "active", instagramDeadline = 0L)
                        }
                    }
                    runCandidateCycle(count, speed, seen, { directNetwork(context) == network }, trace = trace,
                        remembered = remembered.filter { it.matchesEndpointFamily(endpointScanFamily(ipv6Only, profile.aetherIpVersion)) },
                        scan = { mode, batch, excluded, _ ->
                            val template = speedScanProfile(scanProfile, mode, ipv6Only, batch)
                            discover(context, template, slot, batch, scanBudget(mode), excluded)
                                .filter { it.matchesEndpointFamily(endpointScanFamily(ipv6Only, profile.aetherIpVersion)) }.also { routes ->
                                    if (allowScanFallback) scanOnly += routes.filter { AetherScanner.encode(it) !in seen }
                                }.map { it to false }
                        },
                        test = { route, _ ->
                            if (allowScanFallback) scanOnly += route
                            val pinnedProfile = scanProfile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
                            val label = trace.routeId(route)
                            val sample = probe(context, AetherCore.of(pinnedProfile), slot, speed, outrole,
                                ping = fallbackPing, trace = trace, label = label, instagramDeadline = instagramDeadline)
                            trace.sample(label, sample, speed)
                            results += AetherSpeedResult(route, sample)
                            onProbe(sample)
                            if (speed.calibrationMode != null) {
                                speed.calibrationMode.accepts(sample)
                            } else if (speed.firstValidPing) {
                                speed.accepts(sample)
                            } else if (requireFullDownload) {
                                speed.acceptsCardRefresh(sample, baseline?.downloadMbps.takeIf { allowScanFallback },
                                    baseline?.pingMs.takeIf { allowScanFallback })
                            } else speed.accepts(sample)
                        })
                } ?: "cycle_timeout"
            } catch (cancelled: CancellationException) {
                trace.log("cycle_end reason=cancelled tested=${results.size}")
                throw cancelled
            }
            trace.log("cycle_end reason=$end tested=${results.size}")
            if (directNetwork(context) != network) return@withLock emptyList()
            if (speed.firstValidPing) {
                return@withLock results.firstOrNull { speed.accepts(it.sample) }
                    ?.let { listOf(it.copy(points = 0)) }
                    ?: scanOnly.firstOrNull()?.let { listOf(AetherSpeedResult(it, AetherSpeedSample(), scanFallback = true)) }
                    .orEmpty()
            }
            speed.calibrationMode?.let { return@withLock it.rank(results) }
            val rankable = if (requireFullDownload && !allowScanFallback) results.filter { speed.acceptsCardRefresh(it.sample) } else results
            val ranked = speed.rank(rankable) { it.sample }
            trace.log("rank scores=" + ranked.joinToString(",") { (result, points) -> "${trace.routeId(result.route)}:$points" })
            val rankedRoutes = ranked.map { it.first.route }.toSet()
            if (ranked.isEmpty()) (scanOnly.randomOrNull()
                ?: savedAlternatives(profile, ipv6Only).randomOrNull().takeIf { allowScanFallback })?.let { route ->
                trace.log("selection reason=scan_only")
                val first = results.firstOrNull { it.route == route } ?: AetherSpeedResult(route, AetherSpeedSample())
                return@withLock listOf(first.copy(scanFallback = true)) + results.filterNot { it.route == route }
            }
            val preferred = if (allowScanFallback) pickNewScoredRoute(speed, baseline, rankable) { it.sample }?.route else null
            if (allowScanFallback && preferred == null && ranked.isNotEmpty()) {
                val active = baseline
                val current = AetherRouteHistory.candidateOf(base.arguments)
                if (active != null && current != null && speed.accepts(active)) {
                    return@withLock listOf(AetherSpeedResult(current, active, points = 0))
                }
            }
            ranked.sortedBy { preferred != null && it.first.route != preferred }
                .map { (result, points) -> result.copy(points = points) } + results.filter { it.route !in rankedRoutes }
        }

        internal suspend fun runCandidateCycle(
            target: Int, speed: AetherSpeedSettings, seen: MutableSet<String>, running: () -> Boolean,
            scan: suspend (AetherScanMode, Int, Set<String>, Boolean) -> List<Pair<AetherScanResult, Boolean>>,
            test: suspend (AetherScanResult, Boolean) -> Boolean,
            trace: Trace? = null,
            alreadyPassed: Int = 0,
            remembered: List<AetherScanResult> = emptyList(),
        ): String = coroutineScope {
            var remaining = (target - alreadyPassed).coerceAtLeast(0)
            var initial = true
            var round = 0
            var pending: Deferred<List<Pair<AetherScanResult, Boolean>>>? = null
            val history = if (speed.lab.queue == "serial") emptyList() else remembered
                .filter { AetherScanner.encode(it) !in seen }.distinctBy(AetherScanner::encode)
                .take(minOf(speed.lab.historyCount.coerceIn(0, 5), remaining))
            val refillCount = speed.lab.refillCount.coerceIn(1, 10)
            var seed = history.map { it to true }
            try {
                while (remaining > 0 && running()) {
                    if (seed.isNotEmpty()) {
                        trace?.log("queue_history count=${seed.size}")
                        if (speed.lab.queue == "prefetch") {
                            val excluded = seen + seed.map { AetherScanner.encode(it.first) }
                            val requested = remaining
                            pending = async {
                                yield()
                                scan(speed.initialScan, requested, excluded, true)
                            }
                        }
                        for ((route, fromHistory) in seed) {
                            if (remaining == 0 || !running()) break
                            if (seen.add(AetherScanner.encode(route)) && test(route, fromHistory)) remaining--
                        }
                        seed = emptyList()
                        continue
                    }
                    val count = if (initial) remaining else minOf(remaining, refillCount)
                    val mode = if (initial) speed.initialScan else speed.secondaryScan
                    round++
                    trace?.log("scan_start round=$round mode=${mode.type} requested=$count remaining=$remaining " +
                        "excluded=${seen.size} scan_budget_ms=${scanBudget(mode)}")
                    val routes = pending?.await() ?: scan(mode, count, seen.toSet(), initial)
                    pending = null
                    trace?.log("scan_result round=$round found=${routes.size} history=${routes.count { it.second }}")
                    initial = false
                    if (speed.lab.queue == "prefetch" && routes.isNotEmpty()) {
                        val exclusions = seen + routes.map { AetherScanner.encode(it.first) }
                        val nextCount = minOf(remaining, refillCount)
                        pending = async {
                            yield()
                            if (running()) scan(speed.secondaryScan, nextCount, exclusions, false) else emptyList()
                        }
                    }
                    var tried = false
                    for ((route, fromHistory) in routes) {
                        if (remaining == 0 || !running()) break
                        if (!seen.add(AetherScanner.encode(route))) {
                            trace?.log("probe_skipped route=${trace.routeId(route)} reason=duplicate")
                            continue
                        }
                        tried = true
                        if (test(route, fromHistory)) remaining--
                        trace?.log("cycle_progress passed=${target - remaining} remaining=$remaining")
                    }
                    if (!tried) delay(250L)
                }
                if (remaining == 0) "target_reached" else "context_changed"
            } finally {
                pending?.cancel()
            }
        }

        private fun scanBudget(mode: AetherScanMode): Long =
            if (mode == AetherScanMode.IRONCLAD) IRONCLAD_BUDGET_MS else TURBO_BUDGET_MS

        private fun speedScanProfile(profile: ProfileItem, mode: AetherScanMode, ipv6Only: Boolean, count: Int): ProfileItem =
            profile.copy(
                aetherScanMode = mode.type,
                aetherIpVersion = endpointScanFamily(ipv6Only, profile.aetherIpVersion).type,
                aetherEndpointCount = count,
                aetherScanNetwork = if (AetherProtocol.fromString(profile.aetherProtocol).overMasque &&
                    AetherTransport.fromString(profile.aetherTransport) == AetherTransport.HTTP2
                ) AetherScanNetwork.TCP.type else AetherScanNetwork.UDP.type,
            )

        private suspend fun discover(
            context: Context, profile: ProfileItem, slot: File, count: Int,
            timeout: Long = if (profile.aetherScanMode == AetherScanMode.TURBO.type) 12_000L else 35_000L,
            excluded: Set<String> = emptySet(),
        ): List<AetherScanResult> {
            val policy = ManagedConnectionPolicy.read(profile.subscriptionId)
            val mode = profile.aetherScanMode.orEmpty()
            if (policy?.flag(mode + "Enabled") == false) return emptyList()
            val tuned = policy?.settings?.get(mode + "Network")?.let { network ->
                profile.copy(aetherScanNetwork = if (network == "auto") "tcp+udp" else network)
            } ?: profile
            val limit = count.coerceAtMost(policy?.number(mode + "CandidateLimit", 1..50) ?: 50)
            val budget = policy?.number(mode + "BudgetSeconds", 1..86400)?.times(1000L) ?: timeout
            val scanExit = AetherExit.of(tuned)
            val exitLabel = when {
                scanExit.embeddedNode != null -> "embedded"
                scanExit.node != null -> "named"
                else -> "freedom"
            }
            VpnDiagnosticJournal.recordOperational("aether_discovery mode=$mode exit=$exitLabel budget_ms=$budget")
            val result = AetherScanner.scan(context, tuned, timeoutMs = budget, keysDir = slot,
                onOutput = { line ->
                    if (line == "Aether: exit node scan returned no endpoint; retrying with Freedom") {
                        VpnDiagnosticJournal.recordOperational("aether_discovery outcome=retry_freedom")
                    }
                },
                candidateLimit = limit, excluded = excluded,
                emptyScanLimit = policy?.number(mode + "RetryCount", 0..10)?.plus(1),
                ipv6Only = tuned.aetherIpVersion == AetherIpVersion.V6.type)
                ?: return emptyList()
            return result.candidates.ifEmpty { listOf(AetherScanner.encode(result)) }
                .distinct().mapNotNull(AetherScanner::decode)
        }

        private suspend fun speedOutrole(
            profile: ProfileItem, trace: Trace, keepMask: Boolean = false,
        ): Result<OutboundBean?> = withContext(Dispatchers.IO) {
            runCatching {
                val (entry, unresolved) = CoreConfigContextBuilder.resolveAetherOutrole(
                    ProfileEntry("endpoint-speed-test", profile), SettingsManager::findProfileEntryViaRemarks,
                )
                check(unresolved == null) { unresolved?.reason?.name.orEmpty() }
                entry?.let { checkNotNull(CoreOutboundBuilder.convert(if (keepMask) it.profile else it.profile.copy(finalMask = null))) }
            }.also { result ->
                result.exceptionOrNull()?.let { error ->
                    if (error is CancellationException) throw error
                    trace.log("outrole_unavailable type=${error.javaClass.simpleName}")
                }
            }
        }

        internal const val MAX_LIVE_CANDIDATES = 4

        internal fun liveRouteCandidates(
            context: Context, profile: ProfileItem, active: AetherCore, activeKeys: File?,
            ipv6Only: Boolean, batchSize: Int, deadline: Long, valid: () -> Boolean,
        ) = flow {
            val current = AetherCoreManager.routeSnapshot()?.candidate ?: AetherRouteHistory.candidateOf(active.arguments)
                ?: return@flow
            val slot = activeKeys ?: AetherIdentityManager.workDir(context)
            val scanArguments = AetherCoreManager.withoutOption(active.arguments, "--ip") +
                listOf("--ip", endpointScanFamily(ipv6Only, profile.aetherIpVersion).type)
            val seen = mutableSetOf(AetherScanner.encode(current))
            val endpoints = mutableSetOf(current.endpoint to current.innerHop)
            var discovered = 0
            var mode = AetherScanMode.IRONCLAD
            while (valid() && discovered < MAX_LIVE_CANDIDATES) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                val count = minOf(batchSize, MAX_LIVE_CANDIDATES - discovered)
                val template = speedScanProfile(profile, mode, ipv6Only, count)
                val batch = discover(context, template, slot, count, minOf(remaining, if (batchSize == 1) 6_000L else 12_000L), seen)
                mode = AetherScanMode.TURBO
                for (route in batch) {
                    if (!valid() || discovered == MAX_LIVE_CANDIDATES || SystemClock.elapsedRealtime() >= deadline) break
                    seen.add(AetherScanner.encode(route))
                    if (!endpoints.add(route.endpoint to route.innerHop)) continue
                    discovered++
                    val args = AetherRouteHistory.argumentsWithCandidate(scanArguments, route) ?: continue
                    val core = active.copy(arguments = args, alternatives = emptyList())
                    emit(Prepared(core, slot, route.copy(
                        masqueSni = AetherCoreManager.valueAfter(args, "--masque-sni"),
                    )))
                }
                if (batch.isEmpty()) delay(250L)
            }
        }

        internal suspend fun balanceLiveRoutes(
            context: Context, profile: ProfileItem, active: AetherCore, activeKeys: File?,
            ipv6Only: Boolean, deadline: Long, trace: Trace, valid: () -> Boolean, history: LearnedRoutes?,
        ): List<Prepared> {
            val snapshot = AetherCoreManager.routeSnapshot()
            if (snapshot?.candidate == null && AetherRouteHistory.candidateOf(active.arguments) == null) return emptyList()
            val primary = withTimeoutOrNull(minOf(7_000L, deadline - SystemClock.elapsedRealtime())) {
                probeLiveTraffic(context, profile, active.port, trace)
            }
            val routes = liveRouteCandidates(context, profile, active, activeKeys, ipv6Only, MAX_LIVE_CANDIDATES,
                minOf(deadline, cycleDeadline(17_000L)), valid).toList()
            trace.log("live_route_pool current=1 discovered=${routes.size}")
            val eligible = mutableListOf<Pair<Prepared, Long>>()
            for (prepared in routes) {
                if (!valid()) return emptyList()
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                val candidate = AetherCoreManager.startLiveRoute(prepared.core, prepared.keys) ?: continue
                val ping = try {
                    withTimeoutOrNull(minOf(7_000L, remaining)) {
                        val ready = AetherCoreManager.awaitReady(4_000L, 100L, { candidate.process.isAlive }) {
                            AetherCoreManager.answersSocks(candidate.port)
                        }
                        if (ready) probeLiveTraffic(context, profile, candidate.port, trace)
                        else null
                    }
                } finally {
                    candidate.process.destroyForcibly()
                }
                trace.log("live_route_candidate route=${trace.routeId(prepared.result)} ping_ms=$ping")
                if (!valid()) return emptyList()
                if (ping != null) {
                    history?.recordSuccess(prepared.result, ping)
                    eligible += prepared to ping
                }
            }
            if (primary != null || !valid()) return emptyList()
            // A transient failure during discovery must not displace a recovered route.
            if (eligible.isNotEmpty() && probeLiveTraffic(context, profile, active.port, trace) != null) return emptyList()
            val ranked = eligible.sortedBy { it.second }
            val rankedPool = ranked.map { AetherScanner.encode(it.first.result) }
            return ranked.map { (candidate, _) ->
                val pool = (listOf(AetherScanner.encode(candidate.result)) + rankedPool).distinct().take(MAX_LIVE_CANDIDATES + 1)
                candidate.copy(result = candidate.result.copy(candidates = pool))
            }
        }

        internal suspend fun confirmLiveRoute(
            context: Context, profile: ProfileItem, route: AetherCoreManager.LiveRoute, trace: Trace,
        ): Long? = withTimeoutOrNull(6_000L) {
            val ready = AetherCoreManager.awaitReady(2_500L, 100L, { route.process.isAlive }) {
                AetherCoreManager.answersSocks(route.port)
            }
            if (ready) probeLiveTraffic(context, profile, route.port, trace) else null
        }

        internal suspend fun probeCandidateTraffic(context: Context, profile: ProfileItem, port: Int, trace: Trace): Long? =
            withTimeoutOrNull(3_000L) {
                measureLiveRoutePing(context, profile, port, listOf(AppConfig.DELAY_TEST_URL), 2_500,
                    trace::log, strict = true).takeIf { it > 0L }
            }

        internal suspend fun probeLiveTraffic(
            context: Context, profile: ProfileItem, port: Int, trace: Trace, onRequestsFinished: () -> Unit = {},
        ): Long? {
            val urls = listOf(AppConfig.YOUTUBE_REACHABILITY_URL, AppConfig.INSTAGRAM_REACHABILITY_URL)
            return withTimeoutOrNull(3_000L) {
                measureLiveRoutePing(context, profile, port, urls, 2_500, trace::log, onRequestsFinished, strict = true)
                    .takeIf { it > 0L }
            }
        }

        internal suspend fun measureLiveRoutePing(
            context: Context, profile: ProfileItem, port: Int, urls: List<String>, timeoutMs: Int, report: (String) -> Unit,
            onRequestsFinished: () -> Unit = {},
            strict: Boolean = false,
        ): Long {
            val outrole = speedOutrole(profile, Trace("live-card-ping"), keepMask = true).getOrElse {
                report("probe_failed reason=outrole_unresolved type=${it.javaClass.simpleName}")
                return -1L
            }
            return AetherEndpointSpeedTest.measureSwitchedRouteDelay(context, port, outrole, urls, timeoutMs,
                report, onRequestsFinished, strict)
        }

        internal suspend fun <T> withInstagramDiagnosticProxy(
            context: Context, profile: ProfileItem, port: Int, block: suspend (Int) -> T?,
        ): T? {
            val outrole = speedOutrole(profile, Trace("instagram-live"), keepMask = true).getOrElse { return null }
            if (outrole == null) return block(port)
            val configuration = AetherEndpointSpeedTest.outroleConfiguration(outrole, port, keepOutroleMask = true)
                ?: return null
            return AetherCoreManager.withProbeExit(context, AetherExit.PLAIN, "instagram-live", configuration, block)
        }

        private fun cycleDeadline(budgetMs: Long): Long {
            val started = SystemClock.elapsedRealtime()
            return started + budgetMs.coerceIn(0L, Long.MAX_VALUE - started)
        }

        private suspend fun probe(
            context: Context, core: AetherCore, keys: File, settings: AetherSpeedSettings, outrole: OutboundBean?, ping: Boolean,
            trace: Trace, label: String, instagramDeadline: Long, instagramAttempts: Int = 1, instagramReel: String? = null,
        ): AetherSpeedSample {
            val port = AetherDelayTester.allocateTestPort(core.port)
            trace.log("probe_start route=$label local_probe=$port protocol=${core.protocol.type} " +
                "transport=${AetherCoreManager.masqueTransportOf(core.arguments).type} outrole=${outrole != null}")
            val unfragmented = AetherCoreManager.withoutFragment(core.arguments)
            val args = AetherCoreManager.withListener(unfragmented, "--bind", port)
                .filterNot { it == "--quick-reconnect" || it == "--no-quick-reconnect" } + "--no-quick-reconnect"
            val instagram = if (BuildConfig.DEBUG) {
                AetherEndpointSpeedTest.InstagramCheck(instagramAttempts, instagramDeadline, instagramReel)
            } else null
            return AetherEndpointSpeedTest.probe(
                context, core.copy(arguments = args, alternatives = emptyList()), keys, settings, ping, outrole, instagram,
            )
        }
    }
}


