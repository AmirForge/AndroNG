package com.v2ray.ang.core

import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.AetherScanMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

class AetherRouteRefreshTest {
    @Test
    fun `scheduled preparation cannot start the switch before the displayed time`() {
        val due = Instant.parse("2026-12-07T08:45:00Z").toEpochMilli()
        assertEquals(false, AetherRouteRefresh.scheduledSwitchDue(due, due - 60_000))
        assertEquals(false, AetherRouteRefresh.scheduledSwitchDue(due, due - 1))
        assertEquals(true, AetherRouteRefresh.scheduledSwitchDue(due, due))
        assertEquals(true, AetherRouteRefresh.scheduledSwitchDue(due, due + 1_500))
        assertEquals(false, AetherRouteRefresh.scheduledSwitchDue(due, due + 1_501))
    }

    @Test
    fun `a scored alternative is preferred even when it does not beat the current route`() {
        val speed = AetherSpeedSettings()
        val current = AetherSpeedSample(pingMs = 100, connectionMs = 800, downloadMbps = 5.0)
        val slower = current.copy(downloadMbps = 2.0)
        val faster = current.copy(downloadMbps = 8.0)
        val unscored = current.copy(downloadMbps = null)
        assertEquals(faster, AetherRouteRefresh.pickNewScoredRoute(speed, current, listOf(slower, faster, unscored)) { it })
        assertEquals(slower, AetherRouteRefresh.pickNewScoredRoute(speed, current, listOf(slower, unscored)) { it })
        assertEquals(null, AetherRouteRefresh.pickNewScoredRoute(speed, current, listOf(unscored)) { it })
    }
    @Test
    fun `checkbox selects the scan family and excludes cached routes from the other family`() {
        val ipv4 = ProfileItem.create(EConfigType.AETHER).copy(aetherIpVersion = "v4")
        assertEquals("v6", AetherRouteRefresh.forEndpointScan(ipv4, true).aetherIpVersion)
        for (family in AetherIpVersion.entries) {
            val configured = ipv4.copy(aetherIpVersion = family.type)
            assertEquals(configured, AetherRouteRefresh.forEndpointScan(configured, false))
            assertEquals("v6", AetherRouteRefresh.forEndpointScan(configured, true).aetherIpVersion)
            val fresh = AetherCoreManager.freshScanArguments(listOf("--ip", family.type), false)
            assertEquals(family.type, AetherCoreManager.valueAfter(fresh, "--ip"))
        }
        val route = AetherScanResult(AetherEndpoint("2001:db8::1", 443))
        with(AetherRouteRefresh.Companion) {
            assertEquals(true, route.matchesEndpointFamily(AetherIpVersion.V6))
            assertEquals(false, route.matchesEndpointFamily(AetherIpVersion.V4))
            assertEquals(false, route.copy(innerHop = AetherEndpoint("192.0.2.1", 443)).matchesEndpointFamily(AetherIpVersion.V6))
            assertEquals(false, route.copy(endpoint = AetherEndpoint("192.0.2.1", 443)).matchesEndpointFamily(AetherIpVersion.V6))
            val v4Route = route.copy(endpoint = AetherEndpoint("192.0.2.1", 443))
            assertEquals(true, v4Route.matchesEndpointFamily(AetherIpVersion.V4))
            assertEquals(true, v4Route.matchesEndpointFamily(AetherIpVersion.DUAL))
            assertEquals(true, route.matchesEndpointFamily(AetherIpVersion.DUAL))
            assertEquals(false, v4Route.copy(innerHop = route.endpoint).matchesEndpointFamily(AetherIpVersion.V4))
        }
    }

