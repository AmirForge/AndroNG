package com.v2ray.ang.ui.main

import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.AetherIdentity
import com.v2ray.ang.core.AetherKey
import com.v2ray.ang.core.AetherKeys
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.core.CoreConfigContextBuilder
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherKeyKind
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.fmt.AetherSetupLink
import com.v2ray.ang.ui.server.AetherEditorSource
import com.v2ray.ang.ui.server.AetherKeysSource
import com.v2ray.ang.ui.server.AetherSession
import com.v2ray.ang.ui.server.ProfileEditorSource
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.Base64
import java.util.concurrent.TimeUnit

class QuickAetherProfileTest {
    private val keys = mock<AetherKeysSource>()
    private val editor = mock<AetherEditorSource>()
    private val profiles = mock<ProfileEditorSource>()
    private val creator = QuickAetherProfile(keys, editor, profiles)
    private val endpoint = AetherEndpoint("2001:db8::1", 8443)
    private val ipv4Endpoint = AetherEndpoint("192.0.2.1", 443)

    @Test
    fun `home setup obtains missing MASQUE keys before looking for five routes`() = runTest {
        readyToScan()
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing"))
        val result = AetherScanResult(ipv4Endpoint)
        whenever(editor.scanForHomeSetup(any())).thenReturn(listOf(result))

        assertEquals(listOf(AetherScanner.encode(result)), creator.prepareHomeSetup())
        inOrder(keys, editor).apply {
            verify(keys).renew(eq(AetherKeyKind.MASQUE), any(), any(), any())
            verify(editor).scanForHomeSetup(argThat { aetherProtocol == "masque" && aetherEndpointCount == 5 })
        }
    }

    @Test
    fun `home setup keeps the session alone and reports no routes when its scan fails`() = runTest {
        readyToScan()
        whenever(editor.activeSession()).thenReturn(AetherSession(AetherProtocol.MASQUE), null)
        whenever(editor.scanForHomeSetup(any())).thenReturn(emptyList())

        assertNull(creator.prepareHomeSetup())
        verify(editor, org.mockito.kotlin.never()).scanForHomeSetup(any())
        assertNull(creator.prepareHomeSetup())
        verify(editor).scanForHomeSetup(any())
    }

