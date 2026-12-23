package com.v2ray.ang.core

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherSessionRelayTest {
    @Test
    fun stallNeedsOutstandingTrafficAndResetsOnRead() {
        val flow = RouteSafety.Flow()
        assertFalse(flow.stalled(9000))
        flow.sent(100)
        flow.sent(2500)
        assertFalse(flow.stalled(3099))
        assertTrue(flow.unanswered(3100))
        flow.received(3200)
        assertFalse(flow.stalled(3300))
        flow.sent(4000)
        assertTrue(flow.stalled(7000))
        assertFalse(flow.unanswered(7000))
        assertFalse(flow.stalled(13000))
    }

    @Test
    fun tlsTrendResetsAfterRecoveryOrNetworkChange() {
        val trend = RouteSafety.TlsTrend()
        assertFalse(trend.observe(500))
        assertFalse(trend.observe(1000))
        assertTrue(trend.observe(1800))
        assertFalse(trend.observe(700))
        trend.reset()
        assertFalse(trend.observe(2000))
    }

    @Test
    fun keepsAnOpenConnectionOnTheOldRouteAndDrainsAfterItCloses() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val drained = CountDownLatch(1)
        ServerSocket(0, 1, loopback).use { old ->
            ServerSocket(0, 1, loopback).use { replacement ->
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                thread(isDaemon = true) { respond(old, 1) }
                thread(isDaemon = true) { respond(replacement, 2) }
                AetherSessionRelay(port, old.localPort, drained::countDown).use { relay ->
                    Socket(loopback, port).use { existing ->
                        existing.soTimeout = 2_000
                        assertEquals(1, exchange(existing))
                        val details = requireNotNull(relay.switchTo(replacement.localPort, reason = "radar_manual") {})
                        assertTrue("previous_port=${old.localPort} new_port=${replacement.localPort}" in details)
                        assertTrue("previous_connections=1 reason=radar_manual close_requested=false close_executed=false" in details)
                        Socket(loopback, port).use { fresh ->
                            fresh.soTimeout = 2_000
                            assertEquals(2, exchange(fresh))
                        }
                        assertEquals(1, exchange(existing))
                        assertFalse(drained.await(50, TimeUnit.MILLISECONDS))
                    }
                    assertTrue(drained.await(2, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test
    fun trialRejectsStaleDecisionsAndRestoresOldListener() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val retired = CountDownLatch(1)
        ServerSocket(0, 2, loopback).use { old ->
            ServerSocket(0, 1, loopback).use { replacement ->
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                thread(isDaemon = true) { respond(old, 1) }
                thread(isDaemon = true) { respond(replacement, 2) }
                AetherSessionRelay(port, old.localPort) {}.use { relay ->
                    assertTrue(relay.begin(replacement.localPort, retired::countDown))
                    assertFalse(relay.receivedOnTrial(replacement.localPort))
                    assertFalse(relay.begin(old.localPort) {})
                    assertFalse(relay.rollback(old.localPort))
                    Socket(loopback, port).use { client ->
                        client.soTimeout = 2_000
                        assertEquals(2, exchange(client))
                        assertFalse(relay.receivedOnTrial(replacement.localPort))
                        repeat(32) { assertEquals(2, exchange(client)) }
                        assertTrue(relay.receivedOnTrial(replacement.localPort))
                        assertTrue(relay.rollback(replacement.localPort))
                    }
                    assertTrue(retired.await(2, TimeUnit.SECONDS))
                    assertFalse(relay.rollback(replacement.localPort))
                    Socket(loopback, port).use { client ->
                        client.soTimeout = 2_000
                        assertEquals(1, exchange(client))
                    }
                }
            }
        }
    }

    @Test
    fun repeatedTrialsHaveOneOwnerAndOneRetirement() {
        val port = ServerSocket(0).use { it.localPort }
        val count = java.util.concurrent.atomic.AtomicInteger()
        AetherSessionRelay(port, 1) {}.use { relay ->
            repeat(500) {
                assertTrue(relay.begin(2) { count.incrementAndGet() })
                assertFalse(relay.rollback(3))
                assertTrue(relay.rollback(2))
            }
            assertEquals(500, count.get())
            assertTrue(relay.begin(3) {})
            requireNotNull(relay.switchTo(3, reason = "test") {})
            assertFalse(relay.rollback(3))
        }
    }

    @Test
    fun failedRoutesBackOffWithoutPenalizingAnotherNetwork() {
        val key = "test-A"
        var now = 1L
        for (wait in listOf(120_000L, 600_000L, 1_800_000L)) {
            RouteSafety.record(key, false, now)
            assertTrue(RouteSafety.available("test-B", now))
            assertFalse(RouteSafety.available(key, now + wait - 1))
            now += wait
            assertTrue(RouteSafety.available(key, now))
        }
        RouteSafety.record(key, true, now)
        assertTrue(RouteSafety.available(key, now))
        assertEquals(20_000L, RouteSafety.interval(20_001, 0, 0))
        assertEquals(5_000L, RouteSafety.interval(20_001, 20_000, 19_999))
        assertEquals(2_000L, RouteSafety.interval(20_001, 20_000, 10_000))
    }

    private fun respond(server: ServerSocket, marker: Int) {
        server.accept().use { socket ->
            while (socket.getInputStream().read() >= 0) socket.getOutputStream().write(marker)
        }
    }

    @Test
    fun closesFailedConnectionsWithoutClosingTheRelayListener() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { old ->
            ServerSocket(0, 1, loopback).use { replacement ->
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                thread(isDaemon = true) { respond(old, 1) }
                thread(isDaemon = true) { respond(replacement, 2) }
                AetherSessionRelay(port, old.localPort) {}.use { relay ->
                    Socket(loopback, port).use { existing ->
                        existing.soTimeout = 2_000
                        assertEquals(1, exchange(existing))
                        val details = requireNotNull(
                            relay.switchTo(replacement.localPort, closeFailedConnections = true, reason = "tunnel_recovery") {},
                        )
                        assertTrue("previous_connections=1 reason=tunnel_recovery close_requested=true close_executed=true" in details)
                        assertEquals(-1, existing.getInputStream().read())
                        Socket(loopback, port).use { fresh ->
                            fresh.soTimeout = 2_000
                            assertEquals(2, exchange(fresh))
                        }
                    }
                }
            }
        }
    }

    private fun exchange(socket: Socket): Int {
        socket.getOutputStream().write(0)
        return socket.getInputStream().read()
    }

    @Test
    fun closesOnlyTheSupersededDrainOnAnotherSwitch() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { first ->
            ServerSocket(0, 1, loopback).use { second ->
                ServerSocket(0, 1, loopback).use { third ->
                    val port = ServerSocket(0, 1, loopback).use { it.localPort }
                    thread(isDaemon = true) { respond(first, 1) }
                    thread(isDaemon = true) { respond(second, 2) }
                    thread(isDaemon = true) { respond(third, 3) }
                    AetherSessionRelay(port, first.localPort) {}.use { relay ->
                        Socket(loopback, port).use { firstClient ->
                            firstClient.soTimeout = 2_000
                            assertEquals(1, exchange(firstClient))
                            val details = requireNotNull(relay.switchTo(second.localPort, reason = "test", manageDrain = true) {})
                            assertTrue("close_mode=drain drain_cap_s=120" in details)
                            Socket(loopback, port).use { secondClient ->
                                secondClient.soTimeout = 2_000
                                assertEquals(2, exchange(secondClient))
                                requireNotNull(relay.switchTo(third.localPort, reason = "test", manageDrain = true) {})
                                assertEquals(-1, firstClient.getInputStream().read())
                                assertEquals(2, exchange(secondClient))
                                Socket(loopback, port).use { thirdClient ->
                                    thirdClient.soTimeout = 2_000
                                    assertEquals(3, exchange(thirdClient))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
