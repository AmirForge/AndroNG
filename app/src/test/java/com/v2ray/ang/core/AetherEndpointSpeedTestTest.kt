package com.v2ray.ang.core

import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AetherEndpointSpeedTestTest {
    @Test
    fun `legacy lab settings still decode and speed requests use Cloudflare`() {
        val settings = AetherSpeedSettings().copy(lab = AetherSpeedSettings.Lab(
            source = "worker_http", download = "https://example.test:8443/download?size={bytes}",
            mask = AppConfig.AETHER_DEFAULT_FINAL_MASK, queue = "prefetch",
        ))
        assertEquals(settings, AetherSpeedSettings.decode(settings.encode()))
        assertEquals("https://speed.cloudflare.com/__down?bytes=500000", AetherEndpointSpeedTest.testUrl("download", 500000))
        assertEquals("https://speed.cloudflare.com/__up?bytes=50000", AetherEndpointSpeedTest.testUrl("upload", 50000))
        assertEquals(AppConfig.DELAY_TEST_URL_CLOUDFLARE, AetherEndpointSpeedTest.testUrl("ping"))
        assertNull(settings.withValue(AetherSpeedSettings.Field.MASK, "[]"))
        assertNull(settings.withValue(AetherSpeedSettings.Field.PING_URL, "file:///data/example"))
    }

    @Test
    fun `the optional test mask is applied on the candidate underlay`() {
        val outrole = OutboundBean(protocol = "socks",
            settings = OutboundBean.OutSettingsBean(address = "proxy.example", port = 443))
        val configuration = requireNotNull(AetherEndpointSpeedTest.outroleConfiguration(
            outrole, 7575, AppConfig.AETHER_DEFAULT_FINAL_MASK, 7576, 7577,
        ))
        val json = JsonParser.parseString(configuration).asJsonObject
        val outbounds = json.getAsJsonArray("outbounds")
        val masked = outbounds[2].asJsonObject
        assertEquals("freedom", masked["protocol"].asString)
        assertEquals(JsonParser.parseString(AppConfig.AETHER_DEFAULT_FINAL_MASK),
            masked.getAsJsonObject("streamSettings")["finalmask"])
        assertFalse(outbounds[0].asJsonObject.getAsJsonObject("streamSettings").has("finalmask"))
        assertEquals(2, json.getAsJsonArray("inbounds").size())
    }

    @Test
    fun `outrole dials through the candidate listener without a final mask`() {
        val mask = JsonParser.parseString("""{"tcp":[{"type":"merge"}]}""").asJsonObject
        val outrole = OutboundBean(
            tag = "profile", protocol = "socks",
            settings = OutboundBean.OutSettingsBean(address = "proxy.example", port = 443),
            streamSettings = OutboundBean.StreamSettingsBean(
                finalmask = mask,
                sockopt = OutboundBean.StreamSettingsBean.SockoptBean(dialerProxy = "old-outbound"),
            ),
        )
        val content = requireNotNull(AetherEndpointSpeedTest.outroleConfiguration(outrole, 7575))
        val config = JsonParser.parseString(content).asJsonObject
        val outbounds = config.getAsJsonArray("outbounds")
        val exit = outbounds[0].asJsonObject
        val tunnel = outbounds[1].asJsonObject
        val stream = exit.getAsJsonObject("streamSettings")

        assertEquals(2, outbounds.size())
        assertEquals(AppConfig.TAG_EXIT_NODE, exit["tag"].asString)
        assertEquals("proxy.example", exit.getAsJsonObject("settings")["address"].asString)
        assertEquals(tunnel["tag"].asString, stream.getAsJsonObject("sockopt")["dialerProxy"].asString)
        assertFalse(stream.has("finalmask"))
        assertEquals("socks", tunnel["protocol"].asString)
        assertEquals(AppConfig.LOOPBACK, tunnel.getAsJsonObject("settings")["address"].asString)
        assertEquals(7575, tunnel.getAsJsonObject("settings")["port"].asInt)
        assertEquals("profile", outrole.tag)
        assertEquals("old-outbound", outrole.streamSettings?.sockopt?.dialerProxy)
        assertNotNull(outrole.streamSettings?.finalmask)
    }

    @Test
    fun `Aether profile and WARP key defaults keep the merge mask`() {
        assertEquals(AppConfig.AETHER_DEFAULT_FINAL_MASK, ProfileItem.create(EConfigType.AETHER).finalMask)
        assertEquals(AppConfig.AETHER_DEFAULT_FINAL_MASK, AetherKeysSettings().exit.finalMask)
    }
}
