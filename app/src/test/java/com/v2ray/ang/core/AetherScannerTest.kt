package com.v2ray.ang.core

import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AetherScannerTest {
    @Test
    fun `scanner only publishes candidates from the selected family`() = kotlinx.coroutines.test.runTest {
        val template = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherScanNetwork = "tcp")
        for (ipv6Only in listOf(false, true)) {
            val profile = AetherRouteRefresh.forEndpointScan(template, ipv6Only)
            val result = AetherScanner.collectTransportCandidates(profile, {}, {}, candidateLimit = 2, emptyScanLimit = 1) { _, output, _ ->
                output("candidate ok 192.0.2.1:443 rtt=10ms")
                output("candidate ok [2001:db8::1]:443 rtt=10ms")
                null
            }
            val expected = if (ipv6Only) "h2@[2001:db8::1]:443" else "h2@192.0.2.1:443"
            assertEquals(listOf(expected), result?.candidates)
        }
    }

    @Test
    fun `saving a scanned IPv4 endpoint updates a previously IPv6 only profile`() {
        val result = AetherScanResult(AetherEndpoint("192.0.2.1", 443))
        assertEquals(AetherIpVersion.V4, AetherScanner.familyAfterScan(AetherIpVersion.V6, result))
        assertEquals(AetherIpVersion.DUAL, AetherScanner.familyAfterScan(AetherIpVersion.DUAL, result))
    }

    @Test
    fun refillCountsOnlyPreviouslyUntestedRoutes() = kotlinx.coroutines.test.runTest {
        val profile = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.AETHER)
            .copy(aetherProtocol = "masque", aetherScanNetwork = "tcp")
        val result = AetherScanner.collectTransportCandidates(
            profile, {}, {}, candidateLimit = 1, excluded = setOf("h2@192.0.2.1:443"),
        ) { _, output, _ ->
            output("candidate ok 192.0.2.1:443 rtt=10ms")
            output("candidate ok 192.0.2.2:443 rtt=10ms")
            AetherScanResult(AetherEndpoint("192.0.2.1", 443))
        }
        assertEquals(listOf("h2@192.0.2.2:443"), result?.candidates)
    }

    @org.junit.jupiter.api.Test
    fun partialPoolIsPublishedWhenTheCallerDeadlineCancelsBothTransports() = kotlinx.coroutines.test.runTest {
        val profile = com.v2ray.ang.dto.entities.ProfileItem.create(com.v2ray.ang.enums.EConfigType.AETHER).copy(
            aetherProtocol = "masque", aetherEndpointCount = 5, aetherScanNetwork = "tcp+udp")
        var latest = emptyList<String>()
        val seen = mutableSetOf<String>()
        kotlinx.coroutines.withTimeoutOrNull(50) {
            AetherScanner.collectTransportCandidates(profile, {}, { latest = it }) { next, _, _ ->
                if (!seen.add(next.aetherTransport.orEmpty())) kotlinx.coroutines.awaitCancellation()
                AetherScanResult(com.v2ray.ang.dto.AetherEndpoint("192.0.2.1", 443))
            }
        }
        org.junit.jupiter.api.Assertions.assertEquals(2, latest.size)
    }


    private fun logLine(message: String) = "[2026-09-11T10:00:00.000Z INFO  aether] $message"

    @Test
    fun readsTheMasqueGatewayOutOfTheLog() {
        val found = AetherScanner.parse(AetherProtocol.MASQUE, logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)"))
        assertEquals(AetherEndpoint("162.159.197.3", 443), found?.endpoint)
        assertNull(found?.innerHop)
    }

    @Test
    fun readsAnIpv6MasqueGatewayWrittenWithoutBrackets() {
        val found = AetherScanner.parse(AetherProtocol.MASQUE, logLine("[+] selected MASQUE gateway 2606:4700:102::3:443 (rtt 90ms)"))
        assertEquals(AetherEndpoint("2606:4700:102::3", 443), found?.endpoint)
    }

    @Test
    fun readsTheWireguardEndpointOutOfTheLog() {
        val found = AetherScanner.parse(
            AetherProtocol.WIREGUARD,
            logLine("[+] selected WireGuard endpoint 162.159.192.1:894 using aethernoize profile 'balanced'")
        )
        assertEquals(AetherEndpoint("162.159.192.1", 894), found?.endpoint)

        val ipv6 = AetherScanner.parse(
            AetherProtocol.WIREGUARD,
            logLine("[+] selected WireGuard endpoint [2606:4700:d0::a29f:c001]:2408 using aethernoize profile 'light'")
        )
        assertEquals(AetherEndpoint("2606:4700:d0::a29f:c001", 2408), ipv6?.endpoint)
    }

    @Test
    fun readsBothGoolHopsOutOfOneLine() {
        val found = AetherScanner.parse(
            AetherProtocol.GOOL,
            logLine("[+] using cloudflare edge 162.159.192.1:2408 (outer) and 188.114.96.1:894 (inner)")
        )
        assertEquals(AetherEndpoint("162.159.192.1", 2408), found?.endpoint)
        assertEquals(AetherEndpoint("188.114.96.1", 894), found?.innerHop)
    }

    @Test
    fun goolWaitsForBothHopsInsteadOfTheFirstEndpoint() {
        assertNull(AetherScanner.parse(AetherProtocol.GOOL, logLine("[+] selected WireGuard endpoint 162.159.192.1:2408 (rtt 61ms)")))
        assertNull(AetherScanner.parse(AetherProtocol.GOOL, logLine("[+] using cloudflare edge 162.159.192.1:2408")))
    }

    @Test
    fun readsBothMimHopsOutOfTheReadyLine() {
        val found = AetherScanner.parse(
            AetherProtocol.MIM,
            logLine("[+] masque-in-masque ready: 162.159.192.1:443 (outer) and 188.114.96.1:443 (inner)")
        )
        assertEquals(AetherEndpoint("162.159.192.1", 443), found?.endpoint)
        assertEquals(AetherEndpoint("188.114.96.1", 443), found?.innerHop)

        val ipv6 = AetherScanner.parse(
            AetherProtocol.MIM,
            logLine("[+] masque-in-masque ready: [2606:4700:102::3]:443 (outer) and [2606:4700:103::4]:443 (inner)")
        )
        assertEquals(AetherEndpoint("2606:4700:102::3", 443), ipv6?.endpoint)
        assertEquals(AetherEndpoint("2606:4700:103::4", 443), ipv6?.innerHop)
    }

    @Test
    fun mimWaitsForThePairToCarryTrafficInsteadOfTheFirstHop() {
        assertNull(AetherScanner.parse(AetherProtocol.MIM, logLine("[+] selected MASQUE gateway 162.159.192.1:443 (rtt 84ms)")))
        assertNull(AetherScanner.parse(AetherProtocol.MIM, logLine("[*] establishing outer MASQUE tunnel to 162.159.192.1:443...")))
        assertNull(AetherScanner.parse(AetherProtocol.MIM, logLine("[+] inner MASQUE tunnel established through 188.114.96.1:443")))
        assertNull(
            AetherScanner.parse(
                AetherProtocol.MIM,
                logLine("[+] using cloudflare edge 162.159.192.1:2408 (outer) and 188.114.96.1:894 (inner)")
            )
        )
        assertNull(
            AetherScanner.parse(
                AetherProtocol.GOOL,
                logLine("[+] masque-in-masque ready: 162.159.192.1:443 (outer) and 188.114.96.1:443 (inner)")
            )
        )
    }

    @Test
    fun wireGuardOverMasqueEndsOnItsReadyLineWithTheGatewayAlone() {
        // The gateway is named first, then the tunnel comes up and the WireGuard inside it; only that ends the scan.
        assertNull(AetherScanner.parse(AetherProtocol.WG_OVER_MASQUE, logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)")))
        assertNull(AetherScanner.parse(AetherProtocol.WG_OVER_MASQUE, logLine("[+] using cloudflare edge 162.159.197.3:443")))
        val found = AetherScanner.parse(
            AetherProtocol.WG_OVER_MASQUE,
            logLine("[+] gool ready: masque 162.159.197.3:443 carries wireguard 162.159.192.1:2408")
        )
        assertEquals(AetherEndpoint("162.159.197.3", 443), found?.endpoint)
        // The WireGuard endpoint is the profile's own, which the scan kept, and no finding of its.
        assertNull(found?.innerHop)
        val ipv6 = AetherScanner.parse(
            AetherProtocol.WG_OVER_MASQUE,
            logLine("[+] gool ready: masque [2606:4700:102::3]:443 carries wireguard [2606:4700:d0::a29f:c001]:2408")
        )
        assertEquals(AetherEndpoint("2606:4700:102::3", 443), ipv6?.endpoint)
        // The core says it is ready after it has checked the exit, so the line stands on its own.
        val ruled = AetherScanner.matcher(AetherProtocol.WG_OVER_MASQUE, exitRuled = true)
        assertNull(ruled(logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)")))
        assertNull(ruled(logLine("[+] exit location DE accepted (not IR)")))
        assertEquals(
            AetherEndpoint("162.159.197.3", 443),
            ruled(logLine("[+] gool ready: masque 162.159.197.3:443 carries wireguard 162.159.192.1:2408"))?.endpoint
        )
        // Nor does another protocol take it.
        assertNull(AetherScanner.parse(AetherProtocol.GOOL, logLine("[+] gool ready: masque 162.159.197.3:443 carries wireguard 162.159.192.1:2408")))
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, logLine("[+] gool ready: masque 162.159.197.3:443 carries wireguard 162.159.192.1:2408")))
    }

    @Test
    fun withAnExitRuleTheScanEndsOnTheEndpointWhoseExitTheCoreAccepted() {
        val match = AetherScanner.matcher(AetherProtocol.MASQUE, exitRuled = true)
        assertNull(match(logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)")))
        assertNull(match(logLine("[-] exit location IR rejected (not IR,RU)")))
        // The refused gateway is forgotten; a stray acceptance names nothing.
        assertNull(match(logLine("[+] exit location DE accepted (not IR,RU)")))
        assertNull(match(logLine("[+] selected MASQUE gateway 188.114.96.1:443 (rtt 90ms)")))
        assertEquals(AetherEndpoint("188.114.96.1", 443), match(logLine("[+] exit location DE accepted (not IR,RU)"))?.endpoint)

        val hops = AetherScanner.matcher(AetherProtocol.GOOL, exitRuled = true)
        assertNull(hops(logLine("[+] using cloudflare edge 162.159.192.1:2408 (outer) and 188.114.96.1:894 (inner)")))
        assertEquals(AetherEndpoint("188.114.96.1", 894), hops(logLine("[+] exit location SE accepted (DE,SE)"))?.innerHop)
    }

    @Test
    fun withoutAnExitRuleTheEndpointLineEndsTheScanAndMasqueInMasqueNeedsNoWait() {
        val plain = AetherScanner.matcher(AetherProtocol.MASQUE, exitRuled = false)
        assertEquals(AetherEndpoint("162.159.197.3", 443), plain(logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)"))?.endpoint)
        // The core names the masque-in-masque hops only after it has checked the exit, so the line stands on its own.
        val mim = AetherScanner.matcher(AetherProtocol.MIM, exitRuled = true)
        assertNull(mim(logLine("[+] exit location DE accepted (not IR)")))
        assertEquals(
            AetherEndpoint("162.159.192.1", 443),
            mim(logLine("[+] masque-in-masque ready: 162.159.192.1:443 (outer) and 188.114.96.1:443 (inner)"))?.endpoint
        )
    }

    @Test
    fun eachProtocolOnlyReadsItsOwnResult() {
        val masque = logLine("[+] selected MASQUE gateway 162.159.197.3:443 (rtt 84ms)")
        val wireguard = logLine("[+] selected WireGuard endpoint 162.159.192.1:894 (rtt 61ms)")
        assertNull(AetherScanner.parse(AetherProtocol.WIREGUARD, masque))
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, wireguard))
    }

    @Test
    fun aLineThatNamesNoUsableEndpointYieldsNothing() {
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, logLine("[+] selected protocol: MASQUE")))
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, logLine("[*] hunting for a working MASQUE gateway")))
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, logLine("[+] selected MASQUE gateway 162.159.197.3 (rtt 84ms)")))
        assertNull(AetherScanner.parse(AetherProtocol.MASQUE, ""))
        assertNull(
            AetherScanner.parse(
                AetherProtocol.GOOL,
                logLine("[+] using cloudflare edge 162.159.192.1:2408 (outer) and 188.114.96.1 (inner)")
            )
        )
    }
}
