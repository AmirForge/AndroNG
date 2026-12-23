package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherCalibrationTest {
    @Test
    fun `manual SNI overrides operator policy and operator overrides stored profile`() {
        assertEquals("manual.example", AetherNetworkMemory.selectSni("manual.example", "grok.com", "chatgpt.com"))
        assertEquals("grok.com", AetherNetworkMemory.selectSni(null, "grok.com", "chatgpt.com"))
        assertEquals("chatgpt.com", AetherNetworkMemory.selectSni(null, null, "chatgpt.com"))
    }

    @Test
    fun `verified SNI is only reused for the unchanged operator policy`() {
        assertEquals("chatgpt.com", AetherNetworkMemory.currentVerifiedSni("chatgpt.com", "old", "old"))
        assertEquals(null, AetherNetworkMemory.currentVerifiedSni("chatgpt.com", "old", "new"))
        assertEquals(null, AetherNetworkMemory.currentVerifiedSni("chatgpt.com", null, "new"))
    }

    @Test
    fun `fastest ranks only measured connections and social also requires both checks`() {
        val noConnection = result(1, null, true)
        val socialFailure = result(2, 200, false)
        val socialUnchecked = result(3, 300, null)
        val slowPass = result(4, 800, true)
        val fastPass = result(5, 400, true)
        val results = listOf(noConnection, slowPass, socialFailure, socialUnchecked, fastPass)

        assertEquals(listOf(socialFailure, socialUnchecked, fastPass, slowPass), AetherCalibrationMode.FASTEST.rank(results))
        assertEquals(listOf(fastPass, slowPass), AetherCalibrationMode.SOCIAL.rank(results))
        assertTrue(AetherCalibrationMode.SOCIAL.rank(emptyList()).isEmpty())
        assertFalse(AetherCalibrationMode.FASTEST.accepts(AetherSpeedSample(connectionMs = 0)))
    }

    @Test
    fun `calibration retains five fastest distinct valid endpoint and SNI pairs`() {
        val routes = (1..7).map { index ->
            AetherNetworkMemory.CalibratedRoute("h2@192.0.2.$index:443", "example.com", 100L * index)
        }
        val invalid = listOf(
            routes.first().copy(route = "invalid", connectionMs = 1),
            routes.first().copy(sni = "https://example.com", connectionMs = 2),
            routes.first().copy(connectionMs = 0),
        )
        val fasterDuplicate = routes.first().copy(connectionMs = 10)
        val otherSni = routes.first().copy(sni = "example.org", connectionMs = 20)
        assertEquals(
            listOf(fasterDuplicate, otherSni) + routes.subList(1, 4),
            AetherNetworkMemory.calibrationCandidates(routes.reversed() + invalid + fasterDuplicate + otherSni),
        )
        assertTrue(AetherNetworkMemory.calibrationCandidates(invalid).isEmpty())
    }

    private fun result(host: Int, time: Long?, socialPassed: Boolean?): AetherSpeedResult =
        AetherSpeedResult(
            requireNotNull(AetherScanner.decode("h2@192.0.2.$host:443")),
            AetherSpeedSample(connectionMs = time, socialPassed = socialPassed),
        )

    @Test
    fun `connect overlays paired endpoint and SNI in local then panel order`() {
        val args = listOf("--protocol", "masque", "--h2", "--ip", "both", "--peer", "162.159.198.65:443",
            "--masque-sni", "old.example")
        val local = AetherNetworkMemory.CalibratedRoute("h2@162.159.198.4:443", "calibrated.example", 200)
        val panel = AetherNetworkMemory.CalibratedRoute("h2@162.159.198.8:8443", "panel.example", 0)
        val entries = listOf(local, panel, local)
        val commands = AetherNetworkMemory.routeCommands(entries, args, ipv6Only = false)
        assertEquals(listOf("162.159.198.4:443" to "calibrated.example", "162.159.198.8:8443" to "panel.example"),
            commands.map { AetherCoreManager.valueAfter(it, "--peer") to AetherCoreManager.valueAfter(it, "--masque-sni") })
        assertTrue(AetherNetworkMemory.routeCommands(entries, args, ipv6Only = true).isEmpty())
        assertTrue(AetherNetworkMemory.routeCommands(entries, args.filterNot { it == "--h2" }, ipv6Only = false).isEmpty())
    }
}
