package com.v2ray.ang.core

import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.provider.Settings
import com.google.gson.Gson
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.AetherRouteRefresh.Companion.matchesEndpointFamily
import com.v2ray.ang.core.AetherRouteRefresh.Companion.endpointScanFamily
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.ControlPanelRepository
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Shares a short-lived network identification between the app and daemon processes. */
internal object AetherNetworkMemory {
    private const val KEY = "aether_direct_network_identity_v1"
    private const val SNI_DIRECTORY = "aether_endpoint_sni_directory_v1"
    private const val MAX_AGE_MS = 60 * 60 * 1_000L
    internal const val CALIBRATION_LIMIT = 5
    internal const val REPORTING_KEY = "debug_share_endpoint_reports"

    fun endpointReportingEnabled(): Boolean = MmkvManager.decodeSettingsBool(REPORTING_KEY, !BuildConfig.DEBUG)

    data class CalibratedRoute(val route: String, val sni: String, val connectionMs: Long)

    fun calibration(asn: Long): List<CalibratedRoute> {
        val saved = MmkvManager.decodeSettingsString(calibrationKey(asn)) ?: return emptyList()
        return runCatching { Gson().fromJson(saved, Array<CalibratedRoute>::class.java).toList() }
            .getOrDefault(emptyList())
    }

    fun saveCalibration(asn: Long, routes: List<CalibratedRoute>): Boolean {
        val candidates = calibrationCandidates(routes)
        if (candidates.isEmpty()) return false
        return MmkvManager.encodeSettings(calibrationKey(asn), Gson().toJson(candidates))
    }

    internal fun calibrationCandidates(routes: List<CalibratedRoute>): List<CalibratedRoute> = routes
        .filter { it.connectionMs > 0 && AetherScanner.decode(it.route) != null && AetherFmt.isMasqueSni(it.sni) }
        .sortedBy { it.connectionMs }
        .distinctBy { it.route to it.sni }
        .take(CALIBRATION_LIMIT)

    private fun calibrationKey(asn: Long) = "aether_debug_calibration_v1_$asn"

    private fun panelKey(asn: Long) = "aether_debug_panel_routes_v1_$asn"

    fun cachePanelRoutes(asn: Long, routes: JSONArray) {
        MmkvManager.encodeSettings(panelKey(asn), routes.toString())
    }

    fun cacheSniDirectory(networks: JSONArray, globalSnis: JSONArray?): Boolean {
        val entries = JSONArray(networks.toString())
        if (globalSnis != null) entries.put(org.json.JSONObject().put("asn", 0).put("snis", globalSnis))
        return MmkvManager.encodeSettings(SNI_DIRECTORY, entries.toString())
    }

    fun hasSniDirectory(): Boolean = MmkvManager.decodeSettingsString(SNI_DIRECTORY) != null

