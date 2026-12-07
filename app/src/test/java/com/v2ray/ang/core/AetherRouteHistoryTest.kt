package com.v2ray.ang.core

import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherTransport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AetherRouteHistoryTest {
    @Test
    fun `the previously successful route starts first without excluding other routes`() {
        val first = listOf("--protocol", "masque", "--h2", "--peer", "192.0.2.1:443")
        val second = listOf("--protocol", "masque", "--h2", "--peer", "192.0.2.2:443")
        val routes = listOf(first, second)
        val preferred = AetherRouteHistory.fingerprint(second + listOf("--bind", "127.0.0.1:10808"))
        assertEquals(listOf(second, first), AetherRouteHistory.order(routes, preferred))
        assertEquals(routes, AetherRouteHistory.order(routes, "missing"))
    }

    @Test
    fun `a fresh scan replaces the saved address family and keeps the carrier and upstream`() {
        val command = listOf(
            "--protocol", "mim", "--h2", "--mim-outer", "192.0.2.1:443",
            "--mim-inner", "192.0.2.2:443", "--upstream", "socks5://127.0.0.1:10000", "--quick-reconnect", "--ip", "both",
        )
        assertEquals(
            listOf("--protocol", "mim", "--h2", "--upstream", "socks5://127.0.0.1:10000",
                "--ip", "v4", "--no-quick-reconnect", "--mim-scan"),
            AetherCoreManager.freshScanArguments(command, ipv6Only = false),
        )
        assertEquals("v6", AetherCoreManager.valueAfter(AetherCoreManager.freshScanArguments(command, ipv6Only = true), "--ip"))
    }

    @Test
    fun `successful routes are separate by network and transport and survive reopening the store`() {
        val store = Store()
        val first = route(1)
        val second = route(2)
        store.routes("64500/masque/h2").recordSuccess(first, 1_200)
        store.routes("64500/masque/h2").recordSuccess(second, 700)

        assertEquals(listOf(second, first), store.routes("64500/masque/h2").candidates())
        assertEquals(emptyList<AetherScanResult>(), store.routes("64501/masque/h2").candidates())
        assertEquals(emptyList<AetherScanResult>(), store.routes("64500/masque/h3", AetherTransport.HTTP3).candidates())
    }

    @Test
    fun `a failure lowers rank and a successful retry restores priority`() {
        val store = Store()
        val history = store.routes("64500/masque/h2")
        val fast = route(1)
        val slow = route(2)
        history.recordSuccess(fast, 500)
        history.recordSuccess(slow, 900)
        history.recordFailure(fast)
        history.recordFailure(route(3))
        assertEquals(listOf(slow, fast), history.candidates())

        history.recordSuccess(fast, 600)
        assertEquals(listOf(fast, slow), history.candidates())
    }

    @Test
    fun `retains at most five routes and forgets aging or incompatible observations`() {
        val store = Store()
        val history = store.routes("64500/masque/h2")
        (1..7).forEach { index -> history.recordSuccess(route(index), index * 100L) }
        history.recordSuccess(route(8).copy(transport = AetherTransport.HTTP3), 2)
        assertEquals((1..5).map(::route), history.candidates())

        store.now += 8L * 24 * 60 * 60 * 1_000
        assertEquals(emptyList<AetherScanResult>(), history.candidates())
    }

    @Test
    fun `a learned gateway overrides only a compatible address family and transport`() {
        val flags = listOf("--protocol", "masque", "--h2", "--ip", "v4", "--masque-sni", "example.test")
        val first = flags + listOf("--peer", "192.0.2.1:443")
        val alternate = route(2)
        assertEquals(flags + listOf("--peer", "192.0.2.2:443"), AetherRouteHistory.argumentsWithCandidate(first, alternate))
        assertEquals(route(1), AetherRouteHistory.candidateOf(first))
        assertNull(AetherRouteHistory.argumentsWithCandidate(first, alternate.copy(transport = AetherTransport.HTTP3)))
        assertNull(AetherRouteHistory.argumentsWithCandidate(first, alternate.copy(endpoint = AetherEndpoint("2001:db8::1", 443))))
    }

    @Test
    fun `backup skips the primary and incompatible endpoints`() {
        val flags = listOf("--protocol", "masque", "--h2", "--ip", "v4")
        val primary = flags + listOf("--peer", "192.0.2.1:443")
        val wrongCarrier = route(2).copy(transport = AetherTransport.HTTP3)
        val wrongFamily = route(3).copy(endpoint = AetherEndpoint("2001:db8::1", 443))
        val candidates = listOf(route(1), wrongCarrier, wrongFamily)
        assertNull(AetherRouteHistory.backupArguments(primary, candidates, ipv6Only = false))
        val backup = AetherRouteHistory.backupArguments(primary, candidates + route(4), ipv6Only = false)
        assertEquals(flags + listOf("--peer", "192.0.2.4:443"), backup)
    }

    @Test
    fun `the WireGuard inner peer never moves to a different profile gateway's inner peer`() {
        val peer = AetherEndpoint("192.0.2.8", 2408)
        val flags = listOf("--protocol", "gool", "--h2", "--ip", "v4", "--gool-peer", peer.toString())
        val alternate = route(2)
        assertEquals(flags + listOf("--peer", alternate.endpoint.toString()), AetherRouteHistory.argumentsWithCandidate(flags, alternate))
        assertNull(AetherRouteHistory.argumentsWithCandidate(flags, alternate.copy(innerHop = AetherEndpoint("192.0.2.3", 2408))))
    }

    private fun route(index: Int) = AetherScanResult(AetherEndpoint("192.0.2.$index", 443), transport = AetherTransport.HTTP2)

    private class Store {
        var now = 1_700_000_000_000L
        private var value: String? = null

        fun routes(group: String, transport: AetherTransport = AetherTransport.HTTP2) = LearnedRoutes(
            group, AetherProtocol.MASQUE, transport,
            read = { value }, update = { transform -> value = transform(value) }, now = { now },
        )
    }
}
