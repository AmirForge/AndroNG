package com.v2ray.ang.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VpnTrafficPacerTest {
    @Test
    fun `packets from multiple downloads share the same five megabit budget`() {
        val download = VpnTrafficPacer(5, 0)
        var now = 0L
        repeat(1_000) {
            val wait = download.waitNanos(1_250, now)
            now += wait
            assertEquals(0L, download.waitNanos(1_250, now))
        }
        assertEquals(2_000_000_000L, now)
    }

    @Test
    fun `zero passes packets immediately and the other direction stays limited`() {
        val download = VpnTrafficPacer(0, 0)
        val upload = VpnTrafficPacer(2, 0)
        assertEquals(0L, download.waitNanos(1_500, 0))
        assertEquals(6_000_000L, upload.waitNanos(1_500, 0))
        assertEquals(0L, upload.waitNanos(1_500, 6_000_000L))
    }

    @Test
    fun `an idle connection accumulates only a small burst`() {
        val pace = VpnTrafficPacer(5, 0)
        val now = 60_000_000_000L
        repeat(3) { assertEquals(0L, pace.waitNanos(1_000, now)) }
        assertTrue(pace.waitNanos(1_000, now) > 0)
    }
}
