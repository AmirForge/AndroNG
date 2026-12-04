package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AetherNetworkIdentityProviderTest {
    @Test
    fun `keeps ASN and ISP from a direct lookup`() {
        val result = AetherNetworkIdentityProvider.parse(
            """{"ip":"192.0.2.10","asn":44244,"isp":"MTN Irancell","asn_organization":"Registration name"}""",
        )
        assertEquals(AetherNetworkIdentity(44244, "MTN Irancell"), result)
    }

    @Test
    fun `falls back to organization and strips controls`() {
        val result = AetherNetworkIdentityProvider.parse(
            """{"asn":"4294967295","isp":null,"asn_organization":"  Example\u202e ISP  "}""",
        )
        assertEquals(AetherNetworkIdentity(4_294_967_295L, "Example ISP"), result)
        assertEquals(AetherNetworkIdentity(42, null), AetherNetworkIdentityProvider.parse("""{"asn":42,"isp":true}"""))
    }

    @Test
    fun `invalid and absent ASNs do not identify a network`() {
        for (invalid in listOf("null", "{}", """{"asn":0}""", """{"asn":4294967296}""", """{"asn":"other"}""")) {
            assertNull(AetherNetworkIdentityProvider.parse(invalid))
        }
    }
}
