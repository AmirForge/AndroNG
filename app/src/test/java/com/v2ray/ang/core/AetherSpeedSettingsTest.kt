package com.v2ray.ang.core

import com.v2ray.ang.enums.AetherScanMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherSpeedSettingsTest {
    @Test
    fun `latency only refresh ranks successful routes without transfer samples`() {
        val settings = AetherSpeedSettings(latencyOnly = true, uploadKb = 50)
        val current = AetherSpeedSample(pingMs = 180, connectionMs = 300)
        val better = AetherSpeedSample(pingMs = 90, connectionMs = 200)
        assertTrue(settings.acceptsCardRefresh(better, activePingMs = current.pingMs))
        assertEquals(better, settings.selectReplacement(current, listOf(better)) { it })
        assertNull(settings.selectReplacement(better, listOf(current)) { it })
        assertNull(settings.selectReplacement(current, listOf(AetherSpeedSample())) { it })
    }
    @Test
    fun `a successful Instagram check gives one point at matching speed`() {
        val settings = AetherSpeedSettings(uploadKb = 0, maxPingMs = 0)
        val untested = AetherSpeedSample(pingMs = 100, connectionMs = 700, downloadMbps = 5.0)
        val passed = untested.copy(instagramPassed = true)

        assertEquals(listOf(passed to 2, untested to 1), settings.rank(listOf(untested, passed)) { it })
    }

    @Test
    fun `auto refresh skips a route with confirmed Instagram regression when the current route passes`() {
        val settings = AetherSpeedSettings(uploadKb = 0, maxPingMs = 0)
        val current = AetherSpeedSample(pingMs = 100, connectionMs = 700, downloadMbps = 5.0, instagramPassed = true)
        val failed = current.copy(downloadMbps = 10.0, instagramPassed = false)
        val passed = current.copy(downloadMbps = 7.0)
        val report: (String, List<Pair<Int, Int>>) -> Unit = { _, _ -> }

        assertEquals(passed to false, settings.scheduledAlternative(current, listOf(failed, passed), report) { it })
        assertNull(settings.scheduledAlternative(current, listOf(failed), report) { it })
        assertEquals(failed to false, settings.scheduledAlternative(current.copy(instagramPassed = false), listOf(failed), report) { it })
        assertEquals(failed, settings.selectReplacement(current.copy(instagramPassed = null), listOf(failed)) { it })
    }

    @Test
    fun `header scans share a lightweight speed test with different cycle budgets`() {
        val original = AetherSpeedSettings(uploadKb = 50)
        val speed = original.forSuperTurbo()
        assertEquals(64_000L, speed.downloadBytes)
        assertEquals(0L, speed.uploadBytes)
        assertEquals(2_000L, speed.connectTimeoutMs)
        assertEquals(3_000L, speed.timeoutMs)
        assertEquals(15_000L, speed.cycleTimeoutMs)
        assertEquals(AetherScanMode.TURBO, speed.initialScan)
        assertEquals(AetherScanMode.TURBO, speed.secondaryScan)

        val sample = AetherSpeedSample(pingMs = 700, connectionMs = 1_800, downloadMbps = 1.0, downloadedBytes = 64_000)
        assertTrue(speed.acceptsCardRefresh(sample))
        assertFalse(speed.acceptsCardRefresh(sample.copy(downloadedBytes = 32_000)))
        assertFalse(speed.acceptsCardRefresh(sample.copy(downloadedBytes = 0, downloadMbps = null)))
        val lighter = speed.copy(downloadKb = 32, timeoutSeconds = 2, cycleTimeoutSeconds = 8)
        assertEquals(lighter, lighter.forQuickScan(15))
        assertEquals(60_000L, AetherSpeedSettings.radarTimeoutMs(AetherScanMode.IRONCLAD))
        val verified = speed.forVerifiedRadar()
        assertEquals(60_000L, verified.cycleTimeoutMs)
        assertEquals(AetherScanMode.IRONCLAD, verified.initialScan)
        assertEquals(AetherScanMode.IRONCLAD, verified.secondaryScan)
        assertTrue(verified.latencyOnly)
    }

    @Test
    fun `route health accepts both service responses above the speed test ping cap`() {
        val configured = AetherSpeedSettings(
            maxPingMs = 400, connectTimeoutSeconds = 1, firstByteTimeoutSeconds = 1,
            timeoutSeconds = 1, cycleTimeoutSeconds = 60,
            lab = AetherSpeedSettings.Lab(mask = "speed-test-mask", queue = "prefetch"),
        )
        val sample = AetherSpeedSample(pingMs = 1_970, connectionMs = 3_561)
        val health = configured.forRouteHealth(firstValidPing = true)
        val measured = sample.copy(downloadMbps = 1.0)

        assertFalse(configured.accepts(measured))
        assertTrue(configured.copy(maxPingMs = 0).accepts(measured))
        assertTrue(health.accepts(sample))
        assertTrue(health.acceptsCardRefresh(sample, activePingMs = 2_000))
        assertFalse(health.acceptsCardRefresh(sample, activePingMs = 1_500))
        assertFalse(health.accepts(sample.copy(pingMs = null)))
        assertEquals(4_000L, health.timeoutMs)
        assertEquals(0L, health.firstByteTimeoutMs)
        assertEquals(60_000L, health.cycleTimeoutMs)
        assertEquals("", health.lab.mask)
        assertEquals("prefetch", health.lab.queue)
        assertTrue(health.firstValidPing)
    }

    @Test
    fun `scheduled refresh keeps an equal or higher score while its active route works`() {
        val settings = AetherSpeedSettings(uploadKb = 50, maxPingMs = 250)
        val current = AetherSpeedSample(pingMs = 100, connectionMs = 800, downloadMbps = 5.0, uploadMbps = 1.8)
        val sameScore = current.copy(connectionMs = 700)
        val higherScore = current.copy(uploadMbps = 2.1)
        val lowerScore = current.copy(downloadMbps = 3.0)
        val incomplete = current.copy(downloadMbps = null)
        val report: (String, List<Pair<Int, Int>>) -> Unit = { _, _ -> }

        assertEquals(higherScore to false, settings.scheduledAlternative(current, listOf(sameScore, higherScore), report) { it })
        assertEquals(sameScore to true, settings.scheduledAlternative(current, listOf(sameScore), report) { it })
        assertEquals(lowerScore to true, settings.scheduledAlternative(current, listOf(lowerScore), report) { it })
        assertEquals(lowerScore to true, settings.scheduledAlternative(incomplete, listOf(lowerScore), report) { it })
        assertNull(settings.scheduledAlternative(current, listOf(incomplete), report) { it })
    }

    @Test
    fun `card refresh requires a complete faster download and first byte within two seconds`() {
        val speed = AetherSpeedSettings.superTurbo
        val candidate = AetherSpeedSample(
            pingMs = 900, connectionMs = 2_000, downloadMbps = 0.64, downloadedBytes = 64_000,
        )
        assertTrue(speed.acceptsCardRefresh(candidate, activeDownloadMbps = 0.4))
        assertFalse(speed.acceptsCardRefresh(candidate, activeDownloadMbps = 5.6))
        assertFalse(speed.acceptsCardRefresh(candidate, activeDownloadMbps = 0.64))
        assertFalse(speed.acceptsCardRefresh(candidate.copy(connectionMs = 2_001), activeDownloadMbps = 0.4))
        assertFalse(speed.acceptsCardRefresh(candidate.copy(downloadedBytes = 50_000), activeDownloadMbps = 0.4))
    }

    @Test
    fun `card and notification refresh cap overrides at the super turbo preset and disable upload`() {
        val previous = AetherSpeedSettings(downloadKb = 100, uploadKb = 50, cycleTimeoutSeconds = 30)
        val preset = AetherSpeedSettings.superTurbo
        assertEquals(preset, previous.forSuperTurbo())
        val route = AetherSpeedSample(pingMs = 900, downloadMbps = 1.0, downloadedBytes = 64_000, connectionMs = 1_000)
        assertTrue(preset.acceptsCardRefresh(route))
        assertFalse(preset.acceptsCardRefresh(route.copy(downloadedBytes = 63_999)))
    }

    @Test
    fun `missing or invalid saved values retain the defaults`() {
        assertEquals(AetherSpeedSettings(), AetherSpeedSettings.decode(null))
        assertEquals(AetherSpeedSettings(downloadKb = 700), AetherSpeedSettings.decode("700:-1::10"))
        assertEquals(AetherSpeedSettings(downloadKb = 500, uploadKb = 0, timeoutSeconds = 3), AetherSpeedSettings.decode("500:0:3:15"))
        assertEquals(AetherSpeedSettings(600, 0, 5, 300, 2), AetherSpeedSettings.decode("600:0:5:15:300:2"))
        assertEquals(120L, AetherSpeedSettings.decode("500:0:3:15").cycleTimeoutSeconds)
        assertEquals(AetherSpeedSettings(downloadKb = 500, uploadKb = 0, timeoutSeconds = 5, maxPingMs = 200, firstByteTimeoutSeconds = 0,
            cycleTimeoutSeconds = 60, initialScan = AetherScanMode.TURBO,
            secondaryScan = AetherScanMode.IRONCLAD), AetherSpeedSettings.decode("500:0:5:15:200:0:60:turbo:ironclad"))
        assertEquals(7_000L, AetherSpeedSettings.decode("500:50:8:15:250:0:120:ironclad:turbo:7").connectTimeoutMs)
        assertEquals(750L, AetherSpeedSettings().withValue(AetherSpeedSettings.Field.DOWNLOAD, "۷۵۰")?.downloadKb)
        assertNull(AetherSpeedSettings().withValue(AetherSpeedSettings.Field.TIMEOUT, "0"))
        assertNull(AetherSpeedSettings().withValue(AetherSpeedSettings.Field.UPLOAD, "-1"))
    }

    @Test
    fun `large settings survive decoding and unit conversion without wraparound`() {
        val settings = AetherSpeedSettings.decode("3000000:4000000:120:500:9000:30:3600:ironclad:turbo")
        assertEquals(3_000_000_000L, settings.downloadBytes)
        assertEquals(4_000_000_000L, settings.uploadBytes)
        assertEquals(120_000L, settings.timeoutMs)
        assertEquals(9_000L, settings.maxPingMs)
        assertEquals(30_000L, settings.firstByteTimeoutMs)
        assertEquals(3_600_000L, settings.cycleTimeoutMs)
        assertEquals(Long.MAX_VALUE, settings.copy(downloadKb = Long.MAX_VALUE).downloadBytes)
        assertEquals(Long.MAX_VALUE, settings.copy(cycleTimeoutSeconds = Long.MAX_VALUE).cycleTimeoutMs)
    }

    @Test
    fun `higher download wins despite slower connection and lower upload`() {
        val settings = AetherSpeedSettings(uploadKb = 50, maxPingMs = 250)
        val current = AetherSpeedSample(pingMs = 100, downloadMbps = 2.0, uploadMbps = 30.0, connectionMs = 900)
        val faster = current.copy(downloadMbps = 10.0, uploadMbps = 1.0, connectionMs = 1_600)
        var decision = ""
        var scores = emptyList<Pair<Int, Int>>()
        assertEquals(faster, settings.selectReplacement(current, listOf(faster), report = { reason, ranking ->
            decision = reason
            scores = ranking
        }) { it })
        assertEquals("candidate_faster_download", decision)
        assertEquals(listOf(1 to 3, 0 to 2), scores)
        assertNull(settings.selectReplacement(faster, listOf(current)) { it })
        assertNull(settings.selectReplacement(current, listOf(faster.copy(pingMs = 400))) { it })
    }

    @Test
    fun `two incomplete active tests allow only a verified normal priority replacement`() {
        val settings = AetherSpeedSettings(uploadKb = 50, maxPingMs = 250)
        val incomplete = AetherSpeedSample(tunnelUnavailable = true)
        val verified = AetherSpeedSample(pingMs = 180, downloadMbps = 4.2, uploadMbps = 1.5, connectionMs = 1_000)
        val emergency = verified.copy(pingMs = 290, connectionMs = 400)
        val unverified = verified.copy(uploadMbps = null)
        var reason = ""
        assertEquals(verified, settings.selectReplacement(incomplete, listOf(emergency, unverified, verified),
            report = { outcome, _ -> reason = outcome }) { it })
        assertEquals("baseline_incomplete_try_verified_candidate", reason)
        assertNull(settings.selectReplacement(incomplete, listOf(emergency, unverified),
            report = { outcome, _ -> reason = outcome }) { it })
        assertEquals("baseline_incomplete_keep_active", reason)
    }

    @Test
    fun `download leads points and emergency ping routes rank after regular routes`() {
        val settings = AetherSpeedSettings(uploadKb = 50, maxPingMs = 250)
        val samples = listOf(
            AetherSpeedSample(pingMs = 250, downloadMbps = 4.1, uploadMbps = 1.2, connectionMs = 1_550),
            AetherSpeedSample(pingMs = 120, downloadMbps = 2.8, uploadMbps = 0.7, connectionMs = 1_400),
            AetherSpeedSample(pingMs = 190, downloadMbps = 6.3, uploadMbps = 1.8, connectionMs = 1_100),
            AetherSpeedSample(pingMs = 290, downloadMbps = 8.5, uploadMbps = 2.4, connectionMs = 2_800),
            AetherSpeedSample(pingMs = 170, downloadMbps = 6.3, uploadMbps = 2.1, connectionMs = 1_250),
        )
        assertEquals(listOf(3 to 10, 4 to 8, 2 to 7, 0 to 3, 1 to 0),
            settings.copy(maxPingMs = 300).rank(samples.indices.toList()) { samples[it] })
        val emergency = samples[3].copy(connectionMs = 500)
        assertFalse(settings.accepts(emergency))
        assertTrue(settings.acceptsEmergency(emergency))
        assertFalse(settings.acceptsEmergency(emergency.copy(pingMs = 301)))
        assertEquals(4, settings.rank(samples.indices.toList()) { if (it == 3) emergency else samples[it] }.first().first)
    }

    @Test
    fun `upload breaks a download tie in ranking without switching the active route`() {
        val settings = AetherSpeedSettings(uploadKb = 50, maxPingMs = 250)
        val current = AetherSpeedSample(pingMs = 100, downloadMbps = 5.0, uploadMbps = 1.8, connectionMs = 800)
        val candidate = current.copy(uploadMbps = 2.1)
        assertEquals(listOf(candidate to 2, current to 1), settings.rank(listOf(current, candidate)) { it })
        assertNull(settings.selectReplacement(current, listOf(candidate)) { it })
        assertNull(settings.selectReplacement(current.copy(pingMs = 290), listOf(candidate)) { it })
        assertNull(settings.selectReplacement(current, listOf(candidate.copy(uploadMbps = null))) { it })
    }
}
