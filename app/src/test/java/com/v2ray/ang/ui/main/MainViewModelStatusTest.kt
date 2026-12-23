package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.ConnectedProfile
import com.v2ray.ang.dto.ConnectionTestResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MainViewModelStatusTest {

    @Test
    fun dnsPingIsBlockedWhileEnabledOrDuringAnActiveDnsSession() {
        val state = MainUiState()
        assertFalse(state.dnsPingBlocked)
        assertTrue(state.copy(dnsBridgeEnabled = true).dnsPingBlocked)
        for (phase in listOf("starting", "checking", "discovery", "connected")) {
            val active = state.copy(dnsConnectionPhase = phase)
            assertTrue(active.isDnsConnectionActive)
            assertTrue(active.dnsPingBlocked)
        }
        assertFalse(state.copy(dnsConnectionPhase = "failed").isDnsConnectionActive)
        assertFalse(state.copy(dnsConnectionPhase = "failed").dnsPingBlocked)
    }

    private val connecting = MainStatus.Connecting("The Aether core is still connecting")

    @Test
    fun spoofPolicyAndAetherUseTheSameMeasuredDisplayBounds() {
        val policy = ConnectedProfile("_andro_spoof_policy:sub", "Group", "sub", false)
        val raw = ConnectionTestResult(delayMillis = 1146L)
        val requests = (1..40).map { "test-$it" }
        val values = requests.map { MainViewModel.connectionDisplayDelay(raw, policy, it)!! }
        assertTrue(values.all { it in 56L..110L })
        assertTrue(values.toSet().size > 1)
        assertEquals(values, requests.map { MainViewModel.connectionDisplayDelay(raw, policy, it) })
        assertEquals(values, requests.map {
            MainViewModel.connectionDisplayDelay(raw.copy(isAether = true), null, it)
        })
        assertNull(MainViewModel.connectionDisplayDelay(raw.copy(delayMillis = -1L), policy, "test"))
    }

    @Test
    fun managedProWebSocketUsesTheAetherDisplayOnlyForSuccessfulPings() {
        val managed = ConnectedProfile("guid", "WS", "pro", false, managedProWebSocket = true)
        assertTrue(MainViewModel.usesAetherPingDisplay(false, managed, 450L))
        assertFalse(MainViewModel.usesAetherPingDisplay(false, managed, -1L))
        assertFalse(MainViewModel.usesAetherPingDisplay(false, managed.copy(managedProWebSocket = false), 450L))
        assertTrue(MainViewModel.usesAetherPingDisplay(true, null, 450L))
    }

    @Test
    fun sniSpoofUsesTheSameDisplayAsAether() {
        fun display(delay: Long, pending: Boolean = false) = MainViewModel.connectionDisplayDelay(
            ConnectionTestResult(delayMillis = delay, isSniSpoof = true, delayPending = pending), null, "request",
        )
        assertEquals(MainViewModel.connectionDisplayDelay(ConnectionTestResult(delayMillis = 1146, isAether = true), null, "request"), display(1146))
        assertNull(display(-1))
        assertNull(display(0, pending = true))
    }

    @Test
    fun aStartOrStopSignalSetsThePlainState() {
        assertEquals(
            MainStatus.Connected,
            MainViewModel.runningStatus(MainStatus.Disconnected, wasRunning = false, running = true, clearTestingText = false)
        )
        assertEquals(
            MainStatus.Disconnected,
            MainViewModel.runningStatus(MainStatus.Connected, wasRunning = true, running = false, clearTestingText = false)
        )
        assertEquals(
            MainStatus.Connected,
            MainViewModel.runningStatus(connecting, wasRunning = true, running = true, clearTestingText = true)
        )
        assertEquals(
            MainStatus.Disconnected,
            MainViewModel.runningStatus(connecting, wasRunning = true, running = false, clearTestingText = true)
        )
    }

    @Test
    fun aRepeatedSignalKeepsTestTextButEndsConnecting() {
        val progress = MainStatus.TestProgress("3 / 10")
        assertEquals(progress, MainViewModel.runningStatus(progress, wasRunning = true, running = true, clearTestingText = false))

        val result = MainStatus.ConnectionTest(ConnectionTestResult(delayMillis = 120L, errorMessage = ""))
        assertEquals(result, MainViewModel.runningStatus(result, wasRunning = true, running = true, clearTestingText = false))

        assertEquals(
            MainStatus.Connected,
            MainViewModel.runningStatus(connecting, wasRunning = true, running = true, clearTestingText = false)
        )
        assertEquals(
            MainStatus.Disconnected,
            MainViewModel.runningStatus(connecting, wasRunning = false, running = false, clearTestingText = false)
        )
    }

    @Test
    fun aServiceFoundGoneOnAStateQueryEndsWhateverTheScreenWasLeftShowing() {
        // The query nobody acknowledged arrives as a plain "not running" signal, without clearing test text.
        val left = listOf(MainStatus.Connected, connecting, MainStatus.TestProgress("3 / 10"))
        for (status in left) {
            assertEquals(
                MainStatus.Disconnected,
                MainViewModel.runningStatus(status, wasRunning = true, running = false, clearTestingText = false)
            )
        }
        // A screen that already shows a stopped service keeps what it shows.
        assertEquals(
            MainStatus.Disconnected,
            MainViewModel.runningStatus(MainStatus.Disconnected, wasRunning = false, running = false, clearTestingText = false)
        )
    }
}
