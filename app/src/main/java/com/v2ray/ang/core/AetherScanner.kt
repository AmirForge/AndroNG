package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import com.v2ray.ang.core.AetherRouteRefresh.Companion.matchesEndpointFamily
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanNetwork
import com.v2ray.ang.enums.AetherTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit
import java.io.File

data class AetherScanResult(
    val endpoint: AetherEndpoint,
    val innerHop: AetherEndpoint? = null,
    val candidates: List<String> = emptyList(),
    val transport: AetherTransport? = null,
    val masqueSni: String? = null,
    val masqueSniRevision: String? = null,
    val sharedMasqueSni: Boolean = false,
    val verifiedSniAsn: Long? = null,
)

object AetherScanner {

    internal const val SCAN_TIMEOUT_MS = 15_000L
    private const val DIAGNOSTIC_SCAN_TIMEOUT_MS = 25_000L
    private const val RANK_TEST_TIMEOUT_MS = 10_000L

    private val masqueGateway = Regex("""selected MASQUE gateway (\S+)""")
    private val wireguardEndpoint = Regex("""selected WireGuard endpoint (\S+)""")
    private val goolHops = Regex("""using cloudflare edge (\S+) \(outer\) and (\S+) \(inner\)""")
    private val mimHops = Regex("""masque-in-masque ready: (\S+) \(outer\) and (\S+) \(inner\)""")
    private val goolOverMasqueReady = Regex("""gool ready: masque (\S+) carries wireguard (\S+)""")
    private val exitAccepted = Regex("""exit location \S+ accepted""")
    private val exitRejected = Regex("""exit location \S+ rejected""")

    internal fun applyScan(profile: ProfileItem, result: AetherScanResult, replaceUserSni: Boolean = false) {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        profile.aetherTestedMasqueSni = result.masqueSni.takeIf { protocol.overMasque }
        profile.aetherTestedMasqueSniRevision = result.masqueSniRevision.takeIf { profile.aetherTestedMasqueSni != null }
        profile.aetherSharedMasqueSni = result.sharedMasqueSni && profile.aetherTestedMasqueSni != null
        if (replaceUserSni && profile.aetherSharedMasqueSni) {
            profile.aetherUserMasqueSni = null
            profile.aetherUserMasqueSniRevision = null
        }
        val candidates = result.candidates.ifEmpty { listOf(encode(result)) }.take(endpointCount(profile))
        result.transport?.let { profile.aetherTransport = it.type }
        // Keep a single-family profile compatible with the endpoint selected by a new scan.
        val configuredFamily = AetherIpVersion.fromString(profile.aetherIpVersion)
        val selectedFamily = familyAfterScan(configuredFamily, result)
        if (selectedFamily != configuredFamily) profile.aetherIpVersion = selectedFamily.type
        profile.aetherEndpoints = candidates.takeIf { endpointCount(profile) > 1 }
        if (protocol.twoHops) {
            profile.aetherWiwOuter = result.endpoint.toString()
            result.innerHop?.let { profile.aetherWiwInner = it.toString() }
        } else {
            profile.server = result.endpoint.host
            profile.serverPort = result.endpoint.port.toString()
        }
        profile.description = com.v2ray.ang.handler.AngConfigManager.generateDescription(profile)
        profile.aetherSetupPending = null
    }

    internal fun familyAfterScan(configured: AetherIpVersion, result: AetherScanResult): AetherIpVersion = when {
        configured == AetherIpVersion.V4 && result.matchesEndpointFamily(AetherIpVersion.V6) -> AetherIpVersion.V6
        configured == AetherIpVersion.V6 && result.matchesEndpointFamily(AetherIpVersion.V4) -> AetherIpVersion.V4
        else -> configured
    }

