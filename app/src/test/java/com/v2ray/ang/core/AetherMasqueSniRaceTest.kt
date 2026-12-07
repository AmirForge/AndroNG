package com.v2ray.ang.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherMasqueSniRaceTest {
    @Test
    fun `first successful tunneled request wins and stops the pending probe`() = runTest {
        var stopped = false
        val winner = AetherMasqueSniRace.firstPassing(listOf("slow", "unreachable", "passing")) { name ->
            when (name) {
                "slow" -> try {
                    delay(5_000)
                    true
                } finally {
                    stopped = true
                }
                "unreachable" -> false
                else -> {
                    delay(400)
                    true
                }
            }
        }
        assertEquals("passing", winner)
        assertTrue(stopped)
    }

    @Test
    fun `no responding name produces no winner`() = runTest {
        assertNull(AetherMasqueSniRace.firstPassing(listOf("one", "two")) { false })
    }

    @Test
    fun `additional names refill three concurrent probes`() = runTest {
        var active = 0
        var maximum = 0
        val winner = AetherMasqueSniRace.firstPassing((1..100).toList()) {
            active++
            maximum = maxOf(maximum, active)
            try {
                delay(100)
                it == 37
            } finally {
                active--
            }
        }
        assertEquals(37, winner)
        assertEquals(3, maximum)
        assertEquals(0, active)
    }
}
