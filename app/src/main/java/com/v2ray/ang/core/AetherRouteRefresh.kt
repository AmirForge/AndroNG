package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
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
    val intervalMinutes: Int = MIN_MINUTES,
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
            val minutes = values.getOrNull(0)?.toIntOrNull()?.coerceIn(MIN_MINUTES, MAX_MINUTES) ?: MIN_MINUTES
            val debugDue = if (includeDebugTime) values.getOrNull(3)?.toLongOrNull() ?: 0L else 0L
            return AetherRouteRefresh(minutes, values.getOrNull(1)?.toLongOrNull() ?: 0, values.getOrNull(2) == "true", debugDue)
        }

        fun write(value: AetherRouteRefresh): Boolean {
            val recurring = "${value.intervalMinutes}:${value.anchorMs}:${value.ipv6Only}"
            val saved = if (BuildConfig.DEBUG) "$recurring:${value.debugDueMs}" else recurring
            return MmkvManager.encodeSettings(KEY, saved)
        }

        internal fun endpointScanFamily(ipv6Only: Boolean): AetherIpVersion =
            if (ipv6Only) AetherIpVersion.V6 else AetherIpVersion.V4

        internal fun forEndpointScan(profile: ProfileItem, ipv6Only: Boolean): ProfileItem =
            profile.copy(aetherIpVersion = endpointScanFamily(ipv6Only).type)

        internal fun AetherScanResult.matchesEndpointFamily(ipv6Only: Boolean): Boolean =
            matchesEndpointFamily(endpointScanFamily(ipv6Only))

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

        internal fun directNetwork(context: Context): Network? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            val capabilities = manager.getNetworkCapabilities(network) ?: return null
            return network.takeIf { !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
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
            }

            fun settings(speed: AetherSpeedSettings, target: Int, budgetMs: Long) {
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
            val sniNames = when {
                scheduledComparison -> policy?.masqueSniCandidates(storedProfile, scheduled = true).orEmpty()
                testMasqueSni -> policy?.automaticMasqueSniCandidates(storedProfile).orEmpty()
                else -> emptyList()
            }
            val deadline = cycleDeadline(budgetMs)
            val discoveryBudget = if (sniNames.isNotEmpty()) budgetMs - AetherMasqueSniRace.RANKING_BUDGET_MS else budgetMs
            val outrole = speedOutrole(profile, trace).getOrElse { return null }
            val forceNewRoute = scheduledComparison || requireFullDownload
            val compare = compareActive || scheduledComparison || cardRefresh
            val baselineOutrole = if (activeProfile == null) outrole else speedOutrole(activeProfile, trace).getOrElse { return null }
            val protocol = AetherProtocol.fromString(profile.aetherProtocol)
            val kind = AetherKeyKind.fromString(protocol.type)
            val first = AetherIdentityManager.refreshSlot(context, 0)
            val slot = if (activeKeys == first) AetherIdentityManager.refreshSlot(context, 1) else first
            val live = AetherCoreManager.activeRoute(active)
            val base = if (replacement) AetherCore.of(profile, live.port) else live
            val effectiveSni = policy?.masqueSni(storedProfile)
                ?: ManagedConnectionPolicy.userMasqueSniAt(storedProfile, null)
            val transport = AetherTransport.fromString(profile.aetherTransport)
            val network = directNetwork(context)
            val profileHistory = if (profileGuid != null && network != null && profile.aetherCommand.isNullOrBlank()) {
                AetherRouteHistory.forProfileNetwork(context, network, profileGuid, base.arguments)
            } else null
            val remembered = (profileHistory?.candidates().orEmpty() +
                asn?.let { AetherRouteHistory.forNetwork(it, protocol, transport) }?.candidates().orEmpty())
                .distinctBy(AetherScanner::encode).filter { it.matchesEndpointFamily(ipv6Only) }
            val activeRoute = AetherCoreManager.routeSnapshot()?.candidate ?: AetherRouteHistory.candidateOf(live.arguments)
            val baseArguments = effectiveSni?.let { AetherMasqueSniRace.argumentsWithSni(base.arguments, it) } ?: base.arguments
            val arguments = AetherCoreManager.withoutOption(baseArguments, "--ip") +
                listOf("--ip", endpointScanFamily(ipv6Only).type)
            var fallback: Pair<Prepared, Long>? = null
            val scanOnly = linkedMapOf<String, Prepared>()
            val candidates = mutableListOf<Pair<Prepared, AetherSpeedSample>>()
            var baseline: AetherSpeedSample? = null
            val instagramDeadline = cycleDeadline(budgetMs)
            val instagramReel = policy?.settings?.get("autoInstagramReelUrl").takeIf { scheduledComparison }
            val end = try {
                withTimeoutOrNull(discoveryBudget) {
                    if (!canMeasure()) return@withTimeoutOrNull "context_changed"
                    if (!AetherIdentityManager.ensureRefreshKeys(context, kind, slot)) return@withTimeoutOrNull "identity_unavailable"
                    trace.log("identity_ready")
                    val seen = mutableSetOf<String>()
                    activeRoute?.let { seen += AetherScanner.encode(it) }
                    if (forceNewRoute && activeRoute == null) {
                        trace.log("baseline_skipped reason=active_route_unknown")
                        baseline = AetherSpeedSample()
                    } else if (compare && (scheduledComparison || cardRefresh || activeRoute?.matchesEndpointFamily(ipv6Only) != false)) {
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
                            if (!route.matchesEndpointFamily(ipv6Only)) {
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
                            val core = base.copy(arguments = pinned, alternatives = emptyList())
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
                            val accepted = if (cardRefresh) {
                                speed.acceptsCardRefresh(sample, baseline?.downloadMbps).also {
                                    trace.log("card_comparison route=$label active_download_mbps=${baseline?.downloadMbps} accepted=$it")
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
                return replacement.copy(
                    core = replacement.core.copy(arguments = AetherMasqueSniRace.argumentsWithSni(replacement.core.arguments, name)),
                    result = replacement.result.copy(
                        candidates = emptyList(), masqueSni = name, masqueSniRevision = policy?.panelMasqueSniRevision,
                        sharedMasqueSni = scheduledComparison,
                    ),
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
            val quick = speed.copy(downloadKb = 1, uploadKb = 0)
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

        internal fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long =
            radarSpeed(ManagedConnectionPolicy.read(profile.subscriptionId), verified).cycleTimeoutMs

        private fun radarSpeed(managed: ManagedConnectionPolicy?, verified: Boolean): AetherSpeedSettings =
            profileActionSpeed(managed, verified = false).forQuickScan(AetherSpeedSettings.radarTimeoutSeconds(verified))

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
        ): AetherScanResult? {
            val managed = ManagedConnectionPolicy.read(profile.subscriptionId)
            val radar = radarBudgetMs != null
            val quickScan = radar || quickLightning || !rebuild
            val speed = when {
                radar -> radarSpeed(managed, verified = rebuild)
                quickLightning -> profileActionSpeed(managed, verified = true, defaults = AetherSpeedSettings.quickScanDefaults)
                    .forQuickScan(LIGHTNING_SCAN_SECONDS)
                !rebuild -> profileActionSpeed(managed, verified = false).forSuperTurbo()
                else -> profileActionSpeed(managed, rebuild)
            }
            val count = when {
                radar && rebuild -> LIGHTNING_CANDIDATES
                radar || !rebuild -> 1
                quickLightning -> LIGHTNING_CANDIDATES
                else -> managed?.endpointCount("lightning") ?: REFRESH_CANDIDATES
            }
            val scanProfile = ManagedConnectionPolicy.effectiveProfile(profile)
            val sniNames = if (radar && rebuild) managed?.verifiedMasqueSniCandidates(profile).orEmpty()
                else managed?.automaticMasqueSniCandidates(profile).orEmpty()
            val sniBudget = if (radar && rebuild) AetherMasqueSniRace.RANKING_BUDGET_MS else AetherMasqueSniRace.BUDGET_MS
            val budget = minOf(speed.cycleTimeoutMs, radarBudgetMs ?: Long.MAX_VALUE, actionBudgetMs)
            val deadline = cycleDeadline(budget)
            val network = if (sniNames.isNotEmpty()) directNetwork(context) ?: return null else null
            val current = if (panelScan) AetherRouteHistory.candidateOf(AetherCore.of(scanProfile).arguments) else null
            val results = testProfile(
                context, scanProfile, speed, count, useProfileKeys = sniNames.isEmpty(),
                trigger = if (rebuild && !radar) "lightning" else "profile-refresh",
                budgetMs = if (sniNames.isNotEmpty()) budget - sniBudget else budget,
                fallbackPing = !quickScan,
                requireFullDownload = quickScan,
                ipv6Only = ipv6Only,
                allowScanFallback = allowUnverified || sniNames.isNotEmpty(),
                excludeCurrent = panelScan,
            ).filterNot { current != null && it.route.endpoint == current.endpoint && it.route.innerHop == current.innerHop }
            val verified = results.firstOrNull { it.points != null }
            if (sniNames.isNotEmpty()) {
                val route = verified?.route ?: results.firstOrNull { it.scanFallback }?.route ?: return null
                if (directNetwork(context) != network) return null
                val pinned = scanProfile.copy(aetherEndpointCount = 1).also { AetherScanner.applyScan(it, route) }
                val core = AetherCore.of(pinned).copy(alternatives = emptyList())
                val keys = AetherIdentityManager.speedTestSlot(context)
                val remaining = deadline - SystemClock.elapsedRealtime()
                val name = if (radar && rebuild) AetherMasqueSniRace.selectFastest(context, core, keys, sniNames, remaining)
                    else AetherMasqueSniRace.select(context, core, keys, sniNames, remaining)
                if (name == null) return route.takeIf {
                    allowUnverified && (panelScan || !(radar && rebuild)) && directNetwork(context) == network
                }
                return route.copy(
                    candidates = emptyList(), masqueSni = name, masqueSniRevision = managed?.panelMasqueSniRevision,
                ).takeIf { directNetwork(context) == network }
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
                ?: withTimeoutOrNull(8_000L) {
                    discover(context, speedScanProfile(profile, AetherScanMode.TURBO, read().ipv6Only, 1),
                        slot, count = 1, timeout = 8_000L).firstOrNull()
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
            route.copy(masqueSni = passed.firstOrNull()?.first) to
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
        ): List<AetherSpeedResult> = manualTests.withLock {
            val network = directNetwork(context) ?: return@withLock emptyList()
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
            val instagramDeadline = cycleDeadline(budgetMs)
            val end = try {
                withTimeoutOrNull(budgetMs) {
                    if (!useProfileKeys && !AetherIdentityManager.ensureRefreshKeys(context, AetherKeyKind.fromString(protocol.type), slot)) {
                        return@withTimeoutOrNull "identity_unavailable"
                    }
                    val seen = mutableSetOf<String>()
                    if (useProfileKeys || excludeCurrent) {
                        AetherRouteHistory.candidateOf(base.arguments)?.let { seen += AetherScanner.encode(it) }
                    }
                    if (allowScanFallback && !excludeCurrent && seen.isNotEmpty()) {
                        baseline = withTimeoutOrNull((budgetMs / 3).coerceAtMost(speed.connectTimeoutMs + speed.timeoutMs)) {
                            probe(context, base.copy(alternatives = emptyList()), slot, speed, outrole, ping = false,
                                trace = trace, label = "active", instagramDeadline = 0L)
                        }
                    }
                    runCandidateCycle(count, speed, seen, { directNetwork(context) == network }, trace = trace,
                        remembered = remembered.filter { it.matchesEndpointFamily(ipv6Only) },
                        scan = { mode, batch, excluded, _ ->
                            val template = speedScanProfile(scanProfile, mode, ipv6Only, batch)
                            discover(context, template, slot, batch, scanBudget(mode), excluded)
                                .filter { it.matchesEndpointFamily(ipv6Only) }.also { routes ->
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
                            if (requireFullDownload) {
                                speed.acceptsCardRefresh(sample, baseline?.downloadMbps.takeIf { allowScanFallback })
                            } else speed.accepts(sample)
                        })
                } ?: "cycle_timeout"
            } catch (cancelled: CancellationException) {
                trace.log("cycle_end reason=cancelled tested=${results.size}")
                throw cancelled
            }
            trace.log("cycle_end reason=$end tested=${results.size}")
            if (directNetwork(context) != network) return@withLock emptyList()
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
                aetherIpVersion = endpointScanFamily(ipv6Only).type,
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
            val result = AetherScanner.scan(context, tuned, timeoutMs = budget, keysDir = slot,
                candidateLimit = limit, excluded = excluded,
                emptyScanLimit = policy?.number(mode + "RetryCount", 0..10)?.plus(1),
                ipv6Only = tuned.aetherIpVersion == AetherIpVersion.V6.type)
                ?: return emptyList()
            return result.candidates.ifEmpty { listOf(AetherScanner.encode(result)) }
                .distinct().mapNotNull(AetherScanner::decode)
        }

        private suspend fun speedOutrole(profile: ProfileItem, trace: Trace): Result<OutboundBean?> = withContext(Dispatchers.IO) {
            runCatching {
                val (entry, unresolved) = CoreConfigContextBuilder.resolveAetherOutrole(
                    ProfileEntry("endpoint-speed-test", profile), SettingsManager::findProfileEntryViaRemarks,
                )
                check(unresolved == null) { unresolved?.reason?.name.orEmpty() }
                entry?.let { checkNotNull(CoreOutboundBuilder.convert(it.profile.copy(finalMask = null))) }
            }.also { result ->
                result.exceptionOrNull()?.let { error ->
                    if (error is CancellationException) throw error
                    trace.log("outrole_unavailable type=${error.javaClass.simpleName}")
                }
            }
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