    @Test
    fun `shared scheduled route keeps the destination protocol transport and ip family compatible`() {
        val source = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherTransport = "h2")
        val target = source.copy(subscriptionId = "_andromeda_free", aetherIpVersion = "v4")
        val route = AetherScanResult(AetherEndpoint("192.0.2.1", 443), transport = AetherTransport.HTTP2)
        assertEquals(true, AetherRouteRefresh.canShareEndpoint(source, target, route))
        assertEquals(false, AetherRouteRefresh.canShareEndpoint(source, target.copy(aetherTransport = "h3"), route))
        assertEquals(true, AetherRouteRefresh.canShareEndpoint(source, target.copy(aetherExitNode = "another exit"), route))
        assertEquals(false, AetherRouteRefresh.canShareEndpoint(source, target.copy(configType = EConfigType.VLESS), route))
        assertEquals(false, AetherRouteRefresh.canShareEndpoint(source, target, route.copy(endpoint = AetherEndpoint("2001:db8::1", 443))))
    }

    @Test
    fun `debug temporarily overrides the quarter hour grid at the chosen minute`() {
        val zone = ZoneId.of("Asia/Tehran")
        val now = Instant.parse("2026-12-03T13:55:20Z").toEpochMilli()
        val due = Instant.parse("2026-12-03T13:56:00Z").toEpochMilli()
        assertEquals(due, AetherRouteRefresh.nextDebugTime(17, 26, now, zone))
        assertEquals(null, AetherRouteRefresh.nextDebugTime(17, 26, due - 10_000L, zone))
        val encoded = "15:${now - 60_000L}:false:$due"
        val debug = AetherRouteRefresh.decode(encoded, zone, includeDebugTime = true)
        val release = AetherRouteRefresh.decode(encoded, zone)
        assertEquals(due, debug.nextDue(now, zone))
        assertEquals(Instant.parse("2026-12-03T14:00:00Z").toEpochMilli(), release.nextDue(now, zone))
        assertEquals(release.nextDue(due + 1, zone), debug.nextDue(due + 1, zone))
    }

    @Test
    fun `notification scan and switch share the original deadline`() {
        val requestedAt = 10_000L
        val deadline = requestedAt + AetherSpeedSettings.superTurbo.cycleTimeoutMs
        assertEquals(15_000L, AetherRouteRefresh.notificationTimeLeftMs(deadline, requestedAt))
        assertEquals(11_000L, AetherRouteRefresh.notificationTimeLeftMs(deadline, 14_000L))
        assertEquals(4_000L, AetherRouteRefresh.notificationTimeLeftMs(deadline, 21_000L))
        assertEquals(0L, AetherRouteRefresh.notificationTimeLeftMs(deadline, 26_000L))
    }

    @Test
    fun `longer cycles start earlier and use the time available before the scheduled switch`() {
        assertEquals(90_000L, AetherRouteRefresh.preparationLeadMs(30_000))
        assertEquals(192_000L, AetherRouteRefresh.preparationLeadMs(180_000))
        assertEquals(Long.MAX_VALUE, AetherRouteRefresh.preparationLeadMs(Long.MAX_VALUE))
        assertEquals(180_000L, AetherRouteRefresh.scheduledBudgetMs(180_000, 195_000))
        assertEquals(88_000L, AetherRouteRefresh.scheduledBudgetMs(180_000, 100_000))
        assertEquals(0L, AetherRouteRefresh.scheduledBudgetMs(180_000, 10_000))
    }

    @Test
    fun `refills with small batches until five distinct routes pass`() = runTest {
        val batches = mutableListOf<Pair<AetherScanMode, Int>>()
        val tested = mutableListOf<Int>()
        val successful = setOf(1, 2, 8, 10, 11)
        var next = 0
        val end = AetherRouteRefresh.runCandidateCycle(5, AetherSpeedSettings(), mutableSetOf(), { true },
            scan = { mode, count, _, _ ->
                batches += mode to count
                List(count) { AetherScanResult(AetherEndpoint("192.0.2.${++next}", 443)) to false }
            },
            test = { route, _ ->
                val id = route.endpoint.host.substringAfterLast('.').toInt()
                tested += id
                id in successful
            })
        assertEquals("target_reached", end)
        assertEquals(listOf(5, 2, 2, 2), batches.map { it.second })
        assertEquals(AetherScanMode.IRONCLAD, batches.first().first)
        assertEquals(listOf(AetherScanMode.TURBO), batches.drop(1).map { it.first }.distinct())
        assertEquals((1..11).toList(), tested)
    }

    @Test
    fun `prefetch scans ahead while downloads are tested in order`() = runTest {
        val known = AetherScanResult(AetherEndpoint("192.0.2.1", 443))
        val fresh = AetherScanResult(AetherEndpoint("192.0.2.2", 443))
        val events = mutableListOf<String>()
        val speed = AetherSpeedSettings(lab = AetherSpeedSettings.Lab(queue = "prefetch"))
        val end = AetherRouteRefresh.runCandidateCycle(2, speed, mutableSetOf(), { true },
            scan = { _, _, _, initial ->
                if (initial) events += "discover"
                listOf(fresh to false)
            },
            test = { route, _ ->
                events += "start ${route.endpoint.host}"
                delay(500)
                events += "end ${route.endpoint.host}"
                true
            },
            remembered = listOf(known),
        )
        assertEquals("target_reached", end)
        assertEquals(listOf("start 192.0.2.1", "discover", "end 192.0.2.1", "start 192.0.2.2", "end 192.0.2.2"), events)
    }

    @Test
    fun `a verified active route counts as one of the five total routes`() = runTest {
        val batches = mutableListOf<Int>()
        var address = 0
        var tested = 0
        val end = AetherRouteRefresh.runCandidateCycle(5, AetherSpeedSettings(), mutableSetOf(), { true },
            scan = { _, count, _, _ ->
                batches += count
                List(count) { AetherScanResult(AetherEndpoint("192.0.2.${++address}", 443)) to false }
            },
            test = { _, _ -> ++tested != 1 },
            alreadyPassed = 1,
        )
        assertEquals("target_reached", end)
        assertEquals(listOf(4, 1), batches)
        assertEquals(5, tested)
    }

    @Test
    fun `deadline leaves the caller with results measured so far`() = runTest {
        val results = mutableListOf<AetherScanResult>()
        var next = 0
        val speed = AetherSpeedSettings(cycleTimeoutSeconds = 5)
        withTimeoutOrNull(speed.cycleTimeoutMs) {
            AetherRouteRefresh.runCandidateCycle(5, speed, mutableSetOf(), { true },
                scan = { _, count, _, _ ->
                    List(count) { AetherScanResult(AetherEndpoint("192.0.2.${++next}", 443)) to false }
                },
                test = { route, _ ->
                    delay(2_000L)
                    results += route
                    true
                })
        }
        assertEquals(2, results.size)
    }

    @Test
    fun `an unset schedule refreshes at the next local hour`() {
        val zone = ZoneId.of("Asia/Tehran")
        val schedule = AetherRouteRefresh.decode(null, zone)
        val now = Instant.parse("2026-12-01T08:35:00Z").toEpochMilli()
        val nextHour = Instant.parse("2026-12-01T09:30:00Z").toEpochMilli()
        assertEquals(true, schedule.enabled)
        assertEquals(60, schedule.intervalMinutes)
        assertEquals(nextHour, schedule.nextDue(now, zone))
        assertEquals(15, AetherRouteRefresh.decode("15:1000:false").intervalMinutes)
    }

    @Test
    fun `previously saved switches and intervals still take precedence`() {
        val schedule = AetherRouteRefresh.decode("45:0:true")
        assertEquals(AetherRouteRefresh(intervalMinutes = 45, anchorMs = 0L, ipv6Only = true), schedule)
    }

    @Test
    fun `the isolated scan does not inherit the live Xray exit`() {
        val arguments = listOf("--protocol", "masque", "--upstream", "socks5://127.0.0.1:10808", "--h2")
        assertEquals(listOf("--protocol", "masque", "--h2"), AetherCoreManager.standaloneArguments(arguments, null))
    }

    @Test
    fun `enabling refresh at 12 05 schedules 12 15 then 12 30`() {
        val zone = ZoneId.of("Asia/Tehran")
        val start = Instant.parse("2026-11-30T08:35:27Z").toEpochMilli()
        val first = Instant.parse("2026-11-30T08:45:00Z").toEpochMilli()
        val second = Instant.parse("2026-11-30T09:00:00Z").toEpochMilli()
        val schedule = AetherRouteRefresh(intervalMinutes = 15, anchorMs = start)
        assertEquals(first, schedule.nextDue(start, zone))
        assertEquals(first, schedule.nextDue(first - AetherRouteRefresh.PREPARE_AHEAD_MS, zone))
        assertEquals(second, schedule.nextDue(first, zone))
        assertEquals(second, schedule.nextDue(first + 2_000L, zone))
    }

    @Test
    fun `longer intervals keep their cadence across midnight`() {
        val zone = ZoneId.of("Asia/Tehran")
        val start = Instant.parse("2026-11-30T19:58:30Z").toEpochMilli()
        val first = Instant.parse("2026-11-30T21:00:00Z").toEpochMilli()
        val second = Instant.parse("2026-11-30T22:15:00Z").toEpochMilli()
        val schedule = AetherRouteRefresh(intervalMinutes = 75, anchorMs = start)
        assertEquals(first, schedule.nextDue(start, zone))
        assertEquals(second, schedule.nextDue(first, zone))
    }
}
