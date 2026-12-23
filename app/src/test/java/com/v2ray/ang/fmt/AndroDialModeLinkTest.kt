package com.v2ray.ang.fmt

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AndroDialModeLinkTest {
    @Test
    fun `ordinary Andro links retain Dial Mode without triggering Aether setup`() {
        val uri = "vless://test@192.0.2.1:443?type=ws&dialMode=oob.0#Test"
        val link = AetherSetupLink.wrapProfile(uri)
        assertTrue(link.startsWith("andro://"))
        assertEquals(uri, AetherSetupLink.unwrapProfile(link))
        assertEquals(emptyList<String>() to link, AetherSetupLink.splitImport(link))
        assertEquals("oob.0", VlessFmt.parse(AetherSetupLink.unwrapProfile(link)!!)?.dialMode)
    }
}
