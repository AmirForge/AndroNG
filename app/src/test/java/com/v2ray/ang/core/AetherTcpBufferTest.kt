package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherTcpBufferTest {
    @Test
    fun acceptsBlankAutomaticAndValuesSupportedByTheCore() {
        listOf("", "  ", "0", "16", " 4096 ", "65536").forEach {
            assertTrue(AetherTcpBuffer.isValidInput(it), it)
        }
        assertEquals(2_097_152, AetherTcpBuffer.bytes(AppConfig.DEFAULT_AETHER_TCP_RECEIVE_BUFFER_KIB))
        assertEquals(1_048_576, AetherTcpBuffer.bytes(AppConfig.DEFAULT_AETHER_TCP_SEND_BUFFER_KIB))
        assertEquals(67_108_864, AetherTcpBuffer.bytes(65_536))
        assertNull(AetherTcpBuffer.bytes(null))
        assertNull(AetherTcpBuffer.bytes(0))
    }

    @Test
    fun rejectsInvalidOrUnsupportedValues() {
        listOf("-1", "1", "15", "65537", "1.5", "abc", "999999999999").forEach {
            assertFalse(AetherTcpBuffer.isValidInput(it), it)
        }
        assertNull(AetherTcpBuffer.bytes(65_537))
    }
}
