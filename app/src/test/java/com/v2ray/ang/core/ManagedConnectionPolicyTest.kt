package com.v2ray.ang.core

import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.dto.ConnectedProfile
import com.v2ray.ang.ui.main.MainUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManagedConnectionPolicyTest {
    private fun policy(settings: Map<String, String>) =
        ManagedConnectionPolicy("1.2", settings, testId = 2, settledTestId = 0, receivedAt = 123_000, result = "received")

    @Test
    fun `automatic scan overrides do not change manual scan defaults`() {
        val policy = policy(mapOf(
            "downloadKb" to "250", "autoDownloadKb" to "350", "autoEndpointCount" to "4",
            "cardEndpointCount" to "1", "autoIpv6Only" to "true",
        ))
        val base = policy.speed(AetherSpeedSettings())
        assertEquals(250L, base.downloadKb)
        assertEquals(350L, policy.speed(base, "auto").downloadKb)
        assertEquals(4, policy.endpointCount("auto"))
        assertEquals(1, policy.endpointCount("card"))
        assertFalse(policy.schedule(AetherRouteRefresh()).ipv6Only)
        assertTrue(this.policy(mapOf("autoIpv6Only" to "false")).schedule(AetherRouteRefresh(ipv6Only = true)).ipv6Only)
    }

    @Test
    fun `managed values apply only to fields published by the panel`() {
        val policy = policy(mapOf("timeoutSeconds" to "12", "initialScan" to "turbo", "endpointCount" to "10"))
        val local = AetherSpeedSettings(downloadKb = 800)
        assertEquals(local.copy(timeoutSeconds = 12, initialScan = AetherScanMode.TURBO), policy.speed(local))
        assertEquals(10, policy.endpointCount)
        assertEquals(800L, local.downloadKb)
    }

    @Test
    fun `auto refresh can be enabled with a managed interval while other settings stay local`() {
        val local = AetherRouteRefresh(60, 0, ipv6Only = true)
        val policy = policy(mapOf("autoRefresh" to "true", "intervalMinutes" to "15"))
        val effective = policy.schedule(local)
        assertEquals(AetherRouteRefresh(15, 123_000, ipv6Only = true), effective)
        assertFalse(local.enabled)
    }

    @Test
    fun `radar displays the active policy and pro info displays its own group schedule`() {
        val local = AetherRouteRefresh(intervalMinutes = 15, anchorMs = 60_000, ipv6Only = true)
        val activePolicy = policy(mapOf("intervalMinutes" to "30"))
        val proPolicy = policy(mapOf("intervalMinutes" to "45", "autoRefresh" to "false"))
        val state = MainUiState(
            routeRefresh = local,
            selectedGroupId = "pro",
            connectedProfile = ConnectedProfile("server", "Free", "free", true),
            managedRouteRefreshSchedules = mapOf(
                "free" to requireNotNull(activePolicy.managedRouteRefreshSchedule()),
                "pro" to requireNotNull(proPolicy.managedRouteRefreshSchedule()),
            ),
        )

        assertEquals(activePolicy.schedule(local), state.effectiveRouteRefresh())
        assertEquals(proPolicy.schedule(local), state.effectiveRouteRefresh("pro"))
        assertEquals(local, state.effectiveRouteRefresh("default"))
        assertEquals(local, state.routeRefresh)
    }

    @Test
    fun `reporting a finished remote test settles its identifier`() {
        val applied = policy(emptyMap()).applied()
        assertTrue(applied.pendingTest)
        assertEquals("applied", applied.result)
        val finished = applied.finished("kept")
        assertFalse(finished.pendingTest)
        assertEquals("kept", finished.result)
    }
}