    @Test
    fun `a single scanned UDP endpoint stores HTTP3 as the connection transport`() = runTest {
        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint, transport = com.v2ray.ang.enums.AetherTransport.HTTP3))
        whenever(profiles.storeProfile(eq(""), any())).thenReturn("guid")
        assertNull(creator.create())
        val saved = argumentCaptor<ProfileItem>()
        verify(profiles).storeProfile(eq(""), saved.capture())
        assertEquals("h3", saved.firstValue.aetherTransport)
        assertEquals(endpoint.host, saved.firstValue.server)
    }

    @Test
    fun `renews all keys then scans and stores a dual stack HTTP2 MASQUE profile`() = runTest {
        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        whenever(profiles.storeProfile(eq(""), any())).thenReturn("guid")

        assertNull(creator.create())

        val scanned = argumentCaptor<ProfileItem>()
        val ordered = inOrder(keys, editor, profiles)
        ordered.verify(keys).renew(eq(AetherKeyKind.ALL), argThat { AetherKeys.kindOf(this) == AetherKeyKind.ALL }, any(), any())
        ordered.verify(editor).scan(any(), any())
        ordered.verify(profiles).storeProfile(eq(""), scanned.capture())
        with(scanned.firstValue) {
            assertEquals(EConfigType.AETHER, configType)
            assertEquals("masque", aetherProtocol)
            assertEquals("h2", aetherTransport)
            assertEquals("both", aetherIpVersion)
            assertEquals("balanced", aetherScanMode)
            assertEquals(endpoint.host, server)
            assertEquals(endpoint.port.toString(), serverPort)
            assertEquals("", subscriptionId)
        }
    }

    @Test
    fun `unavailable core and active sessions prevent renewal or scanning`() = runTest {
        whenever(keys.isCoreAvailable()).thenReturn(false)
        assertEquals(R.string.aether_unsupported_abi, creator.create())
        whenever(keys.isCoreAvailable()).thenReturn(true)
        whenever(keys.activeSession()).thenReturn(AetherSession(AetherProtocol.MASQUE))
        assertEquals(R.string.aether_renew_blocked, creator.create())
        whenever(keys.activeSession()).thenReturn(null)
        readyToScan()
        whenever(editor.activeSession()).thenReturn(AetherSession(AetherProtocol.MASQUE))
        assertEquals(R.string.aether_scan_blocked, creator.create())
        verifyNoInteractions(profiles)
    }

    @Test
    fun `failed renewal or empty scan never stores a profile`() = runTest {
        whenever(keys.isCoreAvailable()).thenReturn(true)
        assertEquals(R.string.aether_log_key_renew_failed, creator.create())
        verifyNoInteractions(editor)
        readyToScan()
        assertEquals(R.string.aether_scan_failed, creator.create())
        verifyNoInteractions(profiles)
    }

    @Test
    fun `reports rejected profile writes`() = runTest {
        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        assertEquals(R.string.toast_failure, creator.create())
    }

    @Test
    fun `embedded exit node imports without provisioning or scanning`() = runTest {
        val exit = ProfileItem.create(EConfigType.VLESS).copy(remarks = "Sweden", server = "example.org", serverPort = "443")
        val profile = ProfileItem.create(EConfigType.AETHER).copy(
            remarks = "H3 via Sweden",
            aetherProtocol = "masque",
            aetherTransport = "h3",
            aetherEmbeddedExitNode = exit,
        )
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, { stored += it; true })
        val copied = AetherSetupLink.encode(profile, null)
        val plain = EConfigType.AETHER.protocolScheme + AetherFmt.toUri(profile)
        val wrappedPlain = AetherSetupLink.wrapProfile(plain)
        for (link in listOf(copied, plain, wrappedPlain)) {
            assertEquals(listOf(link), AetherSetupLink.splitImport(link).first)
            assertEquals(QuickAetherProfile.ImportResult(1), importer.importLinks(listOf(link)) {})
        }
        assertTrue(stored.all { it.aetherEmbeddedExitNode == exit && it.aetherTransport == "h3" && it.aetherSetupPending == true })
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `subscription refresh stages embedded exit and outrole before runtime validation`() = runTest {
        val exit = ProfileItem.create(EConfigType.VLESS).copy(remarks = "Exit", server = "exit.example", serverPort = "443")
        val outrole = ProfileItem.create(EConfigType.VLESS).copy(remarks = "OutRule", server = "out.example", serverPort = "443")
        val profile = ProfileItem.create(EConfigType.AETHER).copy(aetherEmbeddedExitNode = exit)
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) },
            validateOutrole = { error("Runtime validation belongs to connection") })

        assertTrue(importer.stageSubscriptionLinks(listOf(AetherSetupLink.encode(profile, outrole)), "test", emptyList()))
        assertEquals(exit, stored.single().aetherEmbeddedExitNode)
        assertEquals(outrole.copy(subscriptionId = "", addedTime = 0L, description = null), stored.single().aetherEmbeddedOutrole)
        assertTrue(stored.single().aetherSetupPending == true)
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `copied link retains Outrole and imports only after renewal and a fresh scan`() = runTest {
        val aether = ProfileItem.create(EConfigType.AETHER).apply {
            remarks = "My WARP + test"
            server = "162.159.199.186"
            serverPort = "443"
            aetherProtocol = "masque"
            aetherTransport = "h2"
            aetherIpVersion = "both"
        }
        val outrole = ProfileItem.create(EConfigType.VLESS).apply {
            remarks = "My Outrole #1"
            server = "example.org"
            serverPort = "8443"
            password = "00000000-0000-4000-8000-000000000001"
            subscriptionId = "sender-subscription"
        }
        val link = AetherSetupLink.encode(aether, outrole)
        assertTrue(link.startsWith("andro://"))
        assertFalse(link.contains(outrole.server.orEmpty()))
        assertNotEquals(link, AetherSetupLink.encode(aether, outrole))
        val offset = link.length / 2
        val tampered = link.replaceRange(offset, offset + 1, if (link[offset] == 'A') "B" else "A")
        assertNull(AetherSetupLink.parse(tampered))
        val ordinary = EConfigType.AETHER.protocolScheme + AetherFmt.toUri(aether)
        assertEquals(emptyList<String>() to ordinary, AetherSetupLink.splitImport(ordinary))
        val snapshot = outrole.copy(subscriptionId = "", addedTime = 0L, description = null)
        val oldPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(JsonUtil.toJson(snapshot).toByteArray())
        val legacy = "${ordinary.substringBefore('#')}&setup=1&outrole=$oldPayload#${ordinary.substringAfter('#')}"
        assertEquals(snapshot, AetherSetupLink.parse(legacy)?.outrole)
        assertEquals(snapshot, AetherSetupLink.parse(legacy.replace("&outrole=", "&outRule="))?.outrole)
        assertEquals(listOf(link) to ordinary, AetherSetupLink.splitImport("$ordinary\n$link"))
        assertNull(AetherFmt.parse(link))
        assertEquals("443", AetherFmt.parse(ordinary)?.serverPort)

        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        val progress = mutableListOf<Int>()
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, { profile -> stored += profile; true }, { true })
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing-key"))

        assertEquals(QuickAetherProfile.ImportResult(1), importer.importLinks(listOf(link), progress::add))
        inOrder(keys, editor).apply {
            verify(keys).renew(eq(AetherKeyKind.MASQUE), argThat { AetherKeys.kindOf(this) == AetherKeyKind.MASQUE }, any(), any())
            verify(editor).scan(any(), any())
        }
        assertEquals(
            listOf(
                R.string.aether_import_progress_working,
                R.string.aether_import_progress_working,
                R.string.aether_import_progress_finishing,
            ),
            progress,
        )
        val prepared = stored.single()
        val importedOutrole = prepared.aetherEmbeddedOutrole
        assertNull(prepared.aetherOutrole)
        val managedProfile = prepared.copy(subscriptionId = AppConfig.PRO_SUBSCRIPTION_ID)
        val (resolved, problem) = CoreConfigContextBuilder.resolveAetherOutrole(ProfileEntry("aether", managedProfile)) { _, _ ->
            error("Embedded Outroles must not read the server list")
        }
        assertNull(problem)
        assertEquals(importedOutrole, resolved?.profile)
        assertEquals(importedOutrole, AetherSetupLink.parse(AetherSetupLink.encode(prepared, importedOutrole))?.outrole)
        assertEquals(aether.remarks, prepared.remarks)
        assertEquals(endpoint.host, prepared.server)
        assertEquals(endpoint.port.toString(), prepared.serverPort)
        assertEquals("h2", prepared.aetherTransport)
        assertEquals(outrole.remarks, importedOutrole?.remarks)
        assertEquals(outrole.server, importedOutrole?.server)
        assertEquals(outrole.password, importedOutrole?.password)
        assertEquals("", importedOutrole?.subscriptionId)
    }

    @Test
    fun `batch import renews each requested key kind once and lets other protocols proceed after a failure`() = runTest {
        readyToScan()
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing-key"))
        whenever(keys.renew(eq(AetherKeyKind.WIREGUARD), any(), any(), any())).thenReturn(null)
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })
        val links = listOf("One" to "masque", "Two" to "wg", "Three" to "masque").map { (name, protocol) ->
            AetherSetupLink.encode(ProfileItem.create(EConfigType.AETHER).apply {
                remarks = name
                aetherProtocol = protocol
            }, null)
        }

        assertEquals(QuickAetherProfile.ImportResult(2, R.string.aether_log_key_renew_failed), importer.importLinks(links) {})
        assertEquals(listOf("One", "Three"), stored.map { it.remarks })
        verify(keys, times(2)).renew(any(), any(), any(), any())
        verify(keys).renew(eq(AetherKeyKind.MASQUE), any(), any(), any())
        verify(keys).renew(eq(AetherKeyKind.WIREGUARD), any(), any(), any())
    }

    @Test
    fun `invalid Outrole payload never renews keys and failed scans never publish either profile`() = runTest {
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, { profile -> stored += profile; true }, { true })
        val profile = ProfileItem.create(EConfigType.AETHER).apply { remarks = "WARP" }
        val link = AetherSetupLink.encode(profile, null)
        val invalid = link.replace("&setup=1", "&setup=1&outrole=%25")
        assertEquals(QuickAetherProfile.ImportResult(0, R.string.toast_failure), importer.importLinks(listOf(invalid)) {})
        verifyNoInteractions(keys, editor)
        readyToScan()
        assertEquals(QuickAetherProfile.ImportResult(0, R.string.aether_scan_failed), importer.importLinks(listOf(link)) {})
        assertEquals(emptyList<ProfileItem>(), stored)
    }

    @Test
    fun `bad free link does not prevent staging the valid configs`() = runTest {
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })
        val invalid = "andro://invalid"
        val links = listOf(setupLink("First"), invalid, setupLink("Last"))

        assertFalse(importer.stageSubscriptionLinks(links, "pro", emptyList()))
        assertTrue(stored.isEmpty())
        assertEquals(2, importer.stageHomeSubscriptionLinks(links, "_andromeda_free", emptyList(), skipInvalid = true))
        assertEquals(listOf("First", "Last"), stored.map { it.remarks })
        assertTrue(stored.all { it.subscriptionId == "_andromeda_free" && it.aetherSetupPending == true })
        assertEquals(0, importer.stageHomeSubscriptionLinks(listOf(invalid), "_andromeda_free", emptyList(), skipInvalid = true))
    }

    @Test
    fun `profiles with removed connection modes are not imported`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).apply {
            remarks = "Tor only"
            aetherTor = "only"
        }
        val outrole = ProfileItem.create(EConfigType.SOCKS).apply {
            remarks = "Outrole"
            server = "example.org"
            serverPort = "1080"
        }
        val legacy = AetherSetupLink.encode(profile, null)
        assertEquals("only", AetherFmt.parse(legacy)?.aetherTor)

        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, { profile -> stored += profile; true }, { true })
        val progress = mutableListOf<Int>()
        val link = AetherSetupLink.encode(profile, outrole)
        val psiphon = profile.copy(aetherTor = null, aetherPsiphon = "only")
        val psiphonLink = AetherSetupLink.encode(psiphon, outrole)
        assertEquals(QuickAetherProfile.ImportResult(0, R.string.toast_failure), importer.importLinks(listOf(link, psiphonLink), progress::add))
        assertEquals(emptyList<ProfileItem>(), stored)
        assertEquals(emptyList<Int>(), progress)
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `import waits for the VPN to be disconnected before requesting keys`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).apply { remarks = "WARP" }
        val importer = QuickAetherProfile(keys, editor, profiles, prepareScanNetwork = { false })

        val result = importer.importLinks(listOf(AetherSetupLink.encode(profile, null))) {}

        assertEquals(QuickAetherProfile.ImportResult(0, R.string.aether_scan_disconnect_vpn), result)
        verifyNoInteractions(keys, editor, profiles)
    }

    @Test
    fun `refresh updates the same profile and preserves its settings and Outrole`() = runTest {
        val original = ProfileItem.create(EConfigType.AETHER).apply {
            remarks = "Pinned name"
            subscriptionId = "my-group"
            server = "162.159.199.186"
            serverPort = "443"
            aetherProtocol = "masque"
            aetherTransport = "h2"
            aetherEmbeddedOutrole = ProfileItem.create(EConfigType.SOCKS).copy(remarks = "My Outrole", server = "example.org")
        }
        whenever(profiles.loadProfile("guid")).thenReturn(original)
        readyToScan()
        whenever(editor.scanForCardRefresh(any(), any())).thenReturn(AetherScanResult(endpoint))
        var saved: ProfileItem? = null
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { guid, snapshot, updated ->
            assertEquals("guid", guid)
            assertEquals(original, snapshot)
            saved = updated
            true
        })
        val progress = mutableListOf<Int>()

        assertNull(refresher.refresh("guid", progress::add))
        assertEquals(listOf(R.string.aether_import_progress_working, R.string.aether_progress_saving), progress)
        verify(keys, org.mockito.kotlin.never()).renew(any(), any(), any(), any())
        verify(editor).scanForCardRefresh(any(), any())
        assertEquals("162.159.199.186", original.server)
        assertEquals(endpoint.host, saved?.server)
        assertEquals(endpoint.port.toString(), saved?.serverPort)
        assertEquals(original.aetherScanMode, saved?.aetherScanMode)
        assertEquals("v6", saved?.aetherIpVersion)
        assertEquals(original, saved?.copy(
            server = original.server, serverPort = original.serverPort, description = original.description,
            aetherScanMode = original.aetherScanMode, aetherIpVersion = original.aetherIpVersion,
        ))
    }

    @Test
    fun `refresh skips missing or unsupported profiles and never saves a failed scan`() = runTest {
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { _, _, _ ->
            error("An unsuccessful refresh must not write a profile")
        })

        assertEquals(R.string.toast_failure, refresher.refresh("missing") {})
        val profile = ProfileItem.create(EConfigType.AETHER)
        whenever(profiles.loadProfile("command")).thenReturn(profile.copy(aetherCommand = "--peer 192.0.2.2:443"))
        whenever(profiles.loadProfile("tor")).thenReturn(profile.copy(aetherTor = "only"))
        assertEquals(R.string.toast_failure, refresher.refresh("command") {})
        assertEquals(R.string.toast_failure, refresher.refresh("tor") {})
        verifyNoInteractions(keys, editor)

        whenever(profiles.loadProfile("guid")).thenReturn(profile)
        readyToScan()
        assertEquals(R.string.aether_scan_failed, refresher.refresh("guid") {})
    }

    @Test
    fun `refresh reports a rejected write after a successful scan`() = runTest {
        whenever(profiles.loadProfile("guid")).thenReturn(ProfileItem.create(EConfigType.AETHER))
        readyToScan()
        whenever(editor.scanForCardRefresh(any(), any())).thenReturn(AetherScanResult(endpoint))
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { _, _, _ -> false })

        assertEquals(R.string.toast_failure, refresher.refresh("guid") {})
    }

    @Test
    fun `lightning renews only MASQUE and requests three turbo endpoints`() = runTest {
        val original = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", subscriptionId = "group")
        whenever(profiles.loadProfile("guid")).thenReturn(original)
        readyToScan()
        whenever(editor.scanFromLightning(any())).thenReturn(AetherScanResult(endpoint))
        var saved: ProfileItem? = null
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { _, snapshot, updated ->
            assertEquals(original, snapshot)
            saved = updated
            true
        })
        assertNull(refresher.refresh("guid", true) {})
        inOrder(keys, editor).apply {
            verify(keys).renew(eq(AetherKeyKind.MASQUE), any(), any(), any())
            verify(editor).scanFromLightning(argThat { aetherEndpointCount == 3 && aetherScanMode == "turbo" })
        }
        assertEquals(listOf(AetherScanner.encode(AetherScanResult(endpoint))), saved?.aetherEndpoints)
        assertEquals("group", saved?.subscriptionId)
        assertNull(original.aetherEndpointCount)
    }

    @Test
    fun `lightning accepts one verified endpoint when a full batch is unavailable`() = runTest {
        whenever(profiles.loadProfile("guid")).thenReturn(ProfileItem.create(EConfigType.AETHER))
        readyToScan()
        whenever(editor.scanFromLightning(any())).thenReturn(AetherScanResult(endpoint, candidates = listOf("192.0.2.1:443")))
        var saved: ProfileItem? = null
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { _, _, updated -> saved = updated; true })
        assertNull(refresher.refresh("guid", true) {})
        assertEquals(listOf("192.0.2.1:443"), saved?.aetherEndpoints)
    }

    @Test
    fun `normal refresh with missing identity never enrolls or scans`() = runTest {
        whenever(profiles.loadProfile("guid")).thenReturn(ProfileItem.create(EConfigType.AETHER))
        whenever(editor.missingKeys(any())).thenReturn(listOf("masque.json"))
        assertEquals(R.string.aether_scan_failed, creator.refresh("guid") {})
        verifyNoInteractions(keys)
        verify(editor, org.mockito.kotlin.never()).scanForProfileAction(any(), any())
    }

    @Test
    fun `card refresh does not prepare or scan after spending its budget`() = runTest {
        whenever(profiles.loadProfile("guid")).thenReturn(ProfileItem.create(EConfigType.AETHER))
        val refresher = QuickAetherProfile(keys, editor, profiles, prepareScanNetwork = { error("Deadline expired") })
        val started = System.nanoTime() - TimeUnit.SECONDS.toNanos(16)

        assertEquals(R.string.aether_scan_failed, refresher.refresh("guid", rebuild = false, startedNanos = started) {})
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `managed setup import keeps its group and embedded rules`() = runTest {
        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        val rule = ProfileItem.create(EConfigType.SOCKS).copy(remarks = "My rule", server = "example.org", serverPort = "1080")
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) }, validateOutrole = { true })
        val link = AetherSetupLink.encode(ProfileItem.create(EConfigType.AETHER), rule)
        assertEquals(1, importer.importLinks(listOf(link), "_andromeda_free") {}.count)
        assertEquals("_andromeda_free", stored.single().subscriptionId)
        assertEquals(rule.server, stored.single().aetherEmbeddedOutrole?.server)
    }

    private fun setupLink(name: String, protocol: String = "masque", count: Int = 1, sni: String? = null, network: String? = null): String =
        AetherSetupLink.encode(ProfileItem.create(EConfigType.AETHER).copy(
            remarks = name, aetherProtocol = protocol, aetherTransport = "h2", aetherEndpointCount = count,
            aetherMasqueSni = sni, aetherScanNetwork = network,
        ), null)

    @Test
    fun `thirteen profiles reuse existing keys and share only two protocol scans`() = runTest {
        readyToScan()
        val candidates = (1..5).map { "h2@192.0.2.$it:443" }
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint, candidates = candidates))
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })
        val links = (1..10).map { setupLink("masque-$it", count = if (it == 1) 5 else 2) } +
            (1..3).map { setupLink("wg-$it", "wg") }
        assertEquals(QuickAetherProfile.ImportResult(13), importer.importLinks(links, "_andromeda_free") {})
        verifyNoInteractions(keys)
        verify(editor, times(2)).scan(any(), any())
        verify(editor).scan(argThat { aetherProtocol == "masque" && aetherEndpointCount == 5 }, any())
        assertEquals(5, stored.first().aetherEndpoints?.size)
        assertEquals(2, stored[1].aetherEndpoints?.size)
        assertTrue(stored.all { it.subscriptionId == "_andromeda_free" })
        assertTrue(stored.all { it.server == endpoint.host })
    }

    @Test
    fun `different SNI or scan network never shares an incompatible result`() = runTest {
        readyToScan()
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { true })
        val links = listOf(setupLink("a", sni = "one.example", network = "tcp"),
            setupLink("b", sni = "two.example", network = "tcp"),
            setupLink("c", sni = "one.example", network = "udp"))
        assertEquals(3, importer.importLinks(links) {}.count)
        verify(editor, times(3)).scan(any(), any())
        verifyNoInteractions(keys)
    }

    @Test
    fun `new Pro activation uses verified route scan and saves the ranked winner in the staged group`() = runTest {
        val original = ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = "masque", aetherTransport = "h2", subscriptionId = "pro", aetherSetupPending = true,
        )
        whenever(profiles.loadProfile("fresh")).thenReturn(original)
        readyToScan()
        whenever(editor.scanForProfileAction(any(), eq(true))).thenReturn(AetherScanResult(endpoint))
        val quick = QuickAetherProfile(keys, editor, profiles, storeBatchRefreshed = { updates ->
            val (before, after) = updates.getValue("fresh")
            assertEquals(original, before)
            assertEquals("pro", after.subscriptionId)
            assertEquals(endpoint.host, after.server)
            assertNull(after.aetherSetupPending)
            true
        })
        assertEquals(true, quick.verifyProEndpoints(setOf("fresh")) {})
        verify(editor).scanForProfileAction(eq(original), eq(true))
    }

    @Test
    fun `first activation applies compatible prepared routes without keys or scans`() = runTest {
        val group = "_andromeda_free"
        val links = listOf(setupLink("MASQUE", count = 2), setupLink("WireGuard", protocol = "wg"))
        val routes = listOf(
            AetherScanResult(ipv4Endpoint, transport = com.v2ray.ang.enums.AetherTransport.HTTP2),
            AetherScanResult(AetherEndpoint("192.0.2.2", 443), transport = com.v2ray.ang.enums.AetherTransport.HTTP2),
        )
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })

        assertEquals(2, importer.stageHomeSubscriptionLinks(links, group, routes, skipInvalid = true))
        assertEquals(ipv4Endpoint.host, stored.first().server)
        assertEquals(routes.map(AetherScanner::encode), stored.first().aetherEndpoints)
        assertFalse(stored.first().aetherSetupPending == true)
        assertTrue(stored.last().aetherSetupPending == true)
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `first activation stores the prepared carrier only when the profile allows it`() = runTest {
        val links = listOf(setupLink("Both", network = "tcp+udp"), setupLink("TCP only", network = "tcp"))
        val route = AetherScanResult(ipv4Endpoint, transport = com.v2ray.ang.enums.AetherTransport.HTTP3)
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })

        assertEquals(2, importer.stageHomeSubscriptionLinks(links, "_andromeda_free", listOf(route), skipInvalid = true))
        assertEquals(ipv4Endpoint.host, stored.first().server)
        assertEquals("h3", stored.first().aetherTransport)
        assertFalse(stored.first().aetherSetupPending == true)
        assertTrue(stored.last().aetherSetupPending == true)
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `normal refresh after a bolt uses one verified route without replacing keys`() = runTest {
        val old = ProfileItem.create(EConfigType.AETHER).copy(aetherScanMode = "ironclad", aetherEndpointCount = 5)
        whenever(profiles.loadProfile("card")).thenReturn(old)
        readyToScan()
        whenever(editor.scanForCardRefresh(any(), any())).thenReturn(AetherScanResult(endpoint))
        val refresher = QuickAetherProfile(keys, editor, profiles, storeRefreshed = { _, _, updated ->
            assertEquals("ironclad", updated.aetherScanMode)
            assertEquals(1, updated.aetherEndpoints?.size)
            assertEquals(5, updated.aetherEndpointCount)
            true
        })
        assertNull(refresher.refresh("card") {})
        verify(editor).scanForCardRefresh(argThat { aetherScanMode == "ironclad" }, any())
        verifyNoInteractions(keys)
        assertEquals("ironclad", old.aetherScanMode)
    }

    @Test
    fun `global refresh scans each pool once and preserves profiles`() = runTest {
        readyToScan()
        val originals = (1..4).associate { i -> "$i" to ProfileItem.create(EConfigType.AETHER).copy(
            remarks = "card-$i", aetherProtocol = if (i < 4) "masque" else "wg",
            aetherScanMode = "ironclad", aetherEndpointCount = i,
        ) }
        originals.forEach { (guid, profile) -> whenever(profiles.loadProfile(guid)).thenReturn(profile) }
        whenever(profiles.loadProfile("ordinary")).thenReturn(ProfileItem.create(EConfigType.VLESS))
        val scanner = object : AetherEditorSource by editor {
            override suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) {
                assertEquals(2, profiles.size)
                profiles.indices.forEach { onResult(it, AetherScanResult(ipv4Endpoint)) }
            }
        }
        var commits = 0
        val updated = linkedSetOf<String>()
        val refresher = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            commits++
            updated += updates.keys
            updates.forEach { (guid, pair) ->
                assertEquals(originals[guid], pair.first)
                assertEquals(pair.first.remarks, pair.second.remarks)
                assertEquals(pair.first.aetherEndpointCount, pair.second.aetherEndpointCount)
                assertEquals(pair.first.aetherScanMode, pair.second.aetherScanMode)
                assertEquals(ipv4Endpoint.host, pair.second.server)
            }
            true
        })
        val result = refresher.refreshAll(originals.keys.toList() + "ordinary" + "1") {}
        assertEquals(originals.keys, result.guids.toSet())
        assertNull(result.error)
        assertEquals(originals.keys, updated)
        assertEquals(2, commits)
        verifyNoInteractions(keys)
    }

    @Test
    fun `global refresh empty missing keys failed scan rejected write and cancellation do not publish partial updates`() = runTest {
        var commits = 0
        var scanResult: AetherScanResult? = null
        var cancel = false
        val scanner = object : AetherEditorSource by editor {
            override suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) {
                if (cancel) throw kotlinx.coroutines.CancellationException("stop")
                profiles.indices.forEach { onResult(it, scanResult) }
            }
        }
        val refresher = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { commits++; false })
        assertEquals(R.string.aether_refresh_none, refresher.refreshAll(emptyList()) {}.error)
        val old = ProfileItem.create(EConfigType.AETHER)
        whenever(profiles.loadProfile("a")).thenReturn(old)
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing"))
        assertEquals(R.string.aether_scan_failed, refresher.refreshAll(listOf("a")) {}.error)
        readyToScan()
        assertEquals(R.string.aether_scan_failed, refresher.refreshAll(listOf("a")) {}.error)
        assertEquals(0, commits)
        scanResult = AetherScanResult(ipv4Endpoint)
        assertEquals(R.string.toast_failure, refresher.refreshAll(listOf("a")) {}.error)
        assertEquals(1, commits)
        cancel = true
        var cancelled = false
        try { refresher.refreshAll(listOf("a")) {} } catch (_: kotlinx.coroutines.CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(1, commits)
        verifyNoInteractions(keys)
    }

    @Test
    fun `global refresh cannot scan while another VPN remains active`() = runTest {
        whenever(profiles.loadProfile("a")).thenReturn(ProfileItem.create(EConfigType.AETHER))
        val refresher = QuickAetherProfile(keys, editor, profiles, prepareScanNetwork = { false },
            storeBatchRefreshed = { error("No updates allowed") })
        assertEquals(R.string.aether_scan_disconnect_vpn, refresher.refreshAll(listOf("a")) {}.error)
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `batch with a missing identity renews once then scans once for every matching profile`() = runTest {
        readyToScan()
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing"))
        whenever(editor.scan(any(), any())).thenReturn(AetherScanResult(endpoint))
        val stored = mutableListOf<ProfileItem>()
        val importer = QuickAetherProfile(keys, editor, profiles, storeImported = { stored.add(it) })
        assertEquals(10, importer.importLinks((1..10).map { setupLink("card-$it") }) {}.count)
        verify(keys).renew(eq(AetherKeyKind.MASQUE), any(), any(), any())
        verify(editor).scan(any(), any())
        assertEquals(10, stored.size)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `global scan uses one reference per protocol and transport`() = runTest {
        readyToScan()
        val a = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherMasqueSni = "one.example", aetherIpVersion = "4")
        val b = a.copy(aetherMasqueSni = "two.example", aetherScanNetwork = "tcp", aetherScanMode = "ironclad")
        whenever(profiles.loadProfile("a")).thenReturn(a)
        whenever(profiles.loadProfile("b")).thenReturn(b)
        val scanner = object : AetherEditorSource by editor {
            override suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) {
                val reference = profiles.single()
                assertEquals("balanced", reference.aetherScanMode)
                assertEquals("v4", reference.aetherIpVersion)
                assertEquals("udp", reference.aetherScanNetwork)
                assertNull(reference.aetherMasqueSni)
                onResult(0, AetherScanResult(endpoint, candidates = listOf("h2@[2001:db8::1]:8443", "h2@192.0.2.1:443")))
            }
        }
        var writes = 0
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            writes++
            assertEquals(setOf("a", "b"), updates.keys)
            assertTrue(updates.values.all { it.second.server == ipv4Endpoint.host })
            true
        })
        assertEquals(2, refresh.refreshAll(listOf("a", "b")) {}.guids.size)
        assertEquals(1, writes)
        verifyNoInteractions(keys)
    }

    @Test
    fun `failed protocol does not discard a healthy protocol`() = runTest {
        readyToScan()
        whenever(profiles.loadProfile("wg")).thenReturn(ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "wg"))
        whenever(profiles.loadProfile("masque")).thenReturn(ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque"))
        val scanner = object : AetherEditorSource by editor {
            override suspend fun scanReferences(profiles: List<ProfileItem>, onResult: suspend (Int, AetherScanResult?) -> Unit) {
                profiles.forEachIndexed { index, profile ->
                    val result = AetherScanResult(ipv4Endpoint).takeIf { profile.aetherProtocol == "wg" }
                    onResult(index, result)
                }
            }
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            assertEquals(setOf("wg"), updates.keys); true
        })
        val result = refresh.refreshAll(listOf("masque", "wg")) {}
        assertEquals(listOf("wg"), result.guids)
        assertEquals(R.string.aether_scan_failed, result.error)
    }

    @Test
    fun `IPv6 radar scan filters candidates and preserves the profile family setting`() = runTest {
        readyToScan()
        val profile = ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = "masque",
            aetherIpVersion = "both",
            aetherEndpointCount = 2,
        )
        whenever(profiles.loadProfile("masque")).thenReturn(profile)
        val scanner = object : AetherEditorSource by editor {
            override suspend fun scanReferences(
                profiles: List<ProfileItem>,
                onResult: suspend (Int, AetherScanResult?) -> Unit,
            ) {
                assertEquals("v6", profiles.single().aetherIpVersion)
                onResult(0, AetherScanResult(endpoint, candidates = listOf(
                    "h2@192.0.2.1:443",
                    "h2@[2001:db8::1]:443",
                )))
            }
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            val updated = updates.getValue("masque").second
            assertEquals("both", updated.aetherIpVersion)
            assertEquals("2001:db8::1", updated.server)
            assertEquals(listOf("h2@[2001:db8::1]:443"), updated.aetherEndpoints)
            true
        })
        val result = refresh.refreshAll(listOf("masque"), com.v2ray.ang.enums.AetherScanMode.BALANCED, ipv6Only = true) {}
        assertEquals(listOf("masque"), result.guids)
        assertNull(result.error)
    }

    @Test
    fun `verified radar shares one tested winner and budget across compatible profiles`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherTransport = "h2", aetherEndpointCount = 2)
        whenever(profiles.loadProfile("a")).thenReturn(profile)
        whenever(profiles.loadProfile("b")).thenReturn(profile.copy(remarks = "another profile", subscriptionId = "_andromeda_free"))
        whenever(profiles.loadProfile("c")).thenReturn(profile.copy(subscriptionId = "_andromeda_pro", server = "192.0.2.31", serverPort = "443"))
        val winner = checkNotNull(com.v2ray.ang.core.AetherScanner.decode("h2@192.0.2.3:443"))
        var scans = 0
        val scanner = object : AetherEditorSource by editor {
            override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long = 30_000

            override suspend fun scanFromRadar(
                profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long,
            ): AetherScanResult {
                assertTrue(verified)
                assertTrue(budgetMs in 1L..22_000L)
                scans++
                return winner
            }
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            assertEquals(setOf("a", "b", "c"), updates.keys)
            assertTrue(updates.values.all { it.second.server == "192.0.2.3" })
            true
        })
        val result = refresh.refreshAll(listOf("a", "b", "c"), AetherScanMode.IRONCLAD,
            startedNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(8)) {}
        assertEquals(1, scans)
        assertEquals(listOf("a", "b", "c"), result.guids)
        assertNull(result.error)
    }

    @Test
    fun `verified prioritizes profiles with an exit node over direct groups`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherTransport = "h2")
        val withExit = profile.copy(aetherExitNode = "Exit")
        whenever(profiles.loadProfile("direct")).thenReturn(profile)
        whenever(profiles.loadProfile("exit")).thenReturn(withExit)
        var scanned = 0
        val scanner = object : AetherEditorSource by editor {
            override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long = 60_000
            override suspend fun scanFromRadar(
                profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long,
            ): AetherScanResult {
                assertEquals("Exit", profile.aetherExitNode)
                scanned++
                return checkNotNull(AetherScanner.decode("h2@192.0.2.3:443"))
            }
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { true })
        assertEquals(listOf("exit"), refresh.refreshAll(listOf("direct", "exit"), AetherScanMode.IRONCLAD) {}.guids)
        assertEquals(1, scanned)
    }

    @Test
    fun `verified retries only unchanged cards after a concurrent edit without switching twice`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque", aetherTransport = "h2")
        whenever(profiles.loadProfile("a")).thenReturn(profile)
        whenever(profiles.loadProfile("b")).thenReturn(profile, profile, profile.copy(remarks = "edited"))
        val scanner = object : AetherEditorSource by editor {
            override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long = 60_000
            override suspend fun scanVerifiedFromRadar(
                profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long,
            ) = checkNotNull(com.v2ray.ang.core.AetherScanner.decode("h2@192.0.2.3:443"))
        }
        var switches = 0
        val writes = mutableListOf<Set<String>>()
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { updates ->
            writes.add(updates.keys)
            writes.size == 2
        })
        val result = refresh.refreshManagedRadar(listOf("a", "b"), AetherScanMode.IRONCLAD, false) { _, _ ->
            switches++
            true
        }
        assertEquals(1, switches)
        assertEquals(listOf(setOf("a", "b"), setOf("a")), writes)
        assertEquals(listOf("a"), result.guids)
        assertEquals(listOf("b"), result.failedGuids)
    }

    @Test
    fun `turbo radar counts time already spent preparing and leaves routes alone when out of time`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).copy(aetherProtocol = "masque")
        whenever(profiles.loadProfile("a")).thenReturn(profile)
        val budgets = mutableListOf<Long>()
        val scanner = object : AetherEditorSource by editor {
            override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long = 15_000

            override suspend fun scanFromRadar(
                profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long,
            ): AetherScanResult? {
                assertFalse(verified)
                budgets += budgetMs
                return null
            }
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { error("No verified route") })
        val partial = refresh.refreshAll(listOf("a"), AetherScanMode.TURBO,
            startedNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(8)) {}
        assertTrue(budgets.single() in 1L..7_000L)
        assertEquals(listOf("a"), partial.failedGuids)

        val expired = refresh.refreshAll(listOf("a"), AetherScanMode.TURBO,
            startedNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(15)) {}
        assertTrue(expired.guids.isEmpty())
        assertEquals(1, budgets.size)
    }

    @Test
    fun `a panel scan with no verified result preserves the configured endpoint`() = runTest {
        val profile = ProfileItem.create(EConfigType.AETHER).copy(
            aetherProtocol = "masque", aetherTransport = "h2", server = "192.0.2.1", serverPort = "443",
        )
        whenever(profiles.loadProfile("a")).thenReturn(profile)
        val scanner = object : AetherEditorSource by editor {
            override fun radarBudgetMs(profile: ProfileItem, verified: Boolean): Long = 15_000

            override suspend fun scanVerifiedFromRadar(
                profile: ProfileItem, verified: Boolean, ipv6Only: Boolean, budgetMs: Long,
            ): AetherScanResult? = null
        }
        val refresh = QuickAetherProfile(keys, scanner, profiles, storeBatchRefreshed = { error("Unexpected endpoint update") })
        val result = refresh.refreshManagedRadar(listOf("a"), AetherScanMode.TURBO, ipv6Only = false)
        assertTrue(result.guids.isEmpty())
        assertEquals(listOf("a"), result.failedGuids)
        assertNull(result.error)
    }

    @Test
    fun `restored profiles request preparation only when protocol identity files are missing`() = runTest {
        val restored = ProfileItem.create(EConfigType.AETHER).copy(server = "192.0.2.1", serverPort = "443")
        whenever(profiles.loadProfile("a")).thenReturn(restored)
        whenever(editor.missingKeys(any())).thenReturn(listOf("missing"))
        assertTrue(creator.needsPreparation("a"))
        whenever(editor.missingKeys(any())).thenReturn(emptyList())
        assertFalse(creator.needsPreparation("a"))
        whenever(profiles.loadProfile("pending")).thenReturn(restored.copy(aetherSetupPending = true))
        assertTrue(creator.needsPreparation("pending"))
        whenever(profiles.loadProfile("other")).thenReturn(ProfileItem.create(EConfigType.VLESS))
        assertFalse(creator.needsPreparation("other"))
        assertFalse(creator.needsPreparation("removed"))
        verifyNoInteractions(keys)
    }

    private suspend fun readyToScan() {
        whenever(editor.scanMany(any(), any(), any())).thenAnswer { invocation ->
            runBlocking { editor.scan(invocation.getArgument(0), invocation.getArgument(1)) }
        }
        whenever(editor.missingKeys(any())).thenReturn(emptyList())
        whenever(keys.isCoreAvailable()).thenReturn(true)
        whenever(keys.renew(any(), any(), any(), any())).thenReturn(listOf(AetherKey("aether.toml", AetherIdentity("id", "", ""))))
    }
}
