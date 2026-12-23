package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.v2ray.ang.core.InstagramDiagnostics.NetworkState

class InstagramDiagnosticsTest {
    @Test
    fun `open listener with failed live traffic triggers backup even without an Aether error`() {
        assertTrue(InstagramDiagnostics.savedRouteRecoveryNeeded(true, false))
        assertFalse(InstagramDiagnostics.savedRouteRecoveryNeeded(true, true))
        assertFalse(InstagramDiagnostics.savedRouteRecoveryNeeded(false, false))
        assertFalse(InstagramDiagnostics.savedRouteRecoveryNeeded(false, true))
    }

    @Test
    fun `social failures cannot reload a responsive local proxy`() {
        assertFalse(InstagramDiagnostics.localFault(true, true, false))
        assertFalse(InstagramDiagnostics.localFault(false, true, false))
        assertFalse(InstagramDiagnostics.localFault(true, false, false))
        assertFalse(InstagramDiagnostics.localFault(false, false, true))
        assertTrue(InstagramDiagnostics.localFault(false, false, false))
    }

    @Test
    fun `youtube timeout cannot confirm an instagram outage after instagram recovered`() {
        val policy = InstagramDiagnostics.StandbyPolicy
        assertFalse(policy.confirmed(true, false))
        assertFalse(policy.confirmed(false, true))
        assertFalse(policy.confirmed(false, false))
        assertTrue(policy.confirmed(true, true))
    }

    @Test
    fun `standby requires two failures fresh proof and cooldown`() {
        val policy = InstagramDiagnostics.StandbyPolicy
        assertTrue(policy.switchAllowed(false, false, 30_000L, 30_000L))
        assertFalse(policy.switchAllowed(false, true, 0L, 30_000L))
        assertFalse(policy.switchAllowed(true, false, 0L, 30_000L))
        assertFalse(policy.switchAllowed(false, false, 30_001L, 30_000L))
        assertFalse(policy.switchAllowed(false, false, 0L, 4_999L))
        assertTrue(policy.switchAllowed(false, false, 0L, 5_000L))
        assertEquals(3_000, policy.TIMEOUT)
        assertTrue(policy.INTERVAL + 2 * policy.TIMEOUT < 10_000L)
    }

    @Test
    fun `failed control blocks all repair steps even on validated uplink`() {
        assertTrue((1..3).none { NetworkState.VALIDATED.permitsRepair(it, false) })
        assertTrue(NetworkState.VALIDATED.permitsRepair(3, true))
        assertFalse(NetworkState.OFFLINE.permitsRepair(1, true))
        assertFalse(NetworkState.UNKNOWN.permitsRepair(2, false))
        assertTrue(NetworkState.UNVALIDATED.permitsRepair(1, true))
        assertFalse(NetworkState.UNVALIDATED.permitsRepair(3, true))
    }

    @Test
    fun `restart requires two explicit failed traffic probes from the same sample`() {
        assertTrue(InstagramDiagnostics.bothTrafficProbesFailed(-1L, -1L))
        assertFalse(InstagramDiagnostics.bothTrafficProbesFailed(-1L, 500L))
        assertFalse(InstagramDiagnostics.bothTrafficProbesFailed(500L, -1L))
        assertFalse(InstagramDiagnostics.bothTrafficProbesFailed(null, -1L))
    }

    @Test
    fun `either Instagram probe distinguishes a handshake failure from HTTP and other failures`() {
        for (target in listOf("page", "instagram_icon")) {
            assertEquals(InstagramDiagnostics.PageTls.HANDSHAKE_FAILED,
                InstagramDiagnostics.tlsState("$target=handshake_failed"))
            assertEquals(InstagramDiagnostics.PageTls.OTHER_FAILURE,
                InstagramDiagnostics.tlsState("$target=failed"))
            assertEquals(InstagramDiagnostics.PageTls.CONNECTED,
                InstagramDiagnostics.tlsState("$target=passed"))
            assertEquals(InstagramDiagnostics.PageTls.CONNECTED,
                InstagramDiagnostics.tlsState("$target=http_error"))
        }
    }

    @Test
    fun `third failure triggers only within the last five samples and clears the window`() {
        val window = InstagramDiagnostics.FailureWindow()
        listOf(false, true, true, true, false, false).forEach { assertFalse(window.add(it)) }
        assertTrue(window.add(false))
        assertFalse(window.add(false))
        assertFalse(window.add(false))
        assertTrue(window.add(false))
    }

    @Test
    fun `cooldown is measured from the end and reconnects expire individually`() {
        val budget = InstagramDiagnostics.HealBudget()
        assertTrue(budget.canStart(0))
        budget.markXrayAttempt(0)
        assertFalse(budget.canRepairXray(4_999))
        assertFalse(budget.canRepairXray(59_999))
        assertTrue(budget.canRepairXray(60_000))
        budget.markXrayAttempt(60_000)
        assertFalse(budget.canRepairXray(179_999))
        assertTrue(budget.canRepairXray(180_000))
        budget.finish(4_000L)
        assertFalse(budget.canStart(63_999L))
        assertTrue(budget.canStart(64_000L))
        listOf(100L, 300_100L, 600_100L).forEach { assertTrue(budget.tryReconnect(it)) }
        assertFalse(budget.tryReconnect(3_600_099L))
        assertEquals(2, budget.reconnectCount(3_600_100L))
        assertTrue(budget.tryReconnect(3_600_100L))
        val restored = InstagramDiagnostics.HealBudget()
        restored.restoreReconnects(budget.savedReconnects(), 3_600_100L)
        assertFalse(restored.tryReconnect(3_600_100L))
    }

    @Test
    fun `restart spacing survives service recreation without blocking session repair`() {
        val budget = InstagramDiagnostics.HealBudget()
        assertTrue(budget.tryReconnect(10_000L))
        assertFalse(budget.tryReconnect(309_999L))
        val restored = InstagramDiagnostics.HealBudget()
        restored.restoreReconnects(budget.savedReconnects(), 309_999L)
        assertTrue(restored.canStart(309_999L))
        assertEquals(1L, restored.restartWaitMs(309_999L))
        assertFalse(restored.tryReconnect(309_999L))
        assertTrue(restored.tryReconnect(310_000L))
    }

    @Test
    fun `recent failures mark only the previous route suspicious`() {
        assertFalse(InstagramDiagnostics.previousSuspicious(null, 200_000L, false))
        assertTrue(InstagramDiagnostics.previousSuspicious(80_000L, 200_000L, false))
        assertFalse(InstagramDiagnostics.previousSuspicious(79_999L, 200_000L, false))
        assertTrue(InstagramDiagnostics.previousSuspicious(null, 200_000L, true))
        assertTrue(InstagramDiagnostics.isRouteFailure("TLS handshake failed"))
    }

    @Test
    fun `only validated physical networks permit restart steps`() {
        assertEquals(emptyList<Int>(), (1..4).filter(NetworkState.OFFLINE::permits))
        assertEquals(listOf(1, 2), (1..4).filter(NetworkState.UNKNOWN::permits))
        assertEquals(listOf(1, 2), (1..4).filter(NetworkState.UNVALIDATED::permits))
        assertEquals(listOf(1, 2, 3, 4), (1..4).filter(NetworkState.VALIDATED::permits))
    }
}
