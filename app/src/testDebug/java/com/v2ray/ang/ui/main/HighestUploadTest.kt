package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class HighestUploadTest {
    private val source = ProfileItem(configType = EConfigType.VLESS, server = "old",
        subscriptionId = com.v2ray.ang.handler.publicGlobalGroupId("shared-decoy222"),
        sni = "tls.example.test", dialMode = "Decoy222.strict.auto.test.example.test")

    @Test fun resolvesOnceAndPreservesTls() = runBlocking {
        var calls = 0
        val rows = HighestUpload.group(listOf(source, source.copy())) {
            assertEquals("test.example.test", it)
            calls++
            arrayOf("192.0.2.1", "192.0.2.2", "192.0.2.2", "127.0.0.1").map { ip -> InetAddress.getByName(ip) }.toTypedArray()
        }
        assertEquals(1, calls)
        assertEquals(listOf("192.0.2.1", "192.0.2.2", "192.0.2.1", "192.0.2.2"), rows.map { it.profile.server })
        assertTrue(rows.all { it.profile.sni == source.sni && it.profile.dialMode == source.dialMode })
        assertEquals("old", source.server)
    }

    @Test fun skipsInvalidAndDnsFailure() = runBlocking {
        assertNull(HighestUpload.domain(source.copy(dialMode = "Decoy222.auto.bad..name")))
        assertNull(HighestUpload.domain(source.copy(dialMode = null)))
        assertNull(HighestUpload.domain(source.copy(subscriptionId = "manual~shared-decoy222")))
        assertTrue(HighestUpload.isPanelAll("_andromeda_pro_2~shared-decoy222"))
        assertTrue(HighestUpload.group(listOf(source)) { throw UnknownHostException() }.single().error.isNotBlank())
    }

    @Test fun choosesMedianSpeedOverPing() {
        val fast = LabRow("fast", listOf(LabSample(500, 0, 100, 8.0)), 2, "")
        val slow = LabRow("slow", listOf(LabSample(1, 0, 100, 5.0)), 1, "")
        assertEquals(fast, listOf(slow, fast).sortedWith(HighestUpload.order).first())
    }

    @Test fun traceSeparatesRoutesAndUsesOneClock() {
        var time = 10L
        val lines = mutableListOf<String>()
        val trace = LabTrace({ lines.add(it) }, { time })
        time = 20
        val write = trace.route(3, 2)
        time = 45
        write("start")
        assertTrue(lines.single().endsWith("elapsed_ms=35 route=3 repeat=2 route_ms=25 start"))
    }

    @Test fun dnsAndFailureLogsOmitSecrets() = runBlocking {
        val lines = mutableListOf<String>()
        val error = UnknownHostException("secret.example.test timeout")
        HighestUpload.group(listOf(source, source.copy()), { lines.add(it) }) { throw error }
        assertTrue(lines.any { "failure=UnknownHostException: timeout" in it })
        assertTrue(lines.any { "cached=true" in it })
        assertFalse(lines.any { "example.test" in it })
    }

    @Test fun panelValuesAreBounded() {
        val plan = LabPlan.from(mapOf("configLabKiB" to "64", "configLabHours" to "0", "configLabEnabled" to "false",
            "configLabRepeats" to "2", "configLabTimeout" to "16", "configLabUploadUrl" to "http://example.test/"))
        assertFalse(plan.enabled)
        assertEquals(12,plan.hours)
        assertEquals(64,plan.options.kib)
        assertEquals(16,plan.options.upload)
        assertEquals(2,plan.options.repeats)
        assertTrue(plan.options.uploadUrl.startsWith("https://"))
    }

    @Test fun winnerSurvivesReimportButNotCredentialChange() {
        val p = source.copy(network="xhttp",serverPort="2096",security="tls")
        val item = com.v2ray.ang.dto.entities.ServersCache("new-id",p)
        val picks = listOf(UploadPick(LabSelection.identity(p.copy(server="other",remarks="other")), "192.0.2.2", 4.0,1))
        val winner = LabSelection.match(listOf(item),picks).single()
        assertEquals("new-id",winner.guid)
        assertEquals("192.0.2.2",winner.profile.server)
        assertEquals("old",p.server)
        assertTrue(LabSelection.match(listOf(item.copy(profile=p.copy(password="changed"))),picks).isEmpty())
    }
}
