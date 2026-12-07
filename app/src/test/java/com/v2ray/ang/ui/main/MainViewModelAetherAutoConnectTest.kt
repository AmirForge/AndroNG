package com.v2ray.ang.ui.main

import android.app.Application
import android.util.Log
import com.tencent.mmkv.MMKV
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.EConfigType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.UseConstructor
import org.mockito.Answers
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class MainViewModelAetherAutoConnectTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scheduler = TestCoroutineScheduler()
    private val source = mock<MainDataSource>()
    private val quick = mock<QuickAetherProfile>()
    private val events = MutableSharedFlow<MainServiceEvent>(extraBufferCapacity = 32)
    private var selected: String? = "old"
    private var profile: ProfileItem? = ProfileItem.create(EConfigType.AETHER).copy(
        aetherProtocol = "masque", server = "192.0.2.1", serverPort = "443",
        aetherEndpointCount = 5, aetherEndpoints = listOf("h2@192.0.2.1:443"),
    )
    private lateinit var viewModel: MainViewModel

    @OptIn(ExperimentalCoroutinesApi::class)
    @BeforeEach
    fun prepare() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        org.mockito.Mockito.mockStatic(MMKV::class.java).use { native ->
            val settings = mock<MMKV>()
            whenever(settings.decodeString(eq(AppConfig.PREF_LOGLEVEL), anyOrNull())).thenReturn("none")
            native.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }.thenReturn(settings)
            com.v2ray.ang.util.LogUtil.refreshLogLevel()
        }
        whenever(source.mainServiceEvent).thenReturn(events)
        whenever(source.getSelectedSubscriptionId()).thenReturn("")
        whenever(source.getSelectServer()).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { selected = it.getArgument(0); null }.whenever(source).setSelectServer(any())
        whenever(source.getSubscriptions()).thenReturn(emptyList())
        whenever(source.getServerGuidList(any())).thenReturn(emptyList())
        whenever(source.decodeServerConfig(eq("a"))).thenAnswer { profile }
        whenever(quick.refresh(eq("a"), any<Boolean>(), any<Long>(), any())).thenReturn(null)
        viewModel = makeViewModel()
    }

    private fun makeViewModel(preparer: QuickAetherProfile = quick, timeoutMillis: Long = 5_000L): MainViewModel {
        val loadFreeConfig: suspend () -> String? = { null }
        // Construct the real object as a mock so constructor-launched collectors capture the same
        // instance as the test, rather than an original object copied later by spy().
        return mock<MainViewModel>(
            useConstructor = UseConstructor.withArguments(mock<Application>(), source, preparer, loadFreeConfig, timeoutMillis),
            defaultAnswer = { invocation ->
                when (invocation.method.name) {
                    "toastError", "toastSuccess" -> null
                    else -> Answers.CALLS_REAL_METHODS.answer(invocation)
                }
            },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @AfterEach
    fun cleanup() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private suspend fun prepareConnection() {
        viewModel.onAction(MainAction.RefreshAetherProfile("a", true))
        withTimeout(5_000) { viewModel.uiState.first { it.aetherConnectionRequest == "a" } }
    }

    private suspend fun awaitIdle() {
        withTimeout(5_000) { viewModel.uiState.first { !it.isCreatingAether } }
    }

    @Test
    fun homeGuideAppearsForExistingInstallAndSavesDismissalOnce(): Unit = runBlocking {
        val saved = CompletableDeferred<Unit>()
        whenever(source.markHomeCoachSeen()).thenAnswer {
            saved.complete(Unit)
            true
        }

        withTimeout(5_000) { viewModel.uiState.first { it.showHomeCoach } }
        viewModel.onAction(MainAction.DismissHomeCoach)
        viewModel.onAction(MainAction.DismissHomeCoach)
        withTimeout(5_000) { saved.await() }

        assertFalse(viewModel.uiState.value.showHomeCoach)
        verify(source, times(1)).markHomeCoachSeen()
    }

    @Test
    fun `first run requires a tested route before offering Pro or Free`(): Unit = runBlocking {
        viewModel.viewModelScope.cancel()
        val savedRoutes = listOf("h2@192.0.2.1:443")
        whenever(source.usesHomeSetup()).thenReturn(true)
        whenever(quick.prepareHomeSetup()).thenReturn(null, savedRoutes)

        viewModel = MainViewModel(mock<Application>(), source, quick)
        val failed = withTimeout(5_000) { viewModel.uiState.first { it.homeSetup == HomeSetup.RETRY } }
        assertFalse(failed.canStartConnection)
        assertFalse(failed.showHomeCoach)

        // The retry button can be tapped as soon as the error is displayed.
        viewModel.onAction(MainAction.RetryHomeSetup)
        val choice = withTimeout(5_000) { viewModel.uiState.first { it.homeSetup == HomeSetup.CHOOSE_CONFIG } }
        assertFalse(choice.canStartConnection)
        assertFalse(choice.showHomeCoach)
        verify(source).saveHomeSetupRoutes(savedRoutes)
    }

    @Test
    fun `existing free config opens its guide and then enables connect`() = runBlocking {
        viewModel.viewModelScope.cancel()
        val group = AppConfig.ANDROMEDA_SUBSCRIPTION_ID
        whenever(source.usesHomeSetup()).thenReturn(true)
        whenever(source.getSubscriptions()).thenReturn(listOf(SubscriptionCache(group, SubscriptionItem())))
        whenever(source.getServerGuidList(group)).thenReturn(listOf("a"))
        whenever(source.markHomeCoachSeen()).thenReturn(true)
        whenever(quick.needsPreparation("a")).thenReturn(false)

        viewModel = MainViewModel(mock<Application>(), source, quick)
        val guide = withTimeout(5_000) {
            viewModel.uiState.first { it.homeSetup == HomeSetup.GUIDE || it.homeSetup == HomeSetup.RETRY }
        }
        assertEquals(HomeSetup.GUIDE, guide.homeSetup)
        assertEquals(group, guide.selectedGroupId)
        assertEquals("a", guide.locateTarget?.serverGuid)
        assertTrue(guide.showHomeCoach)
        assertFalse(guide.canStartConnection)
        verify(quick, never()).prepareHomeSetup()

        viewModel.onAction(MainAction.DismissHomeCoach)
        val ready = withTimeout(5_000) { viewModel.uiState.first { it.canStartConnection } }
        assertFalse(ready.showHomeCoach)
    }

    @Test
    fun `toolbar batch refresh covers the selected group clears stale tests and never auto connects`() = runBlocking {
        whenever(source.getServerGuidList(AppConfig.DEFAULT_SUBSCRIPTION_ID)).thenReturn(listOf("a", "b"))
        whenever(quick.refreshAll(any(), eq(AetherScanMode.BALANCED), eq(false), any<Long>(), eq(false), any()))
            .thenReturn(QuickAetherProfile.RefreshResult(listOf("a", "b")))
        assertFalse(viewModel.uiState.value.refreshingAllEndpoints)
        viewModel.onAction(MainAction.RefreshAllAetherEndpoints)
        awaitIdle()
        verify(quick).refreshAll(eq(listOf("a", "b")), eq(AetherScanMode.BALANCED), eq(false), any<Long>(), eq(false), any())
        verify(source).clearAllTestDelayResults(eq(listOf("a", "b")))
        assertFalse(viewModel.uiState.value.refreshingAllEndpoints)
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertEquals("old", selected)
        verify(viewModel).toastSuccess(eq(R.string.toast_success))
    }

    @Test
    fun `toolbar refresh errors and cancellation clear progress without reporting success`() = runBlocking {
        whenever(quick.refreshAll(any(), eq(AetherScanMode.BALANCED), eq(false), any<Long>(), eq(false), any()))
            .thenReturn(QuickAetherProfile.RefreshResult(emptyList(), R.string.aether_scan_failed))
        viewModel.onAction(MainAction.RefreshAllAetherEndpoints)
        awaitIdle()
        verify(viewModel).toastError(eq(R.string.aether_scan_failed))
        verify(source, never()).clearAllTestDelayResults(any())
        whenever(quick.refreshAll(any(), eq(AetherScanMode.BALANCED), eq(false), any<Long>(), eq(false), any()))
            .thenAnswer { throw kotlinx.coroutines.CancellationException("stopped") }
        viewModel.onAction(MainAction.RefreshAllAetherEndpoints)
        awaitIdle()
        assertFalse(viewModel.uiState.value.refreshingAllEndpoints)
        verify(viewModel, never()).toastSuccess(any<Int>())
    }

    @Test
    fun `bolt selects the prepared profile once and feedback lasts until real service readiness`() = runBlocking {
        assertFalse(viewModel.uiState.value.isCreatingAether)
        prepareConnection()
        assertEquals("a", selected)
        assertEquals("a", viewModel.uiState.value.selectedGuid)
        assertTrue(viewModel.uiState.value.rebuildingAether)
        assertFalse(viewModel.claimPreparedAetherConnection("other"))
        assertFalse(viewModel.beginPreparedAetherConnection())
        assertFalse(viewModel.isPreparedAetherConnectionCurrent())
        assertTrue(viewModel.claimPreparedAetherConnection("a"))
        assertFalse(viewModel.claimPreparedAetherConnection("a"))
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertTrue(viewModel.beginPreparedAetherConnection())
        assertTrue(viewModel.isPreparedAetherConnectionCurrent())
        assertFalse(viewModel.beginPreparedAetherConnection())
        events.emit(MainServiceEvent.StateRunning())
        assertTrue(viewModel.uiState.value.isCreatingAether)
        events.emit(MainServiceEvent.StateStartSuccess())
        awaitIdle()
        assertEquals(MainStatus.Connected, viewModel.uiState.value.status)
        assertFalse(viewModel.uiState.value.rebuildingAether)
        assertNull(viewModel.uiState.value.refreshingAetherGuid)
        assertFalse(viewModel.isPreparedAetherConnectionCurrent())
        verify(quick).refresh(eq("a"), eq(true), any<Long>(), any())
        Unit
    }

    @Test
    fun `failed key or scan never requests a connection or changes the selected profile`() = runBlocking {
        whenever(quick.refresh(eq("a"), eq(true), any<Long>(), any())).thenReturn(R.string.aether_scan_failed)
        viewModel.onAction(MainAction.RefreshAetherProfile("a", true))
        awaitIdle()
        assertEquals("old", selected)
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertFalse(viewModel.beginPreparedAetherConnection())
    }

    @Test
    fun `removed or unsupported profiles never request a start`() = runBlocking {
        for (value in listOf(null, ProfileItem.create(EConfigType.VLESS))) {
            profile = value
            viewModel.onAction(MainAction.RefreshAetherProfile("a", true))
            awaitIdle()
            assertEquals("old", selected)
            assertNull(viewModel.uiState.value.aetherConnectionRequest)
        }
    }

    @Test
    fun `permission rejection clears feedback and a later callback cannot start`() = runBlocking {
        prepareConnection()
        assertTrue(viewModel.claimPreparedAetherConnection("a"))
        viewModel.onAction(MainAction.CancelPreparedAetherConnection)
        awaitIdle()
        assertFalse(viewModel.beginPreparedAetherConnection())
        verify(source, never()).sendMsg2Service(eq(AppConfig.MSG_STATE_STOP), any())
    }

    @Test
    fun `service failure ends the animation without reporting a successful refresh`() = runBlocking {
        prepareConnection()
        viewModel.claimPreparedAetherConnection("a")
        viewModel.beginPreparedAetherConnection()
        events.emit(MainServiceEvent.StateStartFailure(null))
        awaitIdle()
        assertFalse(viewModel.uiState.value.rebuildingAether)
        verify(viewModel, never()).toastSuccess(eq(R.string.toast_success))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a stalled service is stopped at the connection deadline and feedback ends`() = runBlocking {
        viewModel.viewModelScope.cancel()
        viewModel = makeViewModel(timeoutMillis = 50L)
        prepareConnection()
        viewModel.claimPreparedAetherConnection("a")
        viewModel.beginPreparedAetherConnection()
        // The timeout logs through the normal Android/MMKV logger. Supply its platform boundary
        // while advancing the virtual clock; no native MMKV library is initialized in JVM tests.
        org.mockito.Mockito.mockStatic(MMKV::class.java).use { storage ->
            storage.`when`<MMKV> { MMKV.mmkvWithID("SETTING", MMKV.MULTI_PROCESS_MODE) }.thenReturn(mock<MMKV>())
            org.mockito.Mockito.mockStatic(Log::class.java).use {
                withTimeout(5_000) {
                    while (viewModel.uiState.value.isCreatingAether) {
                        scheduler.advanceTimeBy(51)
                        scheduler.runCurrent()
                        delay(1)
                    }
                }
            }
        }
        verify(source).sendMsg2Service(AppConfig.MSG_STATE_STOP, "")
        verify(viewModel).toastError(R.string.toast_services_failure)
    }

    @Test
    fun `a newer user selection cancels the pending automatic start`() = runBlocking {
        prepareConnection()
        viewModel.claimPreparedAetherConnection("a")
        viewModel.updateSelectedGuid("other")
        awaitIdle()
        assertEquals("other", selected)
        assertFalse(viewModel.beginPreparedAetherConnection())
        assertFalse(viewModel.isPreparedAetherConnectionCurrent())
    }

    @Test
    fun `choosing another card during preparation cancels it before any automatic start`() = runBlocking {
        val gate = CompletableDeferred<Boolean>()
        val keys = mock<com.v2ray.ang.ui.server.AetherKeysSource>()
        val editor = mock<com.v2ray.ang.ui.server.AetherEditorSource>()
        val profiles = mock<com.v2ray.ang.ui.server.ProfileEditorSource>()
        whenever(profiles.loadProfile("a")).thenReturn(profile)
        val preparer = QuickAetherProfile(keys, editor, profiles, prepareScanNetwork = { gate.await() })
        viewModel.viewModelScope.cancel()
        viewModel = makeViewModel(preparer)
        viewModel.onAction(MainAction.RefreshAetherProfile("a", true))
        assertTrue(viewModel.uiState.value.isCreatingAether)
        viewModel.updateSelectedGuid("other")
        gate.complete(true)
        awaitIdle()
        assertEquals("other", selected)
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertFalse(viewModel.beginPreparedAetherConnection())
        verifyNoInteractions(keys, editor)
    }

    @Test
    fun `normal refresh keeps its endpoint only behavior without an automatic connection`() = runBlocking {
        viewModel.onAction(MainAction.RefreshAetherProfile("a", false))
        awaitIdle()
        assertEquals("old", selected)
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertFalse(viewModel.beginPreparedAetherConnection())
    }
    @Test
    fun `stop action cancels bolt while waiting for permission without starting VPN`() = runBlocking {
        prepareConnection()
        viewModel.onAction(MainAction.CancelPreparation)
        awaitIdle()
        assertNull(viewModel.uiState.value.aetherConnectionRequest)
        assertFalse(viewModel.beginPreparedAetherConnection())
        verify(source, never()).sendMsg2Service(eq(AppConfig.MSG_STATE_STOP), any())
    }

    @Test
    fun `stop action stops a bolt connection already dispatched to the service`() = runBlocking {
        prepareConnection()
        viewModel.claimPreparedAetherConnection("a")
        viewModel.beginPreparedAetherConnection()
        viewModel.onAction(MainAction.CancelPreparation)
        awaitIdle()
        verify(source).sendMsg2Service(AppConfig.MSG_STATE_STOP, "")
        assertFalse(viewModel.uiState.value.rebuildingAether)
    }

}