    internal suspend fun prepareNetwork(
        context: Context,
        allowVpnDisconnect: Boolean = true,
        stopOwnService: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext true
        fun usesVpn(): Boolean = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

        val vpnOnDefaultNetwork = usesVpn()
        if (!vpnOnDefaultNetwork && !stopOwnService) return@withContext true
        if (!allowVpnDisconnect) return@withContext false
        if (vpnOnDefaultNetwork && VpnService.prepare(context) != null) return@withContext false

        withTimeoutOrNull(8_000L) {
            LauncherManager.awaitStopDispatch(context)
            if (vpnOnDefaultNetwork) com.v2ray.ang.helper.MessageHelper.sendSoarCommand(context, "stop")
            while (usesVpn()) delay(150)
            true
        } ?: false
    }

    suspend fun scan(
        context: Context,
        profile: ProfileItem,
        onOutput: (String) -> Unit = {},
        onCandidates: (List<String>) -> Unit = {},
        timeoutMs: Long = if (AetherProtocol.fromString(profile.aetherProtocol) == AetherProtocol.WIREGUARD)
            AetherRouteRefresh.WIREGUARD_SCAN_SECONDS * 1000L else SCAN_TIMEOUT_MS,
        keysDir: File? = null,
        candidateLimit: Int = endpointCount(profile),
        excluded: Set<String> = emptySet(),
        emptyScanLimit: Int? = null,
        ipv6Only: Boolean = AetherRouteRefresh.read().ipv6Only,
        allowDirectFallback: Boolean = true,
        requireManagedExit: Boolean = false,
    ): AetherScanResult? {
        val scanProfile = AetherRouteRefresh.forEndpointScan(profile, ipv6Only)
        val partial = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
        val plan = ManagedExits.plan(context, profile)
        if (requireManagedExit && plan?.nodes.isNullOrEmpty()) return null
        val exit = if (plan == null) AetherExit.of(profile) else AetherExit.PLAIN
        val hasExitNode = exit.node != null || exit.embeddedNode != null
        val tryFreedom = allowDirectFallback && hasExitNode
        val startedAt = System.nanoTime()
        fun remaining(): Long = timeoutMs - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        suspend fun attempt(route: AetherExit, budget: Long): AetherScanResult? {
            if (budget <= 0L) return null
            return withTimeoutOrNull(budget) {
                val discover: suspend (Int?) -> AetherScanResult? = { exitPort ->
                    collectTransportCandidates(scanProfile, onOutput, { candidates ->
                        partial.set(candidates.toList())
                        onCandidates(candidates)
                    }, budget, candidateLimit, excluded, emptyScanLimit) { next, output, timeout ->
                        scanOnce(context, next, output, timeout, exitPort, keysDir)
                    }
                }
                if (keysDir != null && route.node == null && route.embeddedNode == null) discover(null) else {
                    AetherCoreManager.withProbeExit(context, route, "aether-scan") { discover(it) }
                }
            } ?: partial.get().firstOrNull()?.let(::decode)?.copy(candidates = partial.get())
        }

        if (plan != null && plan.nodes.isNotEmpty()) {
            val routes = plan.nodes.map { AetherExit(embeddedNode = it.profile) } +
                if (allowDirectFallback) listOf(AetherExit.PLAIN) else emptyList()
            for ((index, route) in routes.withIndex()) {
                partial.set(emptyList())
                val budget = if (index < plan.nodes.size) minOf(10_000L, remaining()) else remaining()
                if (budget <= 0) break
                try {
                    attempt(route, budget)?.let { return it }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    onOutput("Aether exit unavailable")
                }
            }
            return null
        }
        val result = attempt(exit, if (tryFreedom) (timeoutMs / 2).coerceAtLeast(1L) else timeoutMs)
        if (result != null || !tryFreedom) return result
        onOutput("Aether: exit node scan returned no endpoint; retrying with Freedom")
        return attempt(AetherExit.PLAIN, remaining())
    }

