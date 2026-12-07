package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.dto.ConnectedProfile
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.ui.main.MainUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManagedConnectionPolicyTest {
    private fun policy(settings: Map<String, String>) =
        ManagedConnectionPolicy("1.2", settings, testId = 2, settledTestId = 0, receivedAt = 123_000, result = "received")

    @Test
    fun `automatic scan overrides do not change manual scan defaults`() {
        val policy = policy(mapOf(
            "downloadKb" to "250", "autoDownloadKb" to "350", "autoEndpointCount" to "4",
            "cardEndpointCount" to "1", "autoIpv6Only" to "true",
        ))
        val base = policy.speed(AetherSpeedSettings())
        assertEquals(250L, base.downloadKb)
        assertEquals(350L, policy.speed(base, "auto").downloadKb)
        assertEquals(4, policy.endpointCount("auto"))
        assertEquals(1, policy.endpointCount("card"))
        assertFalse(policy.schedule(AetherRouteRefresh()).ipv6Only)
        assertTrue(this.policy(mapOf("autoIpv6Only" to "false")).schedule(AetherRouteRefresh(ipv6Only = true)).ipv6Only)
    }

    @Test
    fun `managed values apply only to fields published by the panel`() {
        val policy = policy(mapOf("timeoutSeconds" to "12", "initialScan" to "turbo", "endpointCount" to "10"))
        val local = AetherSpeedSettings(downloadKb = 800)
        assertEquals(local.copy(timeoutSeconds = 12, initialScan = AetherScanMode.TURBO), policy.speed(local))
        assertEquals(10, policy.endpointCount)
        assertEquals(800L, local.downloadKb)
    }

    @Test
    fun `editor and connection use the same validated MASQUE server name`() {
        val local = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherMasqueSni = "local.example")
        val policy = policy(mapOf("configMasqueSni" to "panel.example"))
        assertEquals("panel.example", policy.masqueSni(local))
        assertEquals(policy.masqueSni(local), policy.profile(local).aetherMasqueSni)
        assertEquals("local.example", local.aetherMasqueSni)
        assertNull(policy.masqueSni(local.copy(aetherProtocol = "wireguard")))
        assertNull(policy.masqueSni(local.copy(aetherCommand = "--custom")))
        assertNull(this.policy(mapOf("configMasqueSni" to "https://panel.example")).masqueSni(local))
    }

    @Test
    fun `a verified SNI takes effect while it belongs to the published list`() {
        val candidates = policy(mapOf(
            "configMasqueSni" to "baseline.example",
            "configMasqueSniCandidates" to "first.example, SECOND.example., first.example, third.example",
        ))
        val local = ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = "masque", aetherTestedMasqueSni = "second.example",
            aetherTestedMasqueSniRevision = candidates.panelMasqueSniRevision,
        )
        assertEquals(listOf("first.example", "second.example", "third.example"), candidates.masqueSniCandidates(local))
        assertEquals("second.example", candidates.winningMasqueSni(local))
        assertNull(candidates.winningMasqueSni(local.copy(aetherTestedMasqueSni = "baseline.example")))
        assertEquals("second.example", candidates.profile(local).aetherMasqueSni)
        assertEquals("baseline.example", candidates.profile(local.copy(aetherTestedMasqueSni = "old.example")).aetherMasqueSni)
    }

    @Test
    fun `a local choice wins until the panel changes or clears the SNI`() {
        val original = policy(mapOf("configMasqueSni" to "panel.example", "configMasqueSniCandidates" to "scan.example"))
        val local = ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = "masque", aetherUserMasqueSni = "local.example",
            aetherUserMasqueSniRevision = original.panelMasqueSniRevision,
        )
        val otherSettings = original.copy(revision = "2.2", settings = original.settings + ("intervalMinutes" to "30"))
            .withPreviousMasqueSni(original)
        assertEquals("local.example", otherSettings.profile(local).aetherMasqueSni)
        assertTrue(otherSettings.automaticMasqueSniCandidates(local).isEmpty())
        assertEquals(listOf("scan.example"), otherSettings.masqueSniCandidates(local))

        val replacement = otherSettings.copy(revision = "3.2", settings = otherSettings.settings + ("configMasqueSni" to "new.example"))
            .withPreviousMasqueSni(otherSettings)
        assertEquals("new.example", replacement.profile(local).aetherMasqueSni)
        val cleared = replacement.copy(revision = "4.2", settings = replacement.settings - "configMasqueSni")
            .withPreviousMasqueSni(replacement)
        assertEquals("new.example", cleared.profile(local).aetherMasqueSni)
        assertEquals("local.example", cleared.profile(local.copy(aetherUserMasqueSniRevision = cleared.panelMasqueSniRevision)).aetherMasqueSni)
    }

    @Test
    fun `a newer panel SNI and a verified winner take turns`() {
        val first = policy(mapOf("configMasqueSni" to "panel.example"))
        val local = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque")
        val verified = local.copy(
            aetherTestedMasqueSni = "winner.example",
            aetherTestedMasqueSniRevision = first.panelMasqueSniRevision,
            aetherSharedMasqueSni = true,
        )
        val next = first.copy(revision = "2.2", settings = mapOf("configMasqueSni" to "new.example"))
            .withPreviousMasqueSni(first)
        assertEquals("panel.example", first.masqueSni(local))
        assertEquals("winner.example", first.masqueSni(verified))
        assertEquals("new.example", next.masqueSni(verified))
        assertEquals("second-winner.example", next.masqueSni(verified.copy(
            aetherTestedMasqueSni = "second-winner.example",
            aetherTestedMasqueSniRevision = next.panelMasqueSniRevision,
        )))
    }

    @Test
    fun `the app keeps a long SNI list in panel order`() {
        val names = (1..300).map { "host$it.example" }
        val policy = policy(mapOf("configMasqueSniCandidates" to names.joinToString(",")))
        val local = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque")
        assertEquals(names, policy.masqueSniCandidates(local))
    }

    @Test
    fun `auto refresh can be enabled with a managed interval while other settings stay local`() {
        val local = AetherRouteRefresh(60, 0, ipv6Only = true)
        val policy = policy(mapOf("autoRefresh" to "true", "intervalMinutes" to "15"))
        val effective = policy.schedule(local)
        assertEquals(AetherRouteRefresh(15, 123_000, ipv6Only = true), effective)
        assertFalse(local.enabled)
    }

    @Test
    fun `radar displays the active policy and pro info displays its own group schedule`() {
        val local = AetherRouteRefresh(intervalMinutes = 15, anchorMs = 60_000, ipv6Only = true)
        val activePolicy = policy(mapOf("intervalMinutes" to "30"))
        val proPolicy = policy(mapOf("intervalMinutes" to "45", "autoRefresh" to "false"))
        val state = MainUiState(
            routeRefresh = local,
            selectedGroupId = "pro",
            connectedProfile = ConnectedProfile("server", "Free", "free", true),
            managedRouteRefreshSchedules = mapOf(
                "free" to requireNotNull(activePolicy.managedRouteRefreshSchedule()),
                "pro" to requireNotNull(proPolicy.managedRouteRefreshSchedule()),
            ),
        )

        assertEquals(activePolicy.schedule(local), state.effectiveRouteRefresh())
        assertEquals(proPolicy.schedule(local), state.effectiveRouteRefresh("pro"))
        assertEquals(local, state.effectiveRouteRefresh("default"))
        assertEquals(local, state.routeRefresh)
    }

    @Test
    fun `reporting a finished remote test settles its identifier`() {
        val applied = policy(emptyMap()).applied()
        assertTrue(applied.pendingTest)
        assertEquals("applied", applied.result)
        val finished = applied.finished("kept")
        assertFalse(finished.pendingTest)
        assertEquals("kept", finished.result)
    }
}
