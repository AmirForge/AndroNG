package com.v2ray.ang.core

import com.google.gson.Gson
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.handler.MmkvManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.TimeUnit

internal data class AetherSpeedSettings(
    val downloadKb: Long = 250,
    val uploadKb: Long = 0,
    val timeoutSeconds: Long = 5,
    val maxPingMs: Long = 0,
    val firstByteTimeoutSeconds: Long = 4,
    val cycleTimeoutSeconds: Long = 120,
    val initialScan: AetherScanMode = AetherScanMode.IRONCLAD,
    val secondaryScan: AetherScanMode = AetherScanMode.TURBO,
    val connectTimeoutSeconds: Long = 5,
    val lab: Lab = Lab(),
    val ranking: String = "download",
    val keepOnTie: Boolean = true,
    val emergencyPingMs: Long? = null,
    val calibrationMode: AetherCalibrationMode? = null,
    val downloadConnections: Int? = null,
    val latencyOnly: Boolean = false,
    val firstValidPing: Boolean = false,
) {
    data class Lab(
        val source: String = "default",
        val download: String = "",
        val upload: String = "",
        val ping: String = "",
        val mask: String = "",
        val queue: String = "serial",
        val historyCount: Int = 2,
        val refillCount: Int = 2,
    )

    val timeoutMs: Long get() = TimeUnit.SECONDS.toMillis(timeoutSeconds)
    val firstByteTimeoutMs: Long get() = TimeUnit.SECONDS.toMillis(firstByteTimeoutSeconds)
    val cycleTimeoutMs: Long get() = TimeUnit.SECONDS.toMillis(cycleTimeoutSeconds)
    val connectTimeoutMs: Long get() = TimeUnit.SECONDS.toMillis(connectTimeoutSeconds)
    val downloadBytes: Long get() = downloadKb.toBytes()
    val uploadBytes: Long get() = uploadKb.toBytes()

    private fun Long.toBytes(): Long = if (this > Long.MAX_VALUE / 1_000) Long.MAX_VALUE else this * 1_000

    fun withValue(field: Field, input: String): AetherSpeedSettings? {
        val valueText = input.trim()
        when (field) {
            Field.SOURCE -> return copy(lab = lab.copy(source = valueText.takeIf { it in sources } ?: return null))
            Field.QUEUE -> return copy(lab = lab.copy(queue = valueText.takeIf { it in queues } ?: return null))
            Field.RESET_LAB -> return copy(lab = Lab())
            Field.MASK -> return copy(lab = lab.copy(mask = valueText.takeIf(AetherExit::takesFinalMask) ?: return null))
            Field.DOWNLOAD_URL, Field.UPLOAD_URL, Field.PING_URL -> {
                if (valueText.isNotEmpty()) {
                    val url = valueText.replace("{bytes}", "500000").toHttpUrlOrNull() ?: return null
                    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
                }
                return copy(lab = when (field) {
                    Field.DOWNLOAD_URL -> lab.copy(download = valueText)
                    Field.UPLOAD_URL -> lab.copy(upload = valueText)
                    else -> lab.copy(ping = valueText)
                })
            }
            else -> Unit
        }
        if (field == Field.INITIAL_SCAN || field == Field.SECONDARY_SCAN) {
            val mode = scanModes.firstOrNull { it.type == input } ?: return null
            return if (field == Field.INITIAL_SCAN) copy(initialScan = mode) else copy(secondaryScan = mode)
        }
        val minimum = field.minimum ?: return null
        val value = input.trim().map { it.digitToIntOrNull()?.digitToChar() ?: it }
            .joinToString("").toLongOrNull()?.takeIf { it >= minimum } ?: return null
        return when (field) {
            Field.DOWNLOAD -> copy(downloadKb = value)
            Field.UPLOAD -> copy(uploadKb = value)
            Field.TIMEOUT -> copy(timeoutSeconds = value)
            Field.PING -> copy(maxPingMs = value)
            Field.FIRST_BYTE -> copy(firstByteTimeoutSeconds = value)
            Field.CYCLE -> copy(cycleTimeoutSeconds = value)
            Field.CONNECT -> copy(connectTimeoutSeconds = value)
            Field.HISTORY_COUNT -> copy(lab = lab.copy(historyCount = value.takeIf { it <= 5 }?.toInt() ?: return null))
            Field.REFILL_COUNT -> copy(lab = lab.copy(refillCount = value.takeIf { it <= 10 }?.toInt() ?: return null))
            else -> null
        }
    }

    enum class Field(val minimum: Long? = null) {
        DOWNLOAD(1), UPLOAD(0), TIMEOUT(1),
        PING(0), FIRST_BYTE(0), CYCLE(1), INITIAL_SCAN, SECONDARY_SCAN, CONNECT(1),
        SOURCE, DOWNLOAD_URL, UPLOAD_URL, PING_URL, MASK, QUEUE, HISTORY_COUNT(0), REFILL_COUNT(1), RESET_LAB
    }

    fun accepts(sample: AetherSpeedSample): Boolean =
        sample.pingMs?.let { it > 0 && (latencyOnly || maxPingMs == 0L || it <= maxPingMs) } == true &&
            sample.connectionMs?.let { it > 0 } == true && hasThroughput(sample)

    fun acceptsEmergency(sample: AetherSpeedSample): Boolean =
        (emergencyPingMs ?: if (maxPingMs == 250L) 300 else 0).let { ceiling ->
            ceiling > 0 && copy(maxPingMs = ceiling).accepts(sample) && !accepts(sample)
        }

    fun acceptsCardRefresh(
        sample: AetherSpeedSample, activeDownloadMbps: Double? = null, activePingMs: Long? = null,
    ): Boolean =
        accepts(sample) && if (latencyOnly) {
            activePingMs == null || requireNotNull(sample.pingMs) < activePingMs
        } else {
            sample.connectionMs?.let { it <= connectTimeoutMs } == true &&
                sample.downloadedBytes == downloadBytes && sample.downloadMbps?.let {
                    activeDownloadMbps == null || it > activeDownloadMbps
                } == true
        }

    fun forRouteHealth(firstValidPing: Boolean = false): AetherSpeedSettings = copy(
        latencyOnly = true,
        firstValidPing = firstValidPing,
        maxPingMs = 0,
        emergencyPingMs = null,
        downloadKb = 0,
        uploadKb = 0,
        firstByteTimeoutSeconds = 0,
        connectTimeoutSeconds = 2,
        timeoutSeconds = 4,
        lab = lab.copy(source = "default", download = "", upload = "", ping = "", mask = ""),
    )

    fun forQuickScan(cycleLimitSeconds: Long): AetherSpeedSettings = copy(
        downloadKb = minOf(downloadKb, 64),
        uploadKb = 0,
        timeoutSeconds = minOf(timeoutSeconds, 3),
        cycleTimeoutSeconds = minOf(cycleTimeoutSeconds, cycleLimitSeconds),
        connectTimeoutSeconds = minOf(connectTimeoutSeconds, 2),
        initialScan = AetherScanMode.TURBO,
        secondaryScan = AetherScanMode.TURBO,
    )

    fun forSuperTurbo(): AetherSpeedSettings = forQuickScan(radarTimeoutSeconds(verified = false))

    fun forVerifiedRadar(): AetherSpeedSettings = forRouteHealth(firstValidPing = true).copy(
        cycleTimeoutSeconds = radarTimeoutSeconds(verified = true),
        initialScan = AetherScanMode.IRONCLAD,
        secondaryScan = AetherScanMode.IRONCLAD,
    )

    fun hasThroughput(sample: AetherSpeedSample): Boolean =
        latencyOnly || sample.downloadMbps?.let { it.isFinite() && it > 0 } == true &&
            (uploadKb == 0L || sample.uploadMbps?.let { it.isFinite() && it > 0 } == true)

    fun <T> rank(candidates: List<T>, sampleOf: (T) -> AetherSpeedSample): List<Pair<T, Int>> =
        rankPool(candidates.filter { accepts(sampleOf(it)) }, sampleOf) +
            rankPool(candidates.filter { acceptsEmergency(sampleOf(it)) }, sampleOf)

    private fun <T> rankPool(candidates: List<T>, sampleOf: (T) -> AetherSpeedSample): List<Pair<T, Int>> {
        if (latencyOnly || ranking == "latency" || ranking == "connection") {
            val metric: (T) -> Long = {
                val sample = sampleOf(it)
                requireNotNull(if (latencyOnly || ranking == "latency") sample.pingMs else sample.connectionMs)
            }
            val scores = candidates.map(metric).distinct().sortedDescending().withIndex().associate { it.value to it.index }
            return candidates.map { it to (scores.getValue(metric(it)) + sampleOf(it).instagramPoints) }
                .sortedWith(compareByDescending<Pair<T, Int>> { it.second }
                    .thenBy { metric(it.first) }.thenByDescending { sampleOf(it.first).downloadMbps })
        }
        val fastest = candidates.minOfOrNull { requireNotNull(sampleOf(it).connectionMs) } ?: return emptyList()
        val downloadRanks = candidates.map { requireNotNull(sampleOf(it).downloadMbps) }
            .distinct().sorted().withIndex().associate { it.value to it.index }
        return candidates.map { candidate ->
            val sample = sampleOf(candidate)
            // Download tiers keep their existing weight. The debug media check adds a point.
            val downloadPoints = 3 * downloadRanks.getValue(requireNotNull(sample.downloadMbps))
            val connectionPoints = if (requireNotNull(sample.connectionMs) - fastest <= 250) 1 else 0
            val uploadPoints = if (uploadKb > 0 && (sample.uploadMbps ?: 0.0) >= 2.0) 1 else 0
            candidate to (connectionPoints + downloadPoints + uploadPoints + sample.instagramPoints)
        }.sortedWith(compareByDescending<Pair<T, Int>> { it.second }
            .thenBy { sampleOf(it.first).connectionMs }
            .thenByDescending { sampleOf(it.first).uploadMbps })
    }

    fun hasCompleteMeasurement(sample: AetherSpeedSample): Boolean =
        sample.connectionMs != null && sample.pingMs != null && hasThroughput(sample)

    fun <T> selectReplacement(
        current: AetherSpeedSample, candidates: List<T>,
        report: (String, List<Pair<Int, Int>>) -> Unit = { _, _ -> },
        sampleOf: (T) -> AetherSpeedSample,
    ): T? {
        val samples = listOf(current) + candidates.map(sampleOf)
        if (!hasCompleteMeasurement(current)) {
            val ranked = rank(candidates.indices.map { it + 1 }) { samples[it] }
            val best = ranked.firstOrNull { (index, _) -> accepts(samples[index]) }
            report(if (best == null) "baseline_incomplete_keep_active" else "baseline_incomplete_try_verified_candidate", ranked)
            return best?.let { (index, _) -> candidates[index - 1] }
        }
        val order = samples.indices.filter { it == 0 || !current.rejectInstagramRegression(samples[it]) }
            .let { if (keepOnTie) it else it.drop(1) + 0 }
        val ranked = rank(order) { samples[it] }
        val best = ranked.firstOrNull()?.first ?: run {
            report("no_eligible_sample", ranked)
            return null
        }
        val activeEligible = accepts(current) || acceptsEmergency(current)
        val improved = if (latencyOnly) requireNotNull(samples[best].pingMs) < requireNotNull(current.pingMs)
            else requireNotNull(samples[best].downloadMbps) > requireNotNull(current.downloadMbps)
        val reason = when {
            candidates.isEmpty() -> "no_eligible_candidate"
            best == 0 -> "active_ranked_first"
            !activeEligible -> "active_outside_ping_limit"
            !improved -> if (latencyOnly) "active_kept_without_latency_improvement" else "active_kept_without_download_improvement"
            accepts(samples[best]) && !accepts(current) -> "candidate_passed_normal_ping_limit"
            else -> if (latencyOnly) "candidate_lower_latency" else "candidate_faster_download"
        }
        report(reason, ranked)
        if (best == 0 || ((latencyOnly || ranking == "download") && keepOnTie && activeEligible && !improved)) return null
        return candidates[best - 1]
    }

    fun <T> scheduledAlternative(
        current: AetherSpeedSample, candidates: List<T>,
        report: (String, List<Pair<Int, Int>>) -> Unit,
        sampleOf: (T) -> AetherSpeedSample,
    ): Pair<T, Boolean>? {
        val samples = listOf(current) + candidates.map(sampleOf)
        val ranked = rankPool(samples.indices.filter {
            accepts(samples[it]) && (it == 0 || !current.rejectInstagramRegression(samples[it]))
        }) { samples[it] }
        val alternative = ranked.firstOrNull { it.first != 0 }
        if (alternative == null) {
            report("no_verified_alternative", ranked)
            return null
        }
        val activePoints = ranked.firstOrNull { it.first == 0 }?.second
        val onlyIfActiveDown = activePoints == null || activePoints >= alternative.second
        val reason = when {
            activePoints == null -> "active_unscored_check_live_traffic"
            activePoints == alternative.second -> "candidate_ties_active_check_live_traffic"
            onlyIfActiveDown -> "active_higher_score_check_live_traffic"
            else -> "candidate_higher_score"
        }
        report(reason, ranked)
        return candidates[alternative.first - 1] to onlyIfActiveDown
    }

    internal fun encode(): String =
        listOf(downloadKb, uploadKb, timeoutSeconds, "", maxPingMs, firstByteTimeoutSeconds,
            cycleTimeoutSeconds, initialScan.type, secondaryScan.type, connectTimeoutSeconds, Gson().toJson(lab)).joinToString(":")

    fun write(): Boolean = MmkvManager.encodeSettings(KEY, encode())

    companion object {
        private const val KEY = "aether_endpoint_speed_test"
        fun radarTimeoutSeconds(verified: Boolean): Long = if (verified) 60L else 15L

        fun radarTimeoutMs(mode: AetherScanMode?): Long? = when (mode) {
            AetherScanMode.TURBO -> TimeUnit.SECONDS.toMillis(radarTimeoutSeconds(verified = false))
            AetherScanMode.IRONCLAD -> TimeUnit.SECONDS.toMillis(radarTimeoutSeconds(verified = true))
            else -> null
        }
        val sources = listOf("default", "worker_https", "worker_http", "cloudflare")
        val queues = listOf("serial", "history", "prefetch")
        val scanModes = listOf(AetherScanMode.IRONCLAD, AetherScanMode.TURBO)

        val quickScanDefaults = AetherSpeedSettings()
        val superTurbo = quickScanDefaults.forSuperTurbo()

        fun read(): AetherSpeedSettings = decode(MmkvManager.decodeSettingsString(KEY))

        internal fun decode(value: String?): AetherSpeedSettings {
            val columns = value.orEmpty().split(':', limit = 11)
            // Skip the reserved column used by older releases for minimum improvement.
            val original = columns.take(10).filterIndexed { index, _ -> index != 3 }
                .zip(Field.entries).fold(AetherSpeedSettings()) { settings, (input, field) ->
                    settings.withValue(field, input) ?: settings
                }
            if (!BuildConfig.DEBUG) return original
            val lab = columns.getOrNull(10)?.let { runCatching { Gson().fromJson(it, Lab::class.java) }.getOrNull() }
            return if (lab == null) original else original.copy(lab = lab)
        }
    }
}