    /** Reference templates all use one direct exit. Holding it once lets the native scans overlap. */
    internal suspend fun scanReferences(
        context: Context,
        profiles: List<ProfileItem>,
        onResult: suspend (Int, AetherScanResult?) -> Unit,
    ) {
        if (profiles.isEmpty()) return
        coroutineScope {
            val diagnostic = profiles.all {
                it.subscriptionId == com.v2ray.ang.ui.main.AETHER_DIAGNOSTIC_GROUP
            }
            val budget = if (diagnostic || profiles.any { it.aetherScanMode == "ironclad" }) {
                DIAGNOSTIC_SCAN_TIMEOUT_MS
            } else 10_000L
            val results = kotlinx.coroutines.channels.Channel<Pair<Int, AetherScanResult?>>(profiles.size)
            val reported = mutableSetOf<Int>()
            val partial = profiles.map { java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList()) }
            launch {
                try {
                    withTimeoutOrNull(budget) {
                        AetherCoreManager.withProbeExit(context, AetherExit.of(profiles.first()), "aether-reference-scan") { port ->
                            coroutineScope {
                                profiles.mapIndexed { index, profile -> async {
                                    val candidateLimit = if (profile.aetherScanMode == "ironclad") {
                                        (profile.aetherEndpointCount ?: 1).coerceIn(1, 100)
                                    } else endpointCount(profile)
                                    val result = collectTransportCandidates(profile, {}, { partial[index].set(it.toList()) }, budget, candidateLimit) { next, output, timeout ->
                                        scanOnce(context, next, output, timeout, port)
                                    }
                                    synchronized(reported) {
                                        results.trySend(index to result)
                                        reported.add(index)
                                    }
                                } }.awaitAll()
                            }
                        }
                    }
                    profiles.indices.filterNot { it in reported }.forEach { index ->
                        val candidates = partial[index].get()
                        results.send(index to candidates.firstOrNull()?.let(::decode)?.copy(candidates = candidates))
                    }
                } finally {
                    results.close()
                }
            }
            for ((index, result) in results) {
                onResult(index, result)
            }
        }
    }

    internal fun scanTransports(profile: ProfileItem): List<AetherTransport> {
        if (!AetherProtocol.fromString(profile.aetherProtocol).overMasque) return listOf(AetherTransport.HTTP3)
        if (profile.aetherTransport == AetherTransport.HTTP3.type) return listOf(AetherTransport.HTTP3)
        return when (AetherScanNetwork.fromString(profile.aetherScanNetwork)) {
            AetherScanNetwork.TCP -> listOf(AetherTransport.HTTP2)
            AetherScanNetwork.UDP -> listOf(AetherTransport.HTTP3)
            AetherScanNetwork.BOTH -> listOf(AetherTransport.fromString(profile.aetherTransport)).let {
                it + AetherTransport.entries.filterNot(it::contains)
            }
        }
    }

    /** Both carriers compete for one result list; filling it cancels every remaining scan. */
    internal suspend fun collectTransportCandidates(
        profile: ProfileItem,
        onOutput: (String) -> Unit,
        onCandidates: (List<String>) -> Unit,
        timeoutMs: Long = SCAN_TIMEOUT_MS,
        candidateLimit: Int = endpointCount(profile),
        excluded: Set<String> = emptySet(),
        emptyScanLimit: Int? = null,
        scan: suspend (ProfileItem, (String) -> Unit, Long) -> AetherScanResult?,
    ): AetherScanResult? = coroutineScope {
        val count = candidateLimit
        val transports = scanTransports(profile)
        val overMasque = AetherProtocol.fromString(profile.aetherProtocol).overMasque
        val family = AetherIpVersion.fromString(profile.aetherIpVersion)
        val found = linkedSetOf<String>()
        val lock = Any()
        val done = CompletableDeferred<Unit>()
        val remaining = AtomicInteger(transports.size)
        var publishedCount = 0

        fun publishProgress() {
            if (publishedCount == found.size) return
            onCandidates(found.toList())
            publishedCount = found.size
        }

        fun collect(result: AetherScanResult, transport: AetherTransport) = synchronized(lock) {
            if (!result.matchesEndpointFamily(family)) return@synchronized
            val tagged = encode(result.copy(candidates = emptyList(), transport = transport.takeIf { overMasque }))
            if (tagged !in excluded && found.size < count && found.add(tagged)) {
                if (found.size % 10 == 0 || found.size == count) publishProgress()
                if (found.size == count) done.complete(Unit)
            }
        }
        val jobs = transports.map { transport -> launch {
            try {
                val next = profile.copy(aetherTransport = transport.type, aetherEndpointCount = count)
                val excludedForTransport = excluded.mapNotNull(::decode).filter {
                    it.transport == null || it.transport == transport
                }.map { encode(it.copy(transport = null)) }.toSet()
                val result = collectCandidates(next, onOutput, {}, timeoutMs, excludedForTransport,
                    onCandidate = { collect(it, transport) }, candidateLimit = count, emptyScanLimit = emptyScanLimit) { output, timeout ->
                    scan(next, output, timeout)
                }
                result?.let { value ->
                    value.candidates.ifEmpty { listOf(encode(value)) }.mapNotNull(::decode).forEach { collect(it, transport) }
                }
            } catch (cancelled: CancellationException) {
                done.completeExceptionally(cancelled)
                throw cancelled
            } finally {
                if (remaining.decrementAndGet() == 0) done.complete(Unit)
            }
        } }
        try {
            withTimeoutOrNull(timeoutMs) { done.await() }
        } finally {
            jobs.forEach { it.cancel() }
            withContext(NonCancellable) { jobs.forEach { it.cancelAndJoin() } }
            done.cancel()
            synchronized(lock) { publishProgress() }
        }
        synchronized(lock) {
            val values = found.toList()
            values.firstOrNull()?.let(::decode)?.copy(candidates = values)
        }
    }

    internal suspend fun collectCandidates(
        profile: ProfileItem,
        onOutput: (String) -> Unit,
        onCandidates: (List<String>) -> Unit,
        timeoutMs: Long = SCAN_TIMEOUT_MS,
        excluded: Set<String> = emptySet(),
        onCandidate: (AetherScanResult) -> Unit = {},
        candidateLimit: Int = endpointCount(profile),
        emptyScanLimit: Int? = null,
        scan: suspend ((String) -> Unit, Long) -> AetherScanResult?,
    ): AetherScanResult? {
        val count = candidateLimit
        val family = AetherIpVersion.fromString(profile.aetherIpVersion)
        if (count == 1 && excluded.isEmpty() && emptyScanLimit == null) {
            return scan(onOutput, timeoutMs)?.takeIf { it.matchesEndpointFamily(family) }
        }
        val found = linkedSetOf<String>()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var emptyScans = 0
        var publishedCount = 0
        while (found.size < count && System.nanoTime() < deadline && emptyScans < (emptyScanLimit ?: 3)) {
            val before = found.size
            fun collect(result: AetherScanResult) {
                if (!result.matchesEndpointFamily(family)) return
                val encoded = encode(result)
                if (found.size >= count || encoded in excluded || !found.add(encoded)) return
                onCandidate(result)
                if (found.size % 10 == 0 || found.size == count) {
                    onCandidates(found.toList())
                    publishedCount = found.size
                }
            }
            val result = scan({ line ->
                onOutput(line)
                if (AetherProtocol.fromString(profile.aetherProtocol) == AetherProtocol.MASQUE && profile.aetherExitLoc.isNullOrBlank()) {
                    candidate.find(line)?.groupValues?.get(1)?.let(::endpointOf)
                        ?.let { collect(AetherScanResult(it)) }
                }
            }, (deadline - System.nanoTime()).coerceAtLeast(0) / 1_000_000)
            result?.let(::collect)
            emptyScans = if (found.size == before) emptyScans + 1 else 0
        }
        val candidates = found.toList()
        if (candidates.size != publishedCount) onCandidates(candidates)
        return candidates.firstOrNull()?.let(::decode)?.copy(candidates = candidates)
    }

    fun endpointCount(profile: ProfileItem): Int = (profile.aetherEndpointCount ?: 1).coerceIn(1, 50)

    fun encode(result: AetherScanResult): String =
        result.transport?.let { "${it.type}@" }.orEmpty() + listOfNotNull(result.endpoint, result.innerHop).joinToString("|")

    fun decode(value: String): AetherScanResult? {
        val transport = if ('@' in value) AetherTransport.entries.find { it.type == value.substringBefore('@') } ?: return null else null
        val parts = value.substringAfter('@', value).split('|')
        if (parts.size !in 1..2) return null
        val endpoint = AetherEndpoint.parse(parts[0]) ?: return null
        val inner = if (parts.size == 2) AetherEndpoint.parse(parts[1]) ?: return null else null
        return AetherScanResult(endpoint, inner, transport = transport)
    }

    fun candidates(profile: ProfileItem): List<AetherScanResult> = profile.aetherEndpoints.orEmpty()
        .asSequence().filterNotNull().mapNotNull(::decode).distinct().take(endpointCount(profile)).toList()

    /** All candidates share a direct exit and have separate SOCKS listeners for the traffic check. */
    internal suspend fun rankEndpoints(
        context: Context, profile: ProfileItem, result: AetherScanResult, keysDir: File? = null,
    ): AetherScanResult? {
        val routes = result.candidates.ifEmpty { listOf(encode(result)) }.distinct()
        val rank: suspend (Int?) -> AetherScanResult? = { exitPort ->
            coroutineScope {
                val parallelism = Semaphore(10)
                val portAllocation = kotlinx.coroutines.sync.Mutex()
                val ports = mutableSetOf<Int>()
                val checked = routes.map { route ->
                    async(Dispatchers.IO) {
                        parallelism.withPermit {
                            val candidate = decode(route) ?: return@withPermit null
                            val protocol = AetherProtocol.fromString(profile.aetherProtocol)
                            val pinned = profile.copy(
                                server = candidate.endpoint.host,
                                serverPort = candidate.endpoint.port.toString(),
                                aetherWiwOuter = candidate.endpoint.toString().takeIf { protocol.twoHops },
                                aetherWiwInner = candidate.innerHop?.toString(),
                                aetherTransport = candidate.transport?.type ?: profile.aetherTransport,
                                aetherEndpoints = null,
                                aetherEndpointCount = 1,
                            )
                            val port = portAllocation.withLock {
                                generateSequence { AetherDelayTester.allocateTestPort(AetherCoreManager.socksPort) }
                                    .first(ports::add)
                            }
                            val start = System.nanoTime()
                            val deadline = start + TimeUnit.MILLISECONDS.toNanos(RANK_TEST_TIMEOUT_MS)
                            withTimeoutOrNull(RANK_TEST_TIMEOUT_MS) {
                                val pinnedCore = AetherCore.of(pinned, port)
                                val core = pinnedCore.copy(arguments =
                                    pinnedCore.arguments.filterNot { it == "--quick-reconnect" } + "--no-quick-reconnect")
                                AetherCoreManager.withLocalTestProcess(context, core, exitPort, port, keysDir) { output ->
                                    val ready = AetherDelayTester.awaitListening(port, output, deadline) { line ->
                                        line.contains("tunnel ended") || line.contains("rescanning")
                                    }
                                    if (!ready) return@withLocalTestProcess null
                                    AetherEndpointSpeedTest.candidateHealth(port, RANK_TEST_TIMEOUT_MS)
                                        ?.let { route to (System.nanoTime() - start) }
                                }
                            }
                        }
                    }
                }.awaitAll().filterNotNull().sortedBy { it.second }.map { it.first }
                checked.firstOrNull()?.let(::decode)?.copy(candidates = checked)
            }
        }
        return if (keysDir != null) rank(null) else {
            AetherCoreManager.withProbeExit(context, AetherExit.of(profile), "aether-radar-ranking") { rank(it) }
        }
    }

    private val candidate = Regex("""candidate ok (\S+) rtt=""")

    private suspend fun scanOnce(
        context: Context,
        profile: ProfileItem,
        onOutput: (String) -> Unit,
        timeoutMs: Long = SCAN_TIMEOUT_MS,
        exitPort: Int?,
        keysDir: File? = null,
    ): AetherScanResult? {
        val protocol = AetherProtocol.fromString(profile.aetherProtocol)
        val port = withContext(Dispatchers.IO) { AetherCoreManager.scanPort(profile) }
        val family = AetherIpVersion.fromString(profile.aetherIpVersion)
        val matchEndpoint = matcher(protocol, exitRuled = !profile.aetherExitLoc.isNullOrBlank())
        return AetherCoreManager.runUntilOnExit(
            context = context,
            arguments = AetherCoreManager.withoutFragment(AetherCoreManager.buildArguments(profile, port, scan = true)),
            exitPort = exitPort,
            timeoutMs = timeoutMs,
            source = "aether-scan",
            onOutput = onOutput,
            match = { line -> matchEndpoint(line)?.takeIf { it.matchesEndpointFamily(family) } },
            keysDir = keysDir,
        )
    }

    /**
     * What ends a scan, line by line. Without an exit rule, the line that names the endpoint. With
     * one, the core names its endpoint before it checks the exit behind it and looks again when the
     * rule refuses it, so the endpoint named last counts only once the core has accepted its exit.
     * Masque-in-masque and WireGuard over MASQUE say they are ready after that check, so their line
     * stands on its own either way.
     */
    internal fun matcher(protocol: AetherProtocol, exitRuled: Boolean): (String) -> AetherScanResult? {
        if (!exitRuled || protocol == AetherProtocol.MIM || protocol == AetherProtocol.WG_OVER_MASQUE) return { line -> parse(protocol, line) }
        var named: AetherScanResult? = null
        return { line ->
            val found = parse(protocol, line)
            when {
                found != null -> {
                    named = found
                    null
                }

                exitAccepted.containsMatchIn(line) -> named
                exitRejected.containsMatchIn(line) -> {
                    named = null
                    null
                }

                else -> null
            }
        }
    }

    fun parse(protocol: AetherProtocol, line: String): AetherScanResult? = when (protocol) {
        AetherProtocol.GOOL -> hopsOf(goolHops, line)
        AetherProtocol.MIM -> hopsOf(mimHops, line)
        AetherProtocol.MASQUE -> masqueGateway.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
        AetherProtocol.WIREGUARD -> wireguardEndpoint.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
        // Once the whole tunnel carries, the gateway alone: the WireGuard endpoint inside it is the profile's, which the scan kept.
        AetherProtocol.WG_OVER_MASQUE -> goolOverMasqueReady.find(line)?.let { endpointOf(it.groupValues[1]) }?.let(::AetherScanResult)
    }

    private fun hopsOf(hops: Regex, line: String): AetherScanResult? = hops.find(line)?.let { match ->
        val outer = endpointOf(match.groupValues[1])
        val inner = endpointOf(match.groupValues[2])
        if (outer != null && inner != null) AetherScanResult(outer, inner) else null
    }

    private fun endpointOf(text: String): AetherEndpoint? {
        AetherEndpoint.parse(text)?.let { return it }
        val separator = text.lastIndexOf(':')
        if (separator <= 0) return null
        return AetherEndpoint.of(text.substring(0, separator), text.substring(separator + 1))
    }
}


