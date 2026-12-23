package com.v2ray.ang.handler

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoyDailyUsageTest {
    @Test
    fun onlyAPositiveLimitCanBeReached() {
        assertFalse(DecoyDailyUsage(day = 1, used = 100, limit = 0).reached)
        assertFalse(DecoyDailyUsage(day = 1, used = 99, limit = 100).reached)
        assertTrue(DecoyDailyUsage(day = 1, used = 100, limit = 100).reached)
        assertTrue(DecoyDailyUsage(day = 1, used = 101, limit = 100).reached)
    }
}
