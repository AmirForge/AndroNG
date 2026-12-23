package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.AetherRouteRefresh.Companion.matchesEndpointFamily
import com.v2ray.ang.core.AetherRouteRefresh.Companion.endpointScanFamily
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.security.MessageDigest

/** Recent validated routes for this profile and Android's current underlying network. */
internal class AetherRouteHistory private constructor(context: Context, private val key: String) {
    private val history = context.getSharedPreferences("aether_route_history", Context.MODE_PRIVATE)
    val preferred: String? get() = history.getString(key, null)?.substringAfter(':')

    fun record(arguments: List<String>) = synchronized(lock) {
        val editor = history.edit()
        val entries = history.all.filterKeys { it != key }
        if (entries.size >= 32) {
            entries.entries.sortedBy { (it.value as? String)?.substringBefore(':')?.toLongOrNull() ?: 0L }
                .take(entries.size - 31).forEach { editor.remove(it.key) }
        }
        editor.putString(key, "${System.currentTimeMillis()}:${fingerprint(arguments)}").apply()
    }

    companion object {
        private val lock = Any()
        private const val LEARNED_ROUTES_KEY = "aether_learned_routes_v1"
        private const val VERIFIED_BACKUPS_KEY = "aether_verified_backups_v1"

        fun forNetwork(asn: Long, protocol: AetherProtocol, transport: AetherTransport): LearnedRoutes? {
            if (asn !in 1..4_294_967_295L) return null
            return learnedRoutes(LEARNED_ROUTES_KEY, asn.toString(), protocol, transport)
        }

        fun forProfileNetwork(context: Context, network: Network, guid: String, arguments: List<String>): LearnedRoutes? {
            val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (boot < 0) return null
            return learnedRoutes(
                VERIFIED_BACKUPS_KEY, digest("$boot:${network.networkHandle}:$guid"),
                AetherCoreManager.protocolOf(arguments), AetherCoreManager.masqueTransportOf(arguments),
            )
        }

        fun backupArguments(arguments: List<String>, candidates: List<AetherScanResult>, ipv6Only: Boolean): List<String>? {
            val current = candidateOf(arguments)
            return candidates.firstNotNullOfOrNull { candidate ->
                if (!candidate.matchesEndpointFamily(endpointScanFamily(ipv6Only, AetherCoreManager.valueAfter(arguments, "--ip")))) return@firstNotNullOfOrNull null
                val pinned = argumentsWithCandidate(arguments, candidate) ?: return@firstNotNullOfOrNull null
                pinned.takeUnless { candidateOf(it) == current }
            }
        }

        fun rememberedArguments(arguments: List<String>, candidates: List<AetherScanResult>, ipv6Only: Boolean): List<List<String>> =
            candidates.mapNotNull { candidate ->
                if (!candidate.matchesEndpointFamily(endpointScanFamily(ipv6Only, AetherCoreManager.valueAfter(arguments, "--ip")))) return@mapNotNull null
                val pinned = argumentsWithCandidate(arguments, candidate) ?: return@mapNotNull null
                val sni = candidate.masqueSni?.takeIf(AetherFmt::isMasqueSni)
                if (sni != null && AetherCoreManager.protocolOf(pinned).overMasque)
                    AetherMasqueSniRace.argumentsWithSni(pinned, sni) else pinned
            }.distinct()

        fun recoveryArguments(
            arguments: List<String>, current: AetherScanResult, candidates: List<AetherScanResult>, ipv6Only: Boolean,
        ): List<List<String>> =
            rememberedArguments(arguments, candidates, ipv6Only).filter { command ->
                val route = candidateOf(command)
                route?.endpoint != current.endpoint || route?.innerHop != current.innerHop ||
                    effectiveMasqueSni(command) != (current.masqueSni ?: AppConfig.AETHER_MASQUE_SNI)
            }

        private fun effectiveMasqueSni(arguments: List<String>): String =
            AetherCoreManager.valueAfter(arguments, "--masque-sni") ?: AppConfig.AETHER_MASQUE_SNI

        private fun learnedRoutes(
            key: String, group: String, protocol: AetherProtocol, transport: AetherTransport,
        ): LearnedRoutes {
            val carrier = if (protocol.overMasque) transport.type else "udp"
            return LearnedRoutes(
                "$group/${protocol.type}/$carrier",
                protocol,
                transport,
                read = { MmkvManager.decodeSettingsString(key) },
                update = { transform ->
                    if (!MmkvManager.updateSettingsString(key, transform)) {
                        LogUtil.w(AppConfig.TAG, "Aether: could not persist learned routes")
                    }
                },
            )
        }

        fun restartBackupArguments(
            arguments: List<String>, current: AetherScanResult?, candidates: List<AetherScanResult>, ipv6Only: Boolean,
            enforcedSni: String? = null,
        ): List<List<String>> {
            // Compare and limit only after applying the SNI that will actually be dialed.
            val effective = if (enforcedSni == null) candidates else candidates.map { it.copy(masqueSni = enforcedSni) }
            val commands = if (current == null) rememberedArguments(arguments, effective, ipv6Only)
                else recoveryArguments(arguments, current, effective, ipv6Only)
            return commands.take(AetherRouteRefresh.MAX_LIVE_CANDIDATES)
        }

        /** Extracts only endpoint addresses. The rest of the command may contain profile-specific settings. */
        fun candidateOf(arguments: List<String>): AetherScanResult? {
            val protocol = AetherCoreManager.protocolOf(arguments)
            val (outer, inner) = endpointFlags(protocol)
            return AetherScanResult(
                endpoint = AetherEndpoint.parse(AetherCoreManager.valueAfter(arguments, outer)) ?: return null,
                innerHop = inner?.let { AetherEndpoint.parse(AetherCoreManager.valueAfter(arguments, it)) },
                transport = AetherCoreManager.masqueTransportOf(arguments).takeIf { protocol.overMasque },
            )
        }

        /** Overlays a learned endpoint onto generated arguments, leaving the profile's carrier and trust settings intact. */
        fun argumentsWithCandidate(arguments: List<String>, candidate: AetherScanResult): List<String>? {
            val protocol = AetherCoreManager.protocolOf(arguments)
            val transport = AetherCoreManager.masqueTransportOf(arguments)
            val family = AetherIpVersion.fromString(AetherCoreManager.valueAfter(arguments, "--ip"))
            val (outerFlag, innerFlag) = endpointFlags(protocol)
            val outer = AetherEndpoint.of(candidate.endpoint.host, candidate.endpoint.port.toString()) ?: return null
            val inner = candidate.innerHop?.let { AetherEndpoint.of(it.host, it.port.toString()) ?: return null }
            if (!matchesRoute(protocol, transport, outer, inner, candidate.transport)) return null
            if (!matchesFamily(outer, family) || protocol.distinctHops && inner != null && !matchesFamily(inner, family)) return null

            val withOuter = AetherCoreManager.withoutOption(arguments, outerFlag) + listOf(outerFlag, outer.toString())
            if (innerFlag == null) return withOuter
            if (protocol == AetherProtocol.WG_OVER_MASQUE) {
                // This tunneled WireGuard peer belongs to the profile or its key. Only the MASQUE gateway is learned.
                val ownInner = AetherEndpoint.parse(AetherCoreManager.valueAfter(arguments, innerFlag))
                return withOuter.takeIf { inner == null || ownInner == inner }
            }
            val scanFlag = if (protocol == AetherProtocol.GOOL) "--wiw-scan" else "--mim-scan"
            return AetherCoreManager.withoutOption(withOuter, innerFlag).filterNot { it == scanFlag } +
                listOf(innerFlag, inner?.toString() ?: return null)
        }

        private fun endpointFlags(protocol: AetherProtocol): Pair<String, String?> = when (protocol) {
            AetherProtocol.GOOL -> "--wiw-outer" to "--wiw-inner"
            AetherProtocol.MIM -> "--mim-outer" to "--mim-inner"
            AetherProtocol.WG_OVER_MASQUE -> "--peer" to "--gool-peer"
            else -> "--peer" to null
        }

        private fun matchesFamily(endpoint: AetherEndpoint, family: AetherIpVersion): Boolean = when (family) {
            AetherIpVersion.V4 -> ':' !in endpoint.host
            AetherIpVersion.V6 -> ':' in endpoint.host
            AetherIpVersion.DUAL -> true
        }

        internal fun matchesRoute(
            protocol: AetherProtocol,
            transport: AetherTransport,
            outer: AetherEndpoint,
            inner: AetherEndpoint?,
            candidateTransport: AetherTransport?,
        ): Boolean = (!protocol.distinctHops || inner != null && inner.host != outer.host) &&
            (protocol.twoHops || inner == null) &&
            (!protocol.overMasque || candidateTransport == null || candidateTransport == transport)

        fun forProfile(context: Context, guid: String): AetherRouteHistory? {
            val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = connectivity.activeNetwork ?: return null
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (boot < 0) return null
            return AetherRouteHistory(context, digest("$boot:${network.networkHandle}:$guid"))
        }

        fun fingerprint(arguments: List<String>): String =
            digest(AetherCoreManager.tunnelArguments(arguments).joinToString("\u0000"))

        fun order(commands: List<List<String>>, preferred: String?): List<List<String>> {
            val index = if (preferred == null) -1 else commands.indexOfFirst { fingerprint(it) == preferred }
            if (index <= 0) return commands
            return listOf(commands[index]) + commands.filterIndexed { candidate, _ -> candidate != index }
        }

        private fun digest(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** Local history of validated routes across connections. Stores no public IPs of this device or client credentials. */
internal class LearnedRoutes(
    private val group: String,
    private val protocol: AetherProtocol,
    private val transport: AetherTransport,
    private val read: () -> String?,
    private val update: ((String?) -> String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        val group: String,
        val route: String,
        val verifiedAt: Long,
        val latencyMs: Long,
        val failures: Int,
        val sni: String? = null,
    )

    fun candidates(): List<AetherScanResult> {
        val time = now()
        return entries(read(), time).asSequence()
            .filter { it.group == group }
            .sortedWith(ranking(time))
            .mapNotNull { entry -> AetherScanner.decode(entry.route)?.copy(masqueSni = entry.sni) }
            .take(MAX_ROUTES_PER_GROUP)
            .toList()
    }

    fun recordSuccess(candidate: AetherScanResult, readyMs: Long) {
        if (readyMs <= 0) return
        val route = routeOf(candidate) ?: return
        val sni = candidate.masqueSni?.takeIf { protocol.overMasque && AetherFmt.isMasqueSni(it) }
        val time = now()
        update { previous ->
            val entries = entries(previous, time)
            val old = entries.find { it.group == group && it.route == route && it.sni == sni }
            val latency = readyMs.coerceAtMost(MAX_LATENCY_MS)
            val mean = if (old == null) latency else (old.latencyMs + 2 * latency) / 3
            write(entries.filterNot { it.group == group && it.route == route && it.sni == sni } +
                Entry(group, route, time, mean, 0, sni), time)
        }
    }

    fun recordFailure(candidate: AetherScanResult) {
        val route = routeOf(candidate) ?: return
        val sni = candidate.masqueSni?.takeIf(AetherFmt::isMasqueSni)
        val time = now()
        update { previous ->
            val entries = entries(previous, time)
            write(entries.map {
                if (it.group == group && it.route == route && it.sni == sni) {
                    it.copy(failures = (it.failures + 1).coerceAtMost(MAX_FAILURES))
                }
                else it
            }, time)
        }
    }

    private fun routeOf(candidate: AetherScanResult): String? {
        val outer = AetherEndpoint.of(candidate.endpoint.host, candidate.endpoint.port.toString()) ?: return null
        val inner = candidate.innerHop?.let { AetherEndpoint.of(it.host, it.port.toString()) ?: return null }
        if (!AetherRouteHistory.matchesRoute(protocol, transport, outer, inner, candidate.transport)) return null
        return AetherScanner.encode(AetherScanResult(outer, inner, transport = transport.takeIf { protocol.overMasque }))
    }

    private fun ranking(time: Long): Comparator<Entry> = compareBy<Entry> {
        val ageHours = (time - it.verifiedAt) / 3_600_000L
        it.latencyMs + ageHours * 10 + it.failures * 1_000L
    }.thenByDescending { it.verifiedAt }

    private fun entries(value: String?, time: Long): List<Entry> = value.orEmpty().lineSequence().mapNotNull { row ->
        val parts = row.split('\t', limit = 6)
        if (parts.size !in 5..6) return@mapNotNull null
        val timestamp = parts[1].toLongOrNull()?.takeIf { time - it in 0..MAX_AGE_MS } ?: return@mapNotNull null
        val latency = parts[2].toLongOrNull()?.takeIf { it in 1..MAX_LATENCY_MS } ?: return@mapNotNull null
        val failures = parts[3].toIntOrNull()?.takeIf { it in 0..MAX_FAILURES } ?: return@mapNotNull null
        Entry(parts[0], parts[4], timestamp, latency, failures, parts.getOrNull(5)?.takeIf(AetherFmt::isMasqueSni))
    }.toList()

    private fun write(entries: List<Entry>, time: Long): String = entries.groupBy(Entry::group).values
        .sortedByDescending { group -> group.maxOf(Entry::verifiedAt) }
        .take(MAX_GROUPS)
        .flatMap { it.sortedWith(ranking(time)).take(MAX_ROUTES_PER_GROUP) }
        .joinToString("\n") {
            "${it.group}\t${it.verifiedAt}\t${it.latencyMs}\t${it.failures}\t${it.route}" +
                (it.sni?.let { name -> "\t$name" } ?: "")
        }

    private companion object {
        const val MAX_GROUPS = 32
        const val MAX_ROUTES_PER_GROUP = 5
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1_000
        const val MAX_LATENCY_MS = 30_000L
        const val MAX_FAILURES = 8
    }
}
