package com.v2ray.ang.core

import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.handler.SpeedtestManager.RemoteEndpointInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionTestResultsTest {
    private val measured = ConnectionTestResult(delayMillis = 80L)
    private val endpoint = RemoteEndpointInfo("DE", "192.0.2.1")
    private val addressOnly = measured.copy(ipAddress = endpoint.ipAddress)
    private val combined = measured.copy(country = endpoint.country, ipAddress = endpoint.ipAddress)

    @Test
    fun ipCannotOverrideFailedTarget() = runTest {
        val events = mutableListOf<ConnectionTestResult>()
        measureConnectionResults(
            measureDelay = { delay(50); ConnectionTestResult(-1L) },
            measureEndpoint = { endpoint.copy(delayMillis = 5L) },
            requireTargetDelay = true,
        ) { events += it }
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it.delayMillis == -1L })
    }

    @Test
    fun `ping is published while the IP request is still running`() = runTest {
        val events = mutableListOf<Pair<Long, ConnectionTestResult>>()
        measureConnectionResults(
            measureDelay = { delay(50); measured },
            measureEndpoint = { delay(150); endpoint },
            publish = { events += testScheduler.currentTime to it },
        )
        assertEquals(listOf(50L to measured, 150L to addressOnly, 150L to combined), events)
    }

    @Test
    fun `IP is published while ping is still running`() = runTest {
        val events = mutableListOf<Pair<Long, ConnectionTestResult>>()
        measureConnectionResults(
            measureDelay = { delay(150); measured },
            measureEndpoint = { delay(50); endpoint },
            publish = { events += testScheduler.currentTime to it },
        )
        assertEquals(listOf(50L to addressOnly.copy(delayMillis = -1L, delayPending = true),
            150L to addressOnly, 150L to combined), events)
    }

    @Test
    fun `missing IP leaves the successful ping visible`() = runTest {
        val events = mutableListOf<ConnectionTestResult>()
        measureConnectionResults(
            measureDelay = { measured },
            measureEndpoint = { delay(150); null },
            publish = { events += it },
        )
        assertEquals(listOf(measured), events)
    }

    @Test
    fun `a failed probe waits for the exit IP before reporting a result`() = runTest {
        val failure = ConnectionTestResult(delayMillis = -1L)
        val events = mutableListOf<Pair<Long, ConnectionTestResult>>()
        measureConnectionResults(
            measureDelay = { delay(25); failure },
            measureEndpoint = { delay(150); endpoint },
            publish = { events += testScheduler.currentTime to it },
        )
        val failedWithIp = failure.copy(ipAddress = endpoint.ipAddress)
        assertEquals(listOf(150L to failedWithIp, 150L to failedWithIp.copy(country = endpoint.country)), events)
    }

    @Test
    fun `a valid timed exit IP reply completes the test and cancels slower probes`() = runTest {
        val events = mutableListOf<Pair<Long, ConnectionTestResult>>()
        var pingCancelled = false
        measureConnectionResults(
            measureDelay = {
                try {
                    delay(9_000)
                    measured
                } finally {
                    pingCancelled = true
                }
            },
            measureEndpoint = { delay(300); endpoint.copy(delayMillis = 290L) },
            publish = { events += testScheduler.currentTime to it },
        )
        assertEquals(listOf(300L to addressOnly.copy(delayMillis = 290L), 300L to combined.copy(delayMillis = 290L)), events)
        assertTrue(pingCancelled)
    }

    @Test
    fun `a timed IP reply can recover a failed latency probe`() = runTest {
        val events = mutableListOf<ConnectionTestResult>()
        measureConnectionResults(
            measureDelay = { delay(20); ConnectionTestResult(-1L) },
            measureEndpoint = { delay(50); endpoint.copy(delayMillis = 45L) },
            publish = { events += it },
        )
        assertEquals(listOf(addressOnly.copy(delayMillis = 45L), combined.copy(delayMillis = 45L)), events)
    }

    @Test
    fun `IP and delay are published before the offline country result`() = runTest {
        val events = mutableListOf<Pair<Long, ConnectionTestResult>>()
        val ipOnly = endpoint.copy(country = null, delayMillis = 45L)
        measureConnectionResults(
            measureDelay = { delay(300); measured },
            measureEndpoint = { delay(50); ipOnly },
            countryForIp = { ip ->
                assertEquals(ipOnly.ipAddress, ip)
                delay(600)
                "DE"
            },
            publish = { events += testScheduler.currentTime to it },
        )
        val initial = measured.copy(delayMillis = 45L, ipAddress = ipOnly.ipAddress)
        assertEquals(listOf(50L to initial, 650L to initial.copy(country = "DE")), events)
    }

    @Test
    fun `the database country takes precedence over the external label for the same IP`() = runTest {
        val events = mutableListOf<ConnectionTestResult>()
        measureConnectionResults(
            measureDelay = { delay(100); measured },
            measureEndpoint = { endpoint.copy(country = "PT", delayMillis = 45L) },
            countryForIp = { ip ->
                assertEquals(endpoint.ipAddress, ip)
                "DE"
            },
            publish = { events += it },
        )
        val initial = addressOnly.copy(delayMillis = 45L)
        assertEquals(listOf(initial, initial.copy(country = "DE")), events)
    }

    @Test
    fun `a fast Worker reply avoids a fallback request`() = runTest {
        val result = SpeedtestManager.raceExitIpLookups(
            workerHeadStartMs = 1_250,
            lookupWorker = { delay(100); endpoint },
            lookupFallback = { error("Fallback must not start") },
        )
        assertEquals(endpoint to true, result)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test
    fun `the Worker can still win after fallback has started`() = runTest {
        var fallbackCancelled = false
        val result = SpeedtestManager.raceExitIpLookups(
            workerHeadStartMs = 1_250,
            lookupWorker = { delay(2_900); endpoint },
            lookupFallback = {
                try {
                    delay(5_000)
                    endpoint
                } finally {
                    fallbackCancelled = true
                }
            },
        )
        assertEquals(endpoint to true, result)
        assertEquals(2_900L, testScheduler.currentTime)
        assertTrue(fallbackCancelled)
    }

    @Test
    fun `fallback can win without waiting for an unresponsive Worker`() = runTest {
        var workerCancelled = false
        val result = SpeedtestManager.raceExitIpLookups(
            workerHeadStartMs = 1_250,
            lookupWorker = {
                try {
                    delay(8_000)
                    endpoint
                } finally {
                    workerCancelled = true
                }
            },
            lookupFallback = { delay(350); endpoint },
        )
        assertEquals(endpoint to false, result)
        assertEquals(1_600L, testScheduler.currentTime)
        assertTrue(workerCancelled)
    }

    @Test
    fun `blank and legacy IP settings prefer ipify without contacting ip sb`() = runTest {
        val panelOrigin = "https://panel.example:2087"
        for (setting in listOf(null, "   ", AppConfig.IP_API_URL)) {
            val requested = mutableListOf<Pair<String, Boolean>>()
            val result = SpeedtestManager.lookupExitIp(setting, panelOrigin, 3_000) { url, followRedirects ->
                requested += url to followRedirects
                endpoint
            }
            assertEquals(endpoint, result)
            assertEquals(listOf("https://api64.ipify.org?format=json" to false), requested)
        }
    }

    @Test
    fun `an unavailable dual stack endpoint falls back to IPv4 instead of the management route`() = runTest {
        val requested = mutableListOf<String>()
        val address = endpoint.copy(country = null)
        val result = SpeedtestManager.lookupExitIp("", "https://panel.example", 3_000) { url, _ ->
            requested += url
            if (url.startsWith("https://api.ipify.org")) address else null
        }
        assertEquals(address, result)
        assertEquals(listOf("https://api64.ipify.org?format=json", "https://api.ipify.org?format=json"), requested)
    }

    @Test
    fun `a faster alternate route does not replace a successful primary exit lookup`() = runTest {
        val result = SpeedtestManager.lookupExitIp("", "https://panel.example", 3_000) { url, _ ->
            check(url.startsWith("https://api64.ipify.org")) { "A fallback must not run while the primary is responding" }
            delay(1_500)
            endpoint
        }
        assertEquals(endpoint, result)
        assertEquals(1_500L, testScheduler.currentTime)
    }

    @Test
    fun `a custom source remains preferred and partial replies do not count as an IP`() = runTest {
        val custom = "https://custom.example/ip"
        val requested = mutableListOf<Pair<String, Boolean>>()
        val result = SpeedtestManager.lookupExitIp(custom, "", 3_000) { url, followRedirects ->
            requested += url to followRedirects
            if (url == custom) endpoint.copy(ipAddress = null) else endpoint
        }
        assertEquals(endpoint, result)
        assertEquals(listOf(custom to true, "https://api64.ipify.org?format=json" to false), requested)
    }

    @Test
    fun `exit IP lookup returns no address when the time budget expires`() = runTest {
        val result = SpeedtestManager.lookupExitIp("", "https://panel.example", 700) { _, _ ->
            delay(10_000)
            endpoint
        }
        assertNull(result)
        assertEquals(700L, testScheduler.currentTime)
    }

    @Test
    fun `the first usable probe wins and cancels slower work`() = runTest {
        var cancelled = false
        val result = firstSuccessfulConnectionDelay(listOf("slow", "fails", "works")) { url ->
            when (url) {
                "fails" -> { delay(20); -1L }
                "works" -> { delay(50); 50L }
                else -> try {
                    delay(2_500)
                    2_500L
                } finally {
                    cancelled = true
                }
            }
        }
        assertEquals(50L, result)
        assertEquals(50L, testScheduler.currentTime)
        assertTrue(cancelled)
    }

    @Test
    fun `all failed probes return the failure value`() = runTest {
        val result = firstSuccessfulConnectionDelay(listOf("first", "second")) { -1L }
        assertEquals(-1L, result)
    }

    @Test
    fun `a five second tunnel response survives faster failed probes`() = runTest {
        val result = firstSuccessfulConnectionDelay(listOf("early-failure", "slow-tunnel")) { url ->
            if (url == "early-failure") {
                delay(500)
                -1L
            } else {
                delay(5_000)
                5_000L
            }
        }
        assertEquals(5_000L, result)
        assertEquals(5_000L, testScheduler.currentTime)
    }
}