    fun sniCandidates(asn: Long): List<String> = try {
        val entries = JSONArray(MmkvManager.decodeSettingsString(SNI_DIRECTORY) ?: "[]")
        val names = (0 until entries.length()).firstNotNullOfOrNull { index ->
            entries.optJSONObject(index)?.takeIf { it.optLong("asn") == asn }?.optJSONArray("snis")
        }
        if (names == null) emptyList() else (0 until names.length())
            .mapNotNull { names.optString(it).takeIf(AetherFmt::isMasqueSni) }.distinct()
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    private data class SniDefaults(val name: String?, val candidates: List<String>) {
        fun stamp(): String = JSONArray(listOf(name.orEmpty()) + candidates).toString()
    }

    private fun cachedSniDefaults(asn: Long): SniDefaults {
        val raw = MmkvManager.decodeSettingsString("aether_panel_sni_defaults_v2_$asn")
        if (raw != null) {
            runCatching {
                val json = JSONArray(raw)
                return SniDefaults(json.optString(0).takeIf(AetherFmt::isMasqueSni),
                    (1 until json.length()).mapNotNull { json.optString(it).takeIf(AetherFmt::isMasqueSni) })
            }
        }
        return SniDefaults(
            MmkvManager.decodeSettingsString("aether_panel_sni_v1_$asn")?.takeIf(AetherFmt::isMasqueSni),
            sniCandidates(asn),
        )
    }

    fun cachePanelSniDefaults(asn: Long, name: String?, candidates: JSONArray?) {
        val names = if (candidates == null) emptyList() else (0 until candidates.length())
            .mapNotNull { candidates.optString(it).takeIf(AetherFmt::isMasqueSni) }.distinct()
        val defaults = SniDefaults(name?.takeIf(AetherFmt::isMasqueSni), names)
        MmkvManager.encodeSettings("aether_panel_sni_defaults_v2_$asn", defaults.stamp())
    }

    internal fun currentVerifiedSni(name: String?, savedStamp: String?, currentStamp: String): String? =
        name?.takeIf { savedStamp == currentStamp && AetherFmt.isMasqueSni(it) }

    internal fun selectSni(manual: String?, operator: String?, configured: String?): String? =
        manual ?: operator ?: configured

    fun verifiedSni(asn: Long): String? {
        val raw = MmkvManager.decodeSettingsString("aether_verified_sni_v2_$asn") ?: return null
        return runCatching {
            val value = JSONObject(raw)
            currentVerifiedSni(value.optString("name"), value.optString("defaults"), cachedSniDefaults(asn).stamp())
        }.getOrNull()
    }

    fun saveVerifiedSni(asn: Long, name: String): Boolean =
        AetherFmt.isMasqueSni(name) && MmkvManager.encodeSettings("aether_verified_sni_v2_$asn",
            JSONObject().put("name", name).put("defaults", cachedSniDefaults(asn).stamp()).toString())

    suspend fun syncSniDirectory(context: Context, network: Network) {
        try {
            withTimeoutOrNull(2_000L) { ControlPanelRepository(context, network).refreshEndpointSniDirectory() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            VpnDiagnosticJournal.record("aether_asn_sni_directory outcome=failed error=${error.javaClass.simpleName}")
        }
    }

    internal fun cachedPanelSni(asn: Long): String? = verifiedSni(asn)
        ?: cachedSniDefaults(asn).let { it.name ?: it.candidates.firstOrNull() }

    suspend fun panelSni(context: Context, network: Network, asn: Long): String? {
        try {
            withTimeoutOrNull(1_200L) { ControlPanelRepository(context, network).refreshEndpointDefaults(asn) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG,
                "Aether: ASN defaults refresh failed, asn=$asn type=${error.javaClass.simpleName}")
        }
        return cachedPanelSni(asn)
    }

    fun withPanelSni(arguments: List<String>, sni: String?): List<String> =
        if (sni != null && AetherCoreManager.protocolOf(arguments).overMasque)
            AetherMasqueSniRace.argumentsWithSni(arguments, sni) else arguments

    internal fun panelRoutes(raw: String?): List<CalibratedRoute> = try {
        val entries = JSONArray(raw ?: "[]")
        (0 until minOf(entries.length(), CALIBRATION_LIMIT)).mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            val endpoint = AetherEndpoint.of(entry.optString("endpoint"), entry.optInt("port").toString())
                ?: return@mapNotNull null
            val sni = entry.optString("sni").takeIf(AetherFmt::isMasqueSni) ?: return@mapNotNull null
            CalibratedRoute("h2@$endpoint", sni, 0)
        }
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    fun routeCommands(asn: Long, arguments: List<String>, ipv6Only: Boolean): List<List<String>> =
        routeCommands(
            (if (BuildConfig.DEBUG) calibration(asn) else emptyList()) +
                panelRoutes(MmkvManager.decodeSettingsString(panelKey(asn))),
            arguments,
            ipv6Only,
        )

    internal fun routeCommands(
        entries: List<CalibratedRoute>, arguments: List<String>, ipv6Only: Boolean,
    ): List<List<String>> {
        if (AetherCoreManager.protocolOf(arguments) != AetherProtocol.MASQUE ||
            AetherCoreManager.masqueTransportOf(arguments) != AetherTransport.HTTP2
        ) return emptyList()
        return entries.mapNotNull { entry ->
            val route = AetherScanner.decode(entry.route) ?: return@mapNotNull null
            if (!route.matchesEndpointFamily(endpointScanFamily(ipv6Only, AetherCoreManager.valueAfter(arguments, "--ip"))) ||
                !AetherFmt.isMasqueSni(entry.sni)) return@mapNotNull null
            val pinned = AetherRouteHistory.argumentsWithCandidate(arguments, route) ?: return@mapNotNull null
            AetherCoreManager.withoutOption(pinned, "--masque-sni") + listOf("--masque-sni", entry.sni)
        }.distinct()
    }

    fun cached(context: Context, network: Network): AetherNetworkIdentity? {
        val key = networkKey(context, network) ?: return null
        val fields = MmkvManager.decodeSettingsString(KEY)?.split('\t', limit = 4) ?: return null
        if (fields.size != 4 || fields[0] != key) return null
        val then = fields[1].toLongOrNull() ?: return null
        if (SystemClock.elapsedRealtime() - then !in 0L..MAX_AGE_MS) return null
        val asn = fields[2].toLongOrNull()?.takeIf { it in 1..4_294_967_295L } ?: return null
        return AetherNetworkIdentity(asn, fields[3].ifBlank { null })
    }

    suspend fun identify(context: Context, network: Network): AetherNetworkIdentity? {
        cached(context, network)?.let { return it }
        val identity = AetherNetworkIdentityProvider.identify(network) ?: return null
        val key = networkKey(context, network) ?: return identity
        val operator = identity.isp.orEmpty().filterNot { Character.isISOControl(it) }.take(100)
        MmkvManager.encodeSettings(KEY, "$key\t${SystemClock.elapsedRealtime()}\t${identity.asn}\t$operator")
        return identity
    }

    fun observe(context: Context): Flow<Pair<Network?, AetherNetworkIdentity?>> = channelFlow {
        AetherNetworkIdentityProvider.observe(context).collectLatest { network ->
            if (network == null) {
                send(null to null)
            } else {
                val known = cached(context, network)
                send(network to known)
                if (!hasSniDirectory()) syncSniDirectory(context, network)
                val identity = known ?: identify(context, network)?.also { send(network to it) }
                while (BuildConfig.DEBUG && identity != null) {
                    try {
                        withTimeoutOrNull(5_000L) {
                            ControlPanelRepository(context, network).refreshEndpointDefaults(identity.asn)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG,
                            "Debug endpoint defaults fetch failed: ${error.javaClass.simpleName}")
                    }
                    delay(30_000L)
                }
            }
        }
    }

    private fun networkKey(context: Context, network: Network): String? {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        return "$boot:${network.networkHandle}".takeIf { boot >= 0 }
    }
}
