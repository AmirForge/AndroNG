package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.AetherRange
import com.v2ray.ang.dto.ByName
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherFingerprint
import com.v2ray.ang.enums.AetherObfuscation
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import org.json.JSONObject

data class ManagedRouteRefreshSchedule(val intervalMinutes: Int?, val enabled: Boolean?, val receivedAt: Long) {
    fun applyTo(local: AetherRouteRefresh): AetherRouteRefresh =
        local.copy(
            intervalMinutes = intervalMinutes ?: local.intervalMinutes,
            anchorMs = if (enabled ?: local.enabled) local.anchorMs.takeIf { it > 0 } ?: receivedAt else 0,
        )
}

internal data class ManagedConnectionPolicy(
    val revision: String,
    val settings: Map<String, String>,
    val testId: Long,
    val settledTestId: Long,
    val receivedAt: Long,
    val result: String,
    val masqueSniRevision: String? = null,
    val retainedMasqueSni: String? = null,
) {
    val panelMasqueSni: String?
        get() = settings["configMasqueSni"]?.takeIf(AetherFmt::isMasqueSni)
    val panelMasqueSniRevision: String?
        get() = masqueSniRevision ?: revision.takeIf { panelMasqueSni != null }
    val pendingTest: Boolean get() = testId > settledTestId
    val endpointCount: Int? get() = settings["endpointCount"]?.toIntOrNull()?.takeIf { it in 1..50 }

    fun flag(name: String): Boolean? = settings[name]?.toBooleanStrictOrNull()

    fun number(name: String, range: IntRange): Int? =
        settings[name]?.toIntOrNull()?.takeIf { it in range }

    fun endpointCount(prefix: String): Int? =
        number(prefix + "EndpointCount", 1..50) ?: endpointCount

    fun masqueSniCandidates(local: ProfileItem, scheduled: Boolean = false): List<String> {
        if (!usesManagedMasqueSni(local)) return emptyList()
        val list = settings["autoMasqueSniCandidates"].takeIf { scheduled } ?: settings["configMasqueSniCandidates"]
        return parseMasqueSniList(list.orEmpty())
    }

    fun masqueSni(local: ProfileItem): String? {
        if (!usesManagedMasqueSni(local)) return null
        return userMasqueSni(local) ?: winningMasqueSni(local) ?: panelMasqueSni
            ?: retainedMasqueSni
            ?: AppConfig.AETHER_MASQUE_SNI.takeIf { panelMasqueSniRevision != null }
    }

    fun winningMasqueSni(local: ProfileItem): String? =
        local.aetherTestedMasqueSni?.takeIf {
            usesManagedMasqueSni(local) && local.aetherTestedMasqueSniRevision == panelMasqueSniRevision &&
                AetherFmt.isMasqueSni(it) &&
                (local.aetherSharedMasqueSni || it in verifiedMasqueSniCandidates(local))
        }

    fun userMasqueSni(local: ProfileItem): String? =
        userMasqueSniAt(local, panelMasqueSniRevision)

    fun automaticMasqueSniCandidates(local: ProfileItem, scheduled: Boolean = false): List<String> =
        if (userMasqueSni(local) == null) masqueSniCandidates(local, scheduled) else emptyList()

    fun verifiedMasqueSniCandidates(local: ProfileItem): List<String> =
        (masqueSniCandidates(local, scheduled = true) + masqueSniCandidates(local)).distinct()

    fun registration(local: AetherKeysSettings): AetherKeysSettings {
        val updated = local.copy(
            enrollAddress = settings["configEnrollAddress"] ?: local.enrollAddress,
            apiSni = settings["configEnrollSni"] ?: local.apiSni,
            apiHost = settings["configEnrollHost"] ?: local.apiHost,
            fragment = flag("configEnrollFragment") ?: local.fragment,
            fragmentSize = settings["configEnrollFragmentSize"] ?: local.fragmentSize,
            fragmentDelay = settings["configEnrollFragmentDelay"] ?: local.fragmentDelay,
        )
        return updated.takeIf { AetherKeys.problem(it) == null } ?: local
    }

    fun tlsArguments(arguments: List<String>, field: String): List<String> {
        val extra = settings[field]?.trim()?.split(Regex("\\s+")).orEmpty()
        if (extra.isEmpty() || extra.any { it !in managedTlsSwitches }) return arguments
        return arguments + extra.distinct().filterNot { it in arguments }
    }

    internal fun withPreviousMasqueSni(previous: ManagedConnectionPolicy): ManagedConnectionPolicy =
        copy(
            masqueSniRevision = if (panelMasqueSni == previous.panelMasqueSni) previous.panelMasqueSniRevision else revision,
            retainedMasqueSni = if (panelMasqueSni == null) previous.panelMasqueSni ?: previous.retainedMasqueSni else null,
        )

    fun profile(local: ProfileItem): ProfileItem {
        if (local.configType != EConfigType.AETHER || !local.aetherCommand.isNullOrBlank()) return local
        val protocol = AetherProtocol.fromString(local.aetherProtocol)
        val outer = settings["configOuterEndpoint"]?.let(AetherEndpoint::parse)
        val inner = settings["configInnerEndpoint"]?.let(AetherEndpoint::parse)?.takeIf { protocol.twoHops }
        val managedOutrole = settings["configOutrole"]?.trim()?.takeIf { name ->
            CoreConfigContextBuilder.outroleOf(name, SettingsManager::findProfileEntryViaRemarks) { it.profile }.first != null
        }
        return local.copy(
            server = outer?.host?.takeUnless { protocol.twoHops } ?: local.server,
            serverPort = outer?.port?.toString()?.takeUnless { protocol.twoHops } ?: local.serverPort,
            aetherEndpoints = local.aetherEndpoints.takeIf { outer == null && inner == null },
            aetherOutrole = managedOutrole ?: local.aetherOutrole,
            aetherEmbeddedOutrole = local.aetherEmbeddedOutrole.takeIf { managedOutrole == null },
            aetherTransport = settings["configTransport"] ?: local.aetherTransport,
            aetherIpVersion = settings["configIpVersion"]?.let { if (it == "dual") "both" else it } ?: local.aetherIpVersion,
            aetherScanNetwork = settings["configScanNetwork"]?.let { if (it == "auto") "tcp+udp" else it } ?: local.aetherScanNetwork,
            aetherScanMode = settings["configScanMode"] ?: local.aetherScanMode,
            aetherEndpointCount = number("configEndpointCount", 1..50) ?: local.aetherEndpointCount,
            aetherMasqueSni = masqueSni(local) ?: local.aetherMasqueSni,
            aetherDns = settings["configDns"] ?: local.aetherDns,
            aetherExitLoc = settings["configExitLocation"] ?: local.aetherExitLoc,
            aetherExitNode = settings["configExitNode"]?.takeIf { AetherExit.nodeProfile(it) is ByName.One } ?: local.aetherExitNode,
            aetherFingerprint = settings["configFingerprint"]?.takeIf { value -> AetherFingerprint.entries.any { it.type == value } } ?: local.aetherFingerprint,
            aetherObfuscation = settings["configObfuscation"]?.takeIf { value -> AetherObfuscation.entries.any { it.type == value } } ?: local.aetherObfuscation,
            aetherFragment = flag("configFragment") ?: local.aetherFragment,
            aetherFragmentSize = AetherRange.parse(settings["configFragmentSize"].orEmpty(), AetherRange.FRAGMENT_SIZE)?.toString() ?: local.aetherFragmentSize,
            aetherFragmentDelay = AetherRange.parse(settings["configFragmentDelay"].orEmpty(), AetherRange.FRAGMENT_DELAY)?.toString() ?: local.aetherFragmentDelay,
            aetherEch = flag("configEch") ?: local.aetherEch,
            aetherEchDns = settings["configEchDns"]?.takeIf(AetherFmt::isEchDns) ?: local.aetherEchDns,
            aetherEchDomain = settings["configEchDomain"]?.takeIf(AetherFmt::isEchDomain) ?: local.aetherEchDomain,
            finalMask = settings["configFinalMask"]?.takeIf(AetherExit::takesFinalMask) ?: local.finalMask,
            dialMode = settings["configDialMode"] ?: local.dialMode,
            tcpUserTimeout = number("configTcpUserTimeout", 0..600000) ?: local.tcpUserTimeout,
            aetherWiwOuter = outer?.toString()?.takeIf { protocol.twoHops } ?: local.aetherWiwOuter,
            aetherWiwInner = inner?.toString() ?: local.aetherWiwInner,
        )
    }

    fun speed(local: AetherSpeedSettings, prefix: String = ""): AetherSpeedSettings =
        speedFields.entries.fold(local.copy(
            ranking = settings["ranking"]?.takeIf { it in setOf("download", "latency", "connection") } ?: local.ranking,
            keepOnTie = flag("refreshKeepOnTie") ?: local.keepOnTie,
            emergencyPingMs = if (flag("refreshAllowEmergency") == false) 0 else
                number("emergencyPingMs", 0..86400)?.toLong()
                    ?: 300L.takeIf { flag("refreshAllowEmergency") == true }
                    ?: local.emergencyPingMs,
        )) { value, (field, name) ->
            val key = if (prefix.isEmpty()) name else prefix + name.replaceFirstChar { it.uppercaseChar() }
            settings[key]?.let { value.withValue(field, it) } ?: value
        }

    fun managedRouteRefreshSchedule(): ManagedRouteRefreshSchedule? {
        val enabled = flag("autoRefresh")
        val minutes = settings["intervalMinutes"]?.toIntOrNull()?.takeIf {
            it in AetherRouteRefresh.MIN_MINUTES..AetherRouteRefresh.MAX_MINUTES && it % 15 == 0
        }
        return if (minutes == null && enabled == null) null else ManagedRouteRefreshSchedule(minutes, enabled, receivedAt)
    }

    fun schedule(local: AetherRouteRefresh): AetherRouteRefresh =
        managedRouteRefreshSchedule()?.applyTo(local) ?: local

    fun acknowledge(): JSONObject? = if (revision == "0.0") null else JSONObject()
        .put("revision", revision).put("testId", testId).put("result", result)

    fun applied(): ManagedConnectionPolicy = if (result == "received") copy(result = "applied") else this

    fun finished(outcome: String): ManagedConnectionPolicy = copy(result = outcome, settledTestId = testId)

    fun save(group: String): Boolean = MmkvManager.encodeSettings(
        key(group), JSONObject().put("revision", revision).put("settings", JSONObject(settings))
            .put("testId", testId).put("settledTestId", settledTestId).put("receivedAt", receivedAt)
            .put("result", result).put("masqueSniRevision", panelMasqueSniRevision)
            .put("retainedMasqueSni", retainedMasqueSni).toString(),
    )

    companion object {
        fun parseMasqueSniList(value: String): List<String> =
            value.split(',', ' ', '\n', '\r', '\t')
                .map { it.trim().removeSuffix(".").lowercase() }
                .filter { '.' in it && AetherFmt.isMasqueSni(it) }.distinct()

        private val managedTlsSwitches = setOf(
            "--fragment", "--enable-ech-grease", "--disable-session-ticket", "--disable-extension-permutation",
            "--disable-ocsp-stapling", "--disable-sct",
        )

        fun selectedPolicy(): ManagedConnectionPolicy? =
            runCatching { read(MmkvManager.getSelectServer()?.let(MmkvManager::decodeServerConfig)?.subscriptionId) }.getOrNull()
        private val speedFields = mapOf(
            AetherSpeedSettings.Field.DOWNLOAD to "downloadKb",
            AetherSpeedSettings.Field.UPLOAD to "uploadKb",
            AetherSpeedSettings.Field.PING to "maxPingMs",
            AetherSpeedSettings.Field.CONNECT to "connectTimeoutSeconds",
            AetherSpeedSettings.Field.TIMEOUT to "timeoutSeconds",
            AetherSpeedSettings.Field.FIRST_BYTE to "firstByteTimeoutSeconds",
            AetherSpeedSettings.Field.CYCLE to "cycleTimeoutSeconds",
            AetherSpeedSettings.Field.INITIAL_SCAN to "initialScan",
            AetherSpeedSettings.Field.SECONDARY_SCAN to "secondaryScan",
            AetherSpeedSettings.Field.MASK to "testFinalMask",
            AetherSpeedSettings.Field.QUEUE to "queue",
            AetherSpeedSettings.Field.HISTORY_COUNT to "historyCount",
            AetherSpeedSettings.Field.REFILL_COUNT to "refillCount",
        )
        private val keys = speedFields.values.toSet() + setOf("autoRefresh", "intervalMinutes", "endpointCount") +
            listOf("auto", "lightning", "card", "notification").flatMap { prefix ->
                (speedFields.values + "endpointCount").map { prefix + it.replaceFirstChar { initial -> initial.uppercaseChar() } }
            } + setOf(
                "autoIpv6Only", "autoCompareActive", "autoPrepareAheadSeconds", "autoReserveSeconds", "autoCleanupSeconds",
                "autoInstagramReelUrl", "autoMasqueSniCandidates",
                "lightningEnabled", "lightningRenewKeys", "cardEnabled", "notificationEnabled",
                "ranking", "refreshKeepOnTie", "refreshAllowEmergency", "emergencyPingMs", "refreshValidationSeconds",
                "refreshBaselineRetries", "refreshConfirmDownloadKb",
            ) + listOf("ironclad", "turbo").flatMap { prefix ->
                listOf("Enabled", "BudgetSeconds", "CandidateLimit", "Network", "RetryCount").map { prefix + it }
            }

        private fun allows(key: String) = key in keys || key.startsWith("config")

        private fun key(group: String) = "managed_connection_policy_v1:$group"

        private fun usesManagedMasqueSni(local: ProfileItem): Boolean =
            local.configType == EConfigType.AETHER && local.aetherCommand.isNullOrBlank() &&
                AetherProtocol.fromString(local.aetherProtocol).overMasque

        fun userMasqueSniAt(local: ProfileItem, revision: String?): String? =
            local.aetherUserMasqueSni?.takeIf {
                usesManagedMasqueSni(local) && local.aetherUserMasqueSniRevision == revision && AetherFmt.isMasqueSni(it)
            }

        fun effectiveProfile(profile: ProfileItem): ProfileItem {
            if (profile.configType != EConfigType.AETHER) return profile
            return read(profile.subscriptionId)?.profile(profile)
                ?: (userMasqueSniAt(profile, null) ?: unmanagedWinningMasqueSni(profile))
                    ?.let { profile.copy(aetherMasqueSni = it) } ?: profile
        }

        fun unmanagedWinningMasqueSni(profile: ProfileItem): String? =
            profile.aetherTestedMasqueSni?.takeIf {
                usesManagedMasqueSni(profile) && profile.aetherSharedMasqueSni &&
                    profile.aetherTestedMasqueSniRevision == null && AetherFmt.isMasqueSni(it)
            }

        fun read(group: String?): ManagedConnectionPolicy? = runCatching {
            val raw = MmkvManager.decodeSettingsString(key(group.orEmpty())) ?: return null
            val data = JSONObject(raw)
            decode(data, data.optLong("settledTestId"), data.optLong("receivedAt"), data.optString("result"))
                ?.copy(
                    masqueSniRevision = data.optString("masqueSniRevision").takeIf { it.isNotBlank() },
                    retainedMasqueSni = data.optString("retainedMasqueSni").takeIf(AetherFmt::isMasqueSni),
                )
        }.getOrNull()

        fun receive(data: JSONObject, previous: ManagedConnectionPolicy?, now: Long): ManagedConnectionPolicy? {
            val decoded = decode(data, previous?.settledTestId ?: 0, now, "received") ?: return null
            if (previous == null) return decoded
            val incoming = decoded.revision.split('.').map { it.toLongOrNull() ?: return null }
            val cached = previous.revision.split('.').map { it.toLongOrNull() ?: return decoded }
            if (incoming.indices.any { incoming[it] < cached[it] }) return previous
            val received = if (decoded.revision == previous.revision) previous.copy(settings = decoded.settings, testId = decoded.testId)
                else decoded
            return received.withPreviousMasqueSni(previous)
        }

        private fun decode(data: JSONObject, settled: Long, receivedAt: Long, result: String): ManagedConnectionPolicy? {
            val revision = data.optString("revision").takeIf { it.matches(Regex("[0-9]{1,19}\\.[0-9]{1,19}")) } ?: return null
            val settings = data.optJSONObject("settings") ?: return null
            val values = settings.keys().asSequence().filter(::allows)
                .mapNotNull { name ->
                    when (val value = settings.opt(name)) {
                        is String, is Boolean, is Number -> name to value.toString()
                        else -> null
                    }
                }.toMap()
            return ManagedConnectionPolicy(revision, values, data.optLong("testId"), settled, receivedAt, result)
        }
    }
}