internal enum class AetherCalibrationMode {
    FASTEST, SOCIAL;

    fun accepts(sample: AetherSpeedSample): Boolean =
        sample.connectionMs?.let { it > 0 } == true && (this == FASTEST || sample.socialPassed == true)

    fun rank(results: List<AetherSpeedResult>): List<AetherSpeedResult> =
        results.filter { accepts(it.sample) }.sortedBy { it.sample.connectionMs }
}

internal data class AetherSpeedSample(
    val pingMs: Long? = null,
    val downloadMbps: Double? = null,
    val uploadMbps: Double? = null,
    val tunnelUnavailable: Boolean = false,
    val downloadHttpError: Int? = null,
    val connectionMs: Long? = null,
    val downloadStatus: String? = null,
    val downloadedBytes: Long? = null,
    val uploadStatus: String? = null,
    val uploadHttpError: Int? = null,
    val uploadedBytes: Long? = null,
    val instagramPassed: Boolean? = null,
    val socialPassed: Boolean? = null,
) {
    val instagramPoints: Int get() = if (instagramPassed == true) 1 else 0

    fun rejectInstagramRegression(candidate: AetherSpeedSample): Boolean =
        instagramPassed == true && candidate.instagramPassed == false
}

internal data class AetherSpeedResult(
    val route: AetherScanResult,
    val sample: AetherSpeedSample,
    val points: Int? = null,
    val scanFallback: Boolean = false,
)
