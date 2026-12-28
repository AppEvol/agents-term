package com.appevol.agentsterm.ui

import android.app.Activity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.appevol.agentsterm.artifacts.ArtifactPreviewCapture
import com.appevol.agentsterm.artifacts.ArtifactPreviewImage
import com.appevol.agentsterm.artifacts.ArtifactPreviewRenderer
import com.appevol.agentsterm.artifacts.HtmlArtifactController
import com.appevol.agentsterm.attachments.AttachmentController
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ClosedTabSummary
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MAX_SAVED_VM_HOSTS
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.savedVmHostKey
import com.appevol.agentsterm.debug.AppUiDriver
import com.appevol.agentsterm.debug.BackOutcome
import com.appevol.agentsterm.debug.CrashLogPlatform
import com.appevol.agentsterm.debug.DebugController
import com.appevol.agentsterm.debug.DebugDumpUploadState
import com.appevol.agentsterm.debug.DebugPlatform
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.debug.ScreenRecorder
import com.appevol.agentsterm.debug.ScreenRecording
import com.appevol.agentsterm.debug.ScreenRecordingPlatform
import com.appevol.agentsterm.debug.UiSnapshot
import com.appevol.agentsterm.debug.UiWindow
import com.appevol.agentsterm.desktop.DesktopController
import com.appevol.agentsterm.desktop.DesktopSocketClient
import com.appevol.agentsterm.desktop.DesktopStreamSession
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.skills.SkillRegistry
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.storage.CachedAppUpdateState
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.HttpStatusException
import com.appevol.agentsterm.sync.NetworkConnectivityEvent
import com.appevol.agentsterm.sync.NetworkConnectivityMonitor
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.updates.AppReleaseFetcher
import com.appevol.agentsterm.updates.AppReleaseInfo
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MainViewModelTest {
    @get:Rule val tempFolder = TemporaryFolder()
    private val openStores = mutableListOf<ViewModelStore>()

    @After
    fun tearDown() {
        for (store in openStores) {
            store.clear()
        }
        openStores.clear()
        Dispatchers.resetMain()
    }

    private fun createContainer(
        dispatcher: CoroutineDispatcher,
        initialConfig: ConnectionConfig = ConnectionConfig(),
        initialDebugSettings: DebugSharingSettings = DebugSharingSettings(),
    ): TestAppContainer =
        TestAppContainer(
            dispatcher = dispatcher,
            artifactCacheDir = tempFolder.root,
            initialConfig = initialConfig,
            initialDebugSettings = initialDebugSettings,
        )

    private fun createManagedViewModel(
        container: AppContainer,
    ): Pair<MainViewModel, ViewModelStore> {
        val store = ViewModelStore()
        openStores += store
        val vm =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]
        return vm to store
    }

    @Test
    fun initialRouteReflectsSavedConfigAndAutoConnectsOnlyWhenValid() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        // 1. Invalid saved config starts on Connect and does not open a socket.
        val unconfigured = createContainer(dispatcher = dispatcher)
        val (vmUnconfigured, _) = createManagedViewModel(unconfigured)
        advanceUntilIdle()

        assertEquals(AppRoute.Connect(), vmUnconfigured.route.value)
        assertEquals(0, unconfigured.fakeApi.openedSockets.size)

        // 2. Valid saved config starts on Workspace and triggers auto-connect.
        val validConfig = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok-1")
        val configured = createContainer(dispatcher = dispatcher, initialConfig = validConfig)
        val (vmConfigured, _) = createManagedViewModel(configured)
        advanceUntilIdle()

        assertEquals(AppRoute.Workspace, vmConfigured.route.value)
        assertEquals(1, configured.fakeApi.openedSockets.size)
        assertEquals(validConfig, configured.fakeApi.openedSockets.first().config)
    }

    @Test
    fun desktopFollowsTheDaemonAndStartFailuresReachTheUser() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val savedConfig = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "saved")
        val container = createContainer(dispatcher = dispatcher, initialConfig = savedConfig)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()
        val socket = container.fakeApi.openedSockets.single()
        socket.deliverOpen()

        // The desktop an agent started shows up through the workspace socket alone.
        val running = DesktopStatus(state = DesktopState.RUNNING, width = 1280, height = 720)
        socket.deliverEvent(WsServerEvent.Snapshot(desktop = running))
        advanceUntilIdle()
        assertEquals(running, vm.chromeState.value.desktopStatus)

        // Stopping asks the daemon, and the daemon's announcement is what changes the state.
        vm.desktop.stop()
        assertTrue(vm.desktop.isBusy.value)
        advanceUntilIdle()
        assertFalse(vm.desktop.isBusy.value)
        assertEquals(DesktopState.RUNNING, vm.chromeState.value.desktopStatus.state)
        socket.deliverEvent(
            WsServerEvent.DesktopStatus(desktop = DesktopStatus(state = DesktopState.STOPPED)),
        )
        advanceUntilIdle()
        assertEquals(DesktopState.STOPPED, vm.chromeState.value.desktopStatus.state)

        // What the daemon says about a failed start is what the user reads.
        val missing = "The desktop needs TigerVNC on the VM."
        container.fakeApi.onDesktopRequest = { throw HttpStatusException(409, missing) }
        vm.desktop.start()
        advanceUntilIdle()
        assertEquals(missing, vm.chromeState.value.bannerMessage)
        assertEquals(listOf("stop", "start"), container.fakeApi.desktopRequests)
        assertFalse(vm.desktop.isBusy.value)
    }

    @Test
    fun deepLinkPairingAndSshUrisRouteWithoutAutoConnectAndIgnoreInvalidUris() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val savedConfig =
            ConnectionConfig(host = "existing-vm.ts.net", port = 7501, token = "saved")
        val container = createContainer(dispatcher = dispatcher, initialConfig = savedConfig)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()
        val initialSocketCount = container.fakeApi.openedSockets.size

        // Open Settings with a cached screenshot first to confirm deep links clear it.
        vm.openAppSettings(cachedWorkspaceScreenshotBase64 = "c2hvdA==")
        assertEquals("c2hvdA==", vm.debugController.cachedSettingsScreenshot.value)

        // 1. agentsterm://connect?... pre-fills Connect screen without saving or connecting.
        vm.handleIncomingPairingUri(
            "agentsterm://connect?host=new-vm.ts.net&port=7599&token=new-tok",
        )
        advanceUntilIdle()

        assertEquals(AppRoute.Connect(preferSsh = false), vm.route.value)
        assertEquals(
            ConnectionConfig(host = "new-vm.ts.net", port = 7599, token = "new-tok"),
            vm.pendingPairingConfig.value,
        )
        assertNull(vm.debugController.cachedSettingsScreenshot.value)
        assertEquals(savedConfig, container.fakeSettings.loadConnection())
        assertEquals(initialSocketCount, container.fakeApi.openedSockets.size)

        // 2. agentsterm://ssh?... populates SSH autofill and opens Connect(preferSsh = true).
        vm.openAppSettings(cachedWorkspaceScreenshotBase64 = "c2hvdDI=")
        vm.handleIncomingPairingUri("agentsterm://ssh?host=ssh-vm.ts.net&user=ned&port=2222")
        advanceUntilIdle()

        assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
        assertEquals("ssh-vm.ts.net", vm.pendingSshAutofill.value?.host)
        assertEquals("ned", vm.pendingSshAutofill.value?.username)
        assertEquals(2222, vm.pendingSshAutofill.value?.sshPort)
        assertNull(vm.debugController.cachedSettingsScreenshot.value)

        // 3. Malformed / unknown URIs are safe no-ops leaving route & pending state untouched.
        vm.clearPendingPairingConfig()
        vm.clearPendingSshAutofill()
        vm.closeConnectionSettingsIfConfigured()
        assertEquals(AppRoute.Workspace, vm.route.value)

        vm.handleIncomingPairingUri("https://example.com/not-a-pairing-link")
        vm.handleIncomingPairingUri("agentsterm://unknown?foo=bar")
        vm.handleIncomingPairingUri("agentsterm://connect?host=&port=notaport")
        advanceUntilIdle()

        assertEquals(AppRoute.Workspace, vm.route.value)
        assertNull(vm.pendingPairingConfig.value)
        assertNull(vm.pendingSshAutofill.value)
    }

    @Test
    fun routeStackSettingsReturnPathAndConnectToVmTransitions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val container = createContainer(dispatcher = dispatcher)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        // Unconfigured starts on Connect; closing Connect when invalid is refused.
        assertEquals(AppRoute.Connect(preferSsh = false), vm.route.value)
        vm.closeConnectionSettingsIfConfigured()
        assertEquals(AppRoute.Connect(preferSsh = false), vm.route.value)

        // Opening Settings from Connect(preferSsh = true) and closing returns to Connect(preferSsh
        // = true).
        vm.openConnectionSettings(preferSsh = true)
        assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
        vm.openAppSettings(cachedWorkspaceScreenshotBase64 = "c2hvdA==")
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
            vm.route.value,
        )
        assertEquals("c2hvdA==", vm.debugController.cachedSettingsScreenshot.value)
        vm.closeAppSettings()
        assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
        assertNull(vm.debugController.cachedSettingsScreenshot.value)

        // Failed connectToVm stays on Connect, records error, and resets isTestingConnection.
        val badConfig = ConnectionConfig(host = "unreachable.ts.net", port = 7501, token = "tok")
        container.fakeApi.nextGetInfoError = IOException("Connection refused")
        vm.connectToVm(badConfig)
        advanceUntilIdle()

        assertFalse(vm.isTestingConnection.value)
        assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
        assertEquals(ConnectionState.ERROR, vm.chromeState.value.connectionState)
        assertTrue(vm.chromeState.value.connectionError?.contains("Connection refused") == true)

        // Successful connectToVm transitions to Workspace and resets isTestingConnection.
        val goodConfig = ConnectionConfig(host = "good-vm.ts.net", port = 7501, token = "tok")
        container.fakeApi.nextGetInfoError = null
        vm.connectToVm(goodConfig)
        advanceUntilIdle()

        assertFalse(vm.isTestingConnection.value)
        assertEquals(AppRoute.Workspace, vm.route.value)
        assertEquals(goodConfig, container.fakeSettings.loadConnection())

        // Now that config is valid, opening Connect and cancelling returns to Workspace.
        vm.openConnectionSettings(preferSsh = false)
        assertEquals(AppRoute.Connect(preferSsh = false), vm.route.value)
        vm.closeConnectionSettingsIfConfigured()
        assertEquals(AppRoute.Workspace, vm.route.value)
    }

    @Test
    fun crossVmConnectRevokesRemoteDebugGrantsWhileSameHostPreservesThem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val initialConfig = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok-a")
        val fullGrants =
            DebugSharingSettings(
                enabled = true,
                includeScreenshot = true,
                includeLogcat = true,
                autoUploadOnError = true,
                remoteInspectionEnabled = true,
                remoteControlEnabled = true,
                remoteRecordingEnabled = true,
            )
        val container =
            createContainer(
                dispatcher = dispatcher,
                initialConfig = initialConfig,
                initialDebugSettings = fullGrants,
            )
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        // 1. Reconnecting to the same host (different case) preserves all grants.
        vm.connectToVm(ConnectionConfig(host = "DEV-VM.TS.NET", port = 7501, token = "tok-a2"))
        advanceUntilIdle()

        assertEquals(fullGrants, vm.debugController.debugSettings.value)
        assertEquals(fullGrants, container.fakeSettings.loadDebugSharingSettings())

        // 2. Connecting to a different VM host revokes remote grants + auto-upload while keeping
        // enabled.
        vm.connectToVm(ConnectionConfig(host = "other-vm.ts.net", port = 7501, token = "tok-b"))
        advanceUntilIdle()

        val afterRevoke = vm.debugController.debugSettings.value
        assertTrue(afterRevoke.enabled)
        assertFalse(afterRevoke.remoteInspectionEnabled)
        assertFalse(afterRevoke.remoteControlEnabled)
        assertFalse(afterRevoke.remoteRecordingEnabled)
        assertFalse(afterRevoke.autoUploadOnError)
        assertEquals(afterRevoke, container.fakeSettings.loadDebugSharingSettings())
    }

    @Test
    fun onClearedClosesRepoCancelsInFlightWorkAndAllowsFreshSecondViewModel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val config = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok")
        val container = createContainer(dispatcher = dispatcher, initialConfig = config)
        val (vm1, store1) = createManagedViewModel(container)
        advanceUntilIdle()

        val socket1 = container.fakeApi.openedSockets.single()
        socket1.deliverOpen()
        val tab = sampleTab(id = "tab-1")
        socket1.deliverEvent(WsServerEvent.Snapshot(tabs = listOf(tab)))
        advanceUntilIdle()

        // Seed a PTY session and in-flight repository coroutines (loadOlderMessages +
        // toolCallDetails).
        vm1.ptySessions.getOrCreate("pty-1", config, TerminalThemePalette.Dark)
        assertEquals(1, vm1.ptySessions.sessionCount)

        val olderPageGate = CompletableDeferred<TabMessagesResponse>()
        var olderPageCancelled = false
        container.fakeApi.onGetTabMessages = {
            try {
                olderPageGate.await()
            } finally {
                if (!olderPageGate.isCompleted) olderPageCancelled = true
            }
        }
        val toolDetailsGate = CompletableDeferred<ToolCallItem>()
        var toolDetailsCancelled = false
        container.fakeApi.onGetToolCallDetails = {
            try {
                toolDetailsGate.await()
            } finally {
                if (!toolDetailsGate.isCompleted) toolDetailsCancelled = true
            }
        }
        val subscribeSyncId =
            socket1.sentFrames
                .mapNotNull { frame ->
                    Regex("\"syncId\"\\s*:\\s*(\\d+)").find(frame)?.groupValues?.get(1)?.toLong()
                }
                .last()
        socket1.deliverEvent(
            WsServerEvent.TabSync(
                mode = TabSyncMode.RESET,
                tab = tab,
                tabId = "tab-1",
                messages = listOf(ChatMessage(id = "msg-1", tabId = "tab-1", text = "hi")),
                hasMore = true,
                seq = 10L,
                syncId = subscribeSyncId,
            ),
        )
        advanceUntilIdle()
        vm1.repo.loadOlderMessages("tab-1")
        vm1.repo.loadToolCallDetails("tab-1", "msg-1", "tc-1")
        advanceUntilIdle()

        // Move vm1 to background so api.isAppInForeground returns false before clear.
        vm1.onForegroundChanged(false)
        assertFalse(container.fakeApi.isAppInForeground())

        // Clear ViewModel via ViewModelStore (invokes real MainViewModel.onCleared()).
        val countBeforeClear = vm1.debugController.debugEventCount.value
        val revisionBeforeClear = vm1.debugController.debugEventRevision.value
        store1.clear()
        openStores.remove(store1)
        advanceTimeBy(30_000L)
        advanceUntilIdle()

        assertTrue("Active WebSocket should be closed/cancelled on clear", socket1.closed)
        assertTrue("In-flight loadOlderMessages coroutine should be cancelled", olderPageCancelled)
        assertTrue("In-flight toolCallDetails coroutine should be cancelled", toolDetailsCancelled)
        assertEquals(0, vm1.ptySessions.sessionCount)
        assertEquals(1, container.fakeDebugPlatform.discardFinishedCount)
        assertTrue(
            "Cleared repo must detach its foreground probe from app-scoped api",
            container.fakeApi.isAppInForeground(),
        )

        // Detached DebugRecorder listener must not update the cleared ViewModel's counters.
        container.debugRecorder.record("test", "after_clear", "must not leak into vm1")
        assertEquals(countBeforeClear, vm1.debugController.debugEventCount.value)
        assertEquals(revisionBeforeClear, vm1.debugController.debugEventRevision.value)

        // Creating a second ViewModel from the same AppContainer gets a fresh, working repository.
        val (vm2, store2) = createManagedViewModel(container)
        advanceUntilIdle()

        assertNotSame(vm1.repo, vm2.repo)
        assertNotSame(vm1.ptySessions, vm2.ptySessions)
        assertEquals(2, container.fakeApi.openedSockets.size)

        val socket2 = container.fakeApi.openedSockets.last()
        socket2.deliverOpen()
        socket2.deliverEvent(WsServerEvent.Snapshot(tabs = listOf(sampleTab(id = "tab-fresh"))))
        advanceUntilIdle()

        assertEquals(ConnectionState.CONNECTED, vm2.chromeState.value.connectionState)
        assertEquals(listOf("tab-fresh"), vm2.chromeState.value.tabs.map { it.id })

        // Transient drop schedules a reconnect timer; clearing vm2 cancels it so no new socket
        // opens.
        socket2.deliverClosed("transient", null)
        store2.clear()
        openStores.remove(store2)
        advanceTimeBy(30_000L)
        advanceUntilIdle()
        assertEquals(
            "No post-clear reconnect socket should be opened",
            2,
            container.fakeApi.openedSockets.size,
        )
    }

    @Test
    fun autoUploadOnOperationalErrorEnforcesCooldownAndPreconditions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val config = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok")
        val container =
            createContainer(
                dispatcher = dispatcher,
                initialConfig = config,
                initialDebugSettings =
                    DebugSharingSettings(enabled = true, autoUploadOnError = true),
            )
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        // 1. Disconnected -> operational error must NOT upload.
        vm.repo.showBanner("error while disconnected")
        advanceUntilIdle()
        assertEquals(0, container.fakeApi.uploadedDumps.size)

        // Connect the WebSocket.
        container.fakeApi.openedSockets.single().deliverOpen()
        advanceUntilIdle()
        assertEquals(ConnectionState.CONNECTED, vm.chromeState.value.connectionState)

        // 2. Disabled auto-upload -> must NOT upload.
        vm.debugController.updateDebugSettings { it.copy(autoUploadOnError = false) }
        vm.repo.showBanner("error while disabled")
        advanceUntilIdle()
        assertEquals(0, container.fakeApi.uploadedDumps.size)

        // 3. Enabled + connected -> first error uploads.
        vm.debugController.updateDebugSettings { it.copy(enabled = true, autoUploadOnError = true) }
        container.nowMs = 1_000L
        vm.repo.showBanner("first error")
        advanceUntilIdle()
        assertEquals(1, container.fakeApi.uploadedDumps.size)
        assertTrue(container.fakeApi.uploadedDumps.last().note?.contains("first error") == true)

        // 4. Second error within 60s cooldown is suppressed.
        container.nowMs += DebugController.AUTO_UPLOAD_COOLDOWN_MS - 1L
        vm.repo.showBanner("suppressed error")
        advanceUntilIdle()
        assertEquals(1, container.fakeApi.uploadedDumps.size)

        // 5. After advancing clock past 60s, the next error triggers a second upload.
        container.nowMs += 2L
        vm.repo.showBanner("second error")
        advanceUntilIdle()
        assertEquals(2, container.fakeApi.uploadedDumps.size)
        assertTrue(container.fakeApi.uploadedDumps.last().note?.contains("second error") == true)
    }

    @Test
    fun tabCloseFinishedClosedTabsReviveAndForegroundForwardingInvariants() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val config = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok")
        val container = createContainer(dispatcher = dispatcher, initialConfig = config)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        val socket = container.fakeApi.openedSockets.single()
        socket.deliverOpen()

        val pinnedFinished = sampleTab(id = "tab-pinned", status = TabStatus.DONE, pinned = true)
        val unpinnedFinished =
            sampleTab(
                id = "tab-done",
                status = TabStatus.DONE,
                pinned = false,
                agent = AgentKind.Claude,
            )
        val activeIdle = sampleTab(id = "tab-idle", status = TabStatus.IDLE, pinned = false)
        socket.deliverEvent(
            WsServerEvent.Snapshot(tabs = listOf(pinnedFinished, unpinnedFinished, activeIdle)),
        )
        advanceUntilIdle()

        // Seed PTY session, skills, and composer/edit attachments on both finished tabs.
        val skillId = SkillRegistry.all.first().id
        val seedAttachment =
            MessageAttachment(
                id = "att_seed",
                mimeType = "image/png",
                bytes = 128L,
                name = "shot.png",
            )
        vm.skills.toggle(pinnedFinished.id, skillId)
        vm.skills.toggle(unpinnedFinished.id, skillId)
        vm.attachments.seedReady(pinnedFinished.id, listOf(seedAttachment))
        vm.attachments.seedReady(unpinnedFinished.id, listOf(seedAttachment))
        vm.editAttachments.seedReady(unpinnedFinished.id, listOf(seedAttachment))
        vm.ptySessions.getOrCreate(unpinnedFinished.id, config, TerminalThemePalette.Dark)
        assertEquals(1, vm.ptySessions.sessionCount)

        // 1. closeFinishedTabs skips pinned finished tab, closes unpinned finished tab, cleans up
        // PTY, skills, and pending composer/edit attachments.
        var archivedCallback: List<TabRecord>? = null
        vm.closeFinishedTabs { archivedCallback = it }
        advanceUntilIdle()

        assertEquals(listOf(unpinnedFinished.id), container.fakeApi.deletedTabIds)
        assertEquals(listOf(unpinnedFinished.id), archivedCallback?.map { it.id })
        assertEquals(0, vm.ptySessions.sessionCount)
        assertTrue(vm.skills.activeSkills(unpinnedFinished.id).isEmpty())
        assertTrue(vm.attachments.pendingByTab.value[unpinnedFinished.id].isNullOrEmpty())
        assertTrue(vm.editAttachments.pendingByTab.value[unpinnedFinished.id].isNullOrEmpty())
        assertEquals(1, vm.attachments.pendingByTab.value[pinnedFinished.id]?.size)
        assertEquals(listOf(skillId), vm.skills.activeSkills(pinnedFinished.id).map { it.id })

        // 2. closedTabsController.revive deduplicates concurrent calls and clears revivingTabId on
        // failure.
        val reviveGate = CompletableDeferred<ReviveTabResponse>()
        container.fakeApi.onReviveClosedTab = { _ -> reviveGate.await() }

        vm.closedTabsController.revive("closed-1")
        assertEquals("closed-1", vm.closedTabsController.revivingTabId.value)
        // Duplicate call while in flight must be ignored.
        vm.closedTabsController.revive("closed-2")
        advanceUntilIdle()
        assertEquals(listOf("closed-1"), container.fakeApi.reviveRequests)
        assertEquals("closed-1", vm.closedTabsController.revivingTabId.value)

        // Failure clears revivingTabId cleanly.
        reviveGate.completeExceptionally(IOException("revive failed"))
        advanceUntilIdle()
        assertNull(vm.closedTabsController.revivingTabId.value)

        // 3. onForegroundChanged forwards to repo and ptySessions.
        val ptySession = vm.ptySessions.getOrCreate("pty-fg", config, TerminalThemePalette.Dark)
        assertNotNull(ptySession)

        vm.onForegroundChanged(false)
        assertFalse(container.fakeApi.isAppInForeground())

        // Drop socket while backgrounded; returning to foreground should reconnect repo.
        socket.deliverClosed("network drop", null)
        advanceUntilIdle()
        assertEquals(1, container.fakeApi.openedSockets.size)

        vm.onForegroundChanged(true)
        advanceUntilIdle()
        assertTrue(container.fakeApi.isAppInForeground())
        assertEquals(2, container.fakeApi.openedSockets.size)
    }

    @Test
    fun chatFeedStoreSurvivesRoutesAndTabSwitchesPrunesDeletedTabsAndClearsOnCleared() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val config = ConnectionConfig(host = "feed-vm.ts.net", port = 7501, token = "tok")
        val container = createContainer(dispatcher = dispatcher, initialConfig = config)
        val (vm, store) = createManagedViewModel(container)
        advanceUntilIdle()

        val tabA = sampleTab(id = "tab-a")
        val tabB = sampleTab(id = "tab-b")
        val ptyTab = sampleTab(id = "tab-pty", agent = AgentKind.Shell, shellMode = ShellMode.PTY)
        val socket = container.fakeApi.openedSockets.single()
        socket.deliverOpen()
        socket.deliverEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabA, tabB, ptyTab),
                activeTabId = tabA.id,
            ),
        )
        val subA =
            socket.sentFrames
                .mapNotNull {
                    runCatching { decodeAgentsTermJson<WsClientMessage>(it) }.getOrNull()
                }
                .filterIsInstance<WsClientMessage.TabSubscribe>()
                .last { it.tabId == tabA.id }
        socket.deliverEvent(
            WsServerEvent.TabSync(
                tabId = tabA.id,
                mode = TabSyncMode.RESET,
                syncId = subA.syncId,
                tab = tabA,
                messages =
                    listOf(
                        ChatMessage(
                            id = "m_a1",
                            tabId = tabA.id,
                            role = MessageRole.ASSISTANT,
                            text = "Hello from `TabA`",
                            status = MessageStatus.COMPLETE,
                        ),
                    ),
                seq = 1L,
            ),
        )
        advanceUntilIdle()

        val initialFeedA = vm.activeChatFeed.value
        assertEquals(tabA.id, initialFeedA.tabId)
        assertTrue(initialFeedA.snapshot.items.isNotEmpty())
        val initialEntryA = vm.chatFeedStore.existingEntryOrNull(tabA.id)
        assertNotNull(initialEntryA)

        // Opening Settings or Connect and returning keeps Tab A's entry & snapshot intact.
        vm.openAppSettings()
        assertTrue(vm.route.value is AppRoute.Settings)
        vm.closeAppSettings()
        assertEquals(AppRoute.Workspace, vm.route.value)
        assertEquals(initialEntryA, vm.chatFeedStore.existingEntryOrNull(tabA.id))
        assertEquals(initialFeedA, vm.activeChatFeed.value)

        vm.openConnectionSettings()
        assertTrue(vm.route.value is AppRoute.Connect)
        vm.closeConnectionSettingsIfConfigured()
        assertEquals(AppRoute.Workspace, vm.route.value)
        assertEquals(initialEntryA, vm.chatFeedStore.existingEntryOrNull(tabA.id))

        // Switching to Tab B -> PTY -> Tab A preserves Tab A's pipeline and renderCache.
        vm.selectTab(tabB.id)
        assertEquals(tabB.id, vm.activeChatFeed.value.tabId)
        vm.selectTab(ptyTab.id)
        assertNull(vm.activeChatFeed.value.tabId)
        vm.selectTab(tabA.id)
        assertEquals(tabA.id, vm.activeChatFeed.value.tabId)
        assertEquals(initialEntryA, vm.chatFeedStore.existingEntryOrNull(tabA.id))
        assertEquals(initialFeedA.snapshot.items, vm.activeChatFeed.value.snapshot.items)

        // Deleting Tab B prunes its cached entry and pending composer/edit attachments immediately.
        val tabBAttachment =
            MessageAttachment(
                id = "att_tab_b",
                mimeType = "image/png",
                bytes = 64L,
                name = "b.png",
            )
        vm.attachments.seedReady(tabB.id, listOf(tabBAttachment))
        vm.editAttachments.seedReady(tabB.id, listOf(tabBAttachment))
        vm.attachments.seedReady(tabA.id, listOf(tabBAttachment))
        assertNotNull(vm.chatFeedStore.existingEntryOrNull(tabB.id))
        vm.deleteTab(tabB.id)
        advanceUntilIdle()
        assertNull(vm.chatFeedStore.existingEntryOrNull(tabB.id))
        assertTrue(vm.attachments.pendingByTab.value[tabB.id].isNullOrEmpty())
        assertTrue(vm.editAttachments.pendingByTab.value[tabB.id].isNullOrEmpty())
        assertEquals(1, vm.attachments.pendingByTab.value[tabA.id]?.size)
        assertNotNull(vm.chatFeedStore.existingEntryOrNull(tabA.id))

        // ViewModel.onCleared() closes ChatFeedStore and clears all cached tabs.
        store.clear()
        assertEquals(0, vm.chatFeedStore.cachedTabCount)
        assertNull(vm.activeChatFeed.value.tabId)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun overlayStateAndPtyTelemetryFlowIntoRemoteAppState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val config = ConnectionConfig(host = "overlay-vm.ts.net", port = 7501, token = "secret-tok")
        val container =
            createContainer(
                dispatcher = dispatcher,
                initialConfig = config,
                initialDebugSettings =
                    DebugSharingSettings(
                        enabled = true,
                        remoteInspectionEnabled = true,
                    ),
            )
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        val socket = container.fakeApi.openedSockets.single()
        socket.deliverOpen()
        val ptyTab = sampleTab(id = "tab-pty", agent = AgentKind.Shell, shellMode = ShellMode.PTY)
        socket.deliverEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(ptyTab),
                activeTabId = ptyTab.id,
            ),
        )
        advanceUntilIdle()

        vm.ptySessions.getOrCreate(ptyTab.id, config, TerminalThemePalette.Dark)
        vm.updateOverlayState(activeModal = WorkspaceModal.NewTab.debugName, drawerOpen = true)

        socket.deliverEvent(
            WsServerEvent.AppStateRequest(
                requestId = "req-overlay-1",
                command = "state",
            ),
        )
        advanceUntilIdle()

        val resp1 =
            socket.sentFrames
                .mapNotNull {
                    runCatching { decodeAgentsTermJson<WsClientMessage>(it) }.getOrNull()
                }
                .filterIsInstance<WsClientMessage.AppStateResponse>()
                .last { it.requestId == "req-overlay-1" }
        assertTrue(resp1.ok)
        val result1 = resp1.result as Map<String, Any?>
        val ui1 = result1["ui"] as Map<String, Any?>
        assertEquals("workspace", ui1["screen"])
        assertEquals("new_tab", ui1["activeModal"])
        assertEquals(true, ui1["drawerOpen"])
        val workspace1 = result1["workspace"] as Map<String, Any?>
        val ptySessions1 = workspace1["ptySessions"] as Map<String, Any?>
        val ptyMeta = ptySessions1["tab-pty"] as Map<String, Any?>
        assertEquals("IDLE", ptyMeta["connectionState"])
        assertEquals(0, (ptyMeta["cols"] as Number).toInt())
        assertEquals(0, (ptyMeta["rows"] as Number).toInt())
        assertEquals(0L, (ptyMeta["appliedSeq"] as Number).toLong())
        assertTrue(socket.sentFrames.none { it.contains("secret-tok") })

        vm.updateOverlayState(activeModal = null, drawerOpen = false)
        socket.deliverEvent(
            WsServerEvent.AppStateRequest(
                requestId = "req-overlay-2",
                command = "state",
            ),
        )
        advanceUntilIdle()

        val resp2 =
            socket.sentFrames
                .mapNotNull {
                    runCatching { decodeAgentsTermJson<WsClientMessage>(it) }.getOrNull()
                }
                .filterIsInstance<WsClientMessage.AppStateResponse>()
                .last { it.requestId == "req-overlay-2" }
        val ui2 = (resp2.result as Map<String, Any?>)["ui"] as Map<String, Any?>
        assertNull(ui2["activeModal"])
        assertEquals(false, ui2["drawerOpen"])
    }

    @Test
    fun newTabControllerCachesUnfilteredDirectoriesAndInvalidatesOnFallbackAndHostChange() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val configA = ConnectionConfig(host = "vm-a.ts.net", port = 7501, token = "tok-a")
            val container = createContainer(dispatcher = dispatcher, initialConfig = configA)
            val (vm, _) = createManagedViewModel(container)
            advanceUntilIdle()
            val socketA = container.fakeApi.openedSockets.single()
            socketA.deliverOpen()
            socketA.deliverEvent(
                WsServerEvent.Snapshot(
                    server = ServerInfo(version = "1.0.0", defaultCwd = "/home/ned"),
                ),
            )
            advanceUntilIdle()

            val controller = vm.newTabController
            assertNull(controller.cachedDirectories("/home/ned"))
            assertNull(controller.cachedDirectories(null))
            assertNull(controller.cachedDirectories("   "))

            val homeListingV1 =
                FsListResponse(
                    exists = true,
                    path = "/home/ned",
                    parent = "/home",
                    directories = listOf(FsDirectoryEntry("alpha", "/home/ned/alpha")),
                    totalCount = 1,
                )
            val homeListingV2 =
                homeListingV1.copy(
                    directories =
                        listOf(
                            FsDirectoryEntry("alpha", "/home/ned/alpha"),
                            FsDirectoryEntry("beta", "/home/ned/beta"),
                        ),
                    totalCount = 2,
                )
            val worktreeListing =
                FsListResponse(
                    exists = true,
                    path = "/home/ned/worktree-old",
                    parent = "/home/ned",
                    directories = listOf(FsDirectoryEntry("src", "/home/ned/worktree-old/src")),
                    totalCount = 1,
                )

            var worktreeDeleted = false
            var homeVersion = 1
            val hostSwitchGate = CompletableDeferred<FsListResponse>()
            var gatePath: String? = null
            container.fakeApi.onListDirectories = { _, path, query, _ ->
                when {
                    path == gatePath -> hostSwitchGate.await()
                    !query.isNullOrBlank() ->
                        FsListResponse(
                            exists = true,
                            path = path ?: "/home/ned",
                            parent = "/home",
                            directories =
                                listOf(FsDirectoryEntry("filtered", "/home/ned/filtered")),
                            totalCount = 1,
                        )
                    path == "/home/ned/worktree-old" && worktreeDeleted ->
                        FsListResponse(exists = false, path = "/home/ned/worktree-old")
                    path == "/home/ned/worktree-old" -> worktreeListing
                    path == "/home/ned" || path == "/home/ned/" || path == null ->
                        if (homeVersion == 1) homeListingV1 else homeListingV2
                    else ->
                        FsListResponse(
                            exists = true,
                            path = path,
                            parent = "/home/ned",
                            directories = emptyList(),
                            totalCount = 0,
                        )
                }
            }

            // 1. Initial load populates normalized cache key.
            assertEquals(
                homeListingV1,
                controller.loadInitialDirectories("/home/ned/").getOrThrow(),
            )
            assertEquals(homeListingV1, controller.cachedDirectories("/home/ned"))
            assertEquals(homeListingV1, controller.cachedDirectories("/home/ned/"))

            // 2. Filtered or custom-limited requests do not overwrite the unfiltered cache.
            controller.loadDirectories("/home/ned", query = "fil").getOrThrow()
            assertEquals(homeListingV1, controller.cachedDirectories("/home/ned"))
            controller.loadDirectories("/home/ned", limit = 5).getOrThrow()
            assertEquals(homeListingV1, controller.cachedDirectories("/home/ned"))

            // 3. Stale-while-revalidate refresh updates cached directories in place.
            homeVersion = 2
            assertEquals(
                homeListingV2,
                controller.loadInitialDirectories("/home/ned").getOrThrow(),
            )
            assertEquals(homeListingV2, controller.cachedDirectories("/home/ned"))

            // 4. Fallback to home when a previously cached path is deleted evicts the stale key.
            controller.loadDirectories("/home/ned/worktree-old").getOrThrow()
            assertEquals(worktreeListing, controller.cachedDirectories("/home/ned/worktree-old"))
            worktreeDeleted = true
            val fallbackResult =
                controller.loadInitialDirectories("/home/ned/worktree-old").getOrThrow()
            assertEquals("/home/ned", fallbackResult.path)
            assertNull(controller.cachedDirectories("/home/ned/worktree-old"))
            assertEquals(homeListingV2, controller.cachedDirectories("/home/ned"))

            // 5. Bounded LRU evicts least-recently-used entries beyond 16 cached paths.
            for (idx in 1..18) {
                controller.loadDirectories("/home/ned/dir-$idx").getOrThrow()
            }
            assertNull(controller.cachedDirectories("/home/ned/dir-1"))
            assertNull(controller.cachedDirectories("/home/ned/dir-2"))
            assertNotNull(controller.cachedDirectories("/home/ned/dir-18"))

            // 6. Host change invalidates cache and ignores in-flight responses from the old host.
            gatePath = "/home/ned/in-flight"
            val inFlightJob = launch { controller.loadDirectories("/home/ned/in-flight") }
            advanceUntilIdle()

            val configB = ConnectionConfig(host = "vm-b.ts.net", port = 7501, token = "tok-b")
            vm.connectToVm(configB)
            advanceUntilIdle()
            assertNull(controller.cachedDirectories("/home/ned/dir-18"))

            hostSwitchGate.complete(
                FsListResponse(
                    exists = true,
                    path = "/home/ned/in-flight",
                    parent = "/home/ned",
                    directories = listOf(FsDirectoryEntry("stale", "/home/ned/in-flight/stale")),
                ),
            )
            inFlightJob.join()
            assertNull(controller.cachedDirectories("/home/ned/in-flight"))
        }

    @Test
    fun switchToSavedVmRevokesDebugAccessAndPreservesActiveVmOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val towerConfig = ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok-a")
        val piVm =
            SavedVmHost(
                host = "100.96.232.23",
                port = 7501,
                token = "tok-pi",
                hostname = "raspberrypi",
                sshHost = "raspberrypi.tail1234.ts.net",
                sshUsername = "pi",
                sshPort = 22,
                sshAuthMethodKey = SshAuthMethod.TAILSCALE_SSH.storageKey,
                lastConnectedAtMs = 5_000L,
            )
        val container =
            createContainer(
                dispatcher = dispatcher,
                initialConfig = towerConfig,
                initialDebugSettings =
                    DebugSharingSettings(
                        enabled = true,
                        remoteInspectionEnabled = true,
                        remoteControlEnabled = true,
                    ),
            )
        container.fakeSettings.saveVmHost(
            SavedVmHost(
                host = towerConfig.host,
                port = towerConfig.port,
                token = towerConfig.token,
                hostname = "thinktower",
                lastConnectedAtMs = 10_000L,
            ),
        )
        container.fakeSettings.saveVmHost(piVm)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        // Establish active connection to ThinkTower.
        val towerSocket = container.fakeApi.openedSockets.last()
        towerSocket.deliverOpen()
        advanceUntilIdle()
        assertEquals(ConnectionState.CONNECTED, vm.chromeState.value.connectionState)

        // 1. Failing to reach Raspberry Pi surfaces a switch error WITHOUT breaking ThinkTower
        //    or revoking its active debug-sharing permissions.
        container.fakeApi.nextGetInfoError = IllegalStateException("Connection refused")
        var switchedCallbackCount = 0
        vm.vmSwitcherController.switchTo(piVm) { switchedCallbackCount++ }
        advanceUntilIdle()

        assertEquals(0, switchedCallbackCount)
        assertEquals(piVm.key, vm.vmSwitcherController.switchState.value.failedHostKey)
        assertTrue(
            vm.vmSwitcherController.switchState.value.errorMessage
                .orEmpty()
                .contains("Connection refused"),
        )
        assertEquals(ConnectionState.CONNECTED, vm.chromeState.value.connectionState)
        assertEquals(towerConfig.host, vm.chromeState.value.config.host)
        assertTrue(vm.debugController.debugSettings.value.remoteInspectionEnabled)

        // 2. Once Raspberry Pi is reachable, 1-tap switch succeeds, revokes remote debug
        //    access for the previous VM before persisting, updates SSH profile, and exits Notes.
        container.fakeApi.nextGetInfoError = null
        vm.notesNav.selectNotesTab()
        assertTrue(vm.notesNav.isNotesSelected.value)
        container.nowMs = 20_000L
        vm.vmSwitcherController.switchTo(piVm) { switchedCallbackCount++ }
        advanceUntilIdle()

        assertEquals(1, switchedCallbackCount)
        assertNull(vm.vmSwitcherController.switchState.value.errorMessage)
        assertEquals(piVm.host, vm.chromeState.value.config.host)
        assertFalse(vm.notesNav.isNotesSelected.value)
        assertFalse(vm.debugController.debugSettings.value.remoteInspectionEnabled)
        assertFalse(vm.debugController.debugSettings.value.remoteControlEnabled)
        assertEquals("raspberrypi.tail1234.ts.net", vm.sshProfile.value.host)
        assertEquals("pi", vm.sshProfile.value.username)
        assertEquals(piVm.key, vm.vmSwitcherController.savedVmHosts.value.first().key)
    }

    @Test
    fun switchToSavedVmWithoutTokenOpensPrefilledConnectScreen() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val towerConfig = ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok-a")
        val piNoToken =
            SavedVmHost(
                host = "100.96.232.23",
                port = 7501,
                token = "",
                hostname = "raspberrypi",
                sshHost = "raspberrypi.tail1234.ts.net",
                sshUsername = "pi",
                lastConnectedAtMs = 5_000L,
            )
        val container = createContainer(dispatcher = dispatcher, initialConfig = towerConfig)
        container.fakeSettings.saveVmHost(piNoToken)
        val (vm, _) = createManagedViewModel(container)
        advanceUntilIdle()

        var dismissed = false
        vm.vmSwitcherController.switchTo(piNoToken) { dismissed = true }
        advanceUntilIdle()

        assertTrue(dismissed)
        assertEquals(piNoToken, vm.vmSwitcherController.pendingSavedVm.value)
        assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
    }

    @Test
    fun hostHealthDetailsPrefetchDeduplicatesCachesWarmReopenAndEvictsOnEndpointChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val configA = ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok-a")
        val configB = ConnectionConfig(host = "100.96.232.23", port = 7501, token = "tok-b")
        val container = createContainer(dispatcher = dispatcher, initialConfig = configA)
        val firstGate = CompletableDeferred<HostHealthDetailsResponse>()
        val secondGate = CompletableDeferred<HostHealthDetailsResponse>()
        var apiCalls = 0
        val healthA =
            HostHealth(
                cpuPercent = 24.0,
                cpuCores = 20,
                loadAvg1m = 1.8,
                cpuLevel = HostHealthLevel.NORMAL,
                cpuLevelSince = 1_000L,
                memoryUsedBytes = 8L * 1024 * 1024 * 1024,
                memoryTotalBytes = 64L * 1024 * 1024 * 1024,
                memoryPercent = 12.5,
                memoryLevel = HostHealthLevel.NORMAL,
                memoryLevelSince = 1_000L,
                historyIntervalSecs = 180,
                historyWindowSecs = 21_600,
                sampledAt = 10_000L,
            )
        val respA1 =
            HostHealthDetailsResponse(
                health = healthA,
                swapUsedBytes = 0L,
                swapTotalBytes = 8L * 1024 * 1024 * 1024,
                diskUsedBytes = 100L * 1024 * 1024 * 1024,
                diskAvailableBytes = 900L * 1024 * 1024 * 1024,
                diskTotalBytes = 1_000L * 1024 * 1024 * 1024,
                uptimeSecs = 3600L,
            )
        val respA2 = respA1.copy(health = healthA.copy(cpuPercent = 55.0), uptimeSecs = 3700L)
        val respB =
            respA1.copy(
                health = healthA.copy(cpuCores = 4, cpuPercent = 12.0),
                uptimeSecs = 120L,
            )
        container.fakeApi.onGetHostHealthDetails = { cfg ->
            apiCalls += 1
            when {
                cfg.host == configB.host -> respB
                apiCalls == 1 -> firstGate.await()
                else -> secondGate.await()
            }
        }

        val (vm, _) = createManagedViewModel(container)
        val controller = vm.hostHealthDetailsController
        assertNull(controller.cachedDetails())
        assertTrue(controller.needsRefreshForOpen())

        // Prefetch followed by loadForOpen while in-flight shares a single HTTP call.
        controller.prefetch()
        val openDeferred = async { controller.loadForOpen() }
        advanceUntilIdle()
        assertEquals(1, apiCalls)
        firstGate.complete(respA1)
        assertEquals(respA1, openDeferred.await().getOrThrow())
        assertEquals(respA1, controller.cachedDetails())

        // Immediate reopen within freshness window serves cache with zero extra HTTP call.
        assertFalse(controller.needsRefreshForOpen())
        assertEquals(respA1, controller.loadForOpen().getOrThrow())
        assertEquals(1, apiCalls)

        // After freshness window expires, warm cache remains readable while refresh runs.
        container.nowMs += HostHealthDetailsController.OPEN_FRESHNESS_WINDOW_MS + 500L
        assertEquals(respA1, controller.cachedDetails())
        assertTrue(controller.needsRefreshForOpen())
        controller.prefetch()
        advanceUntilIdle()
        assertEquals(2, apiCalls)

        // Switching VM endpoint while previous fetch is in-flight evicts old cache and prevents
        // stale responses from polluting the new VM's cache.
        vm.connectToVm(configB)
        advanceUntilIdle()
        assertNull(controller.cachedDetails())
        secondGate.complete(respA2)
        advanceUntilIdle()
        assertNull(controller.cachedDetails())

        assertEquals(respB, controller.loadForOpen().getOrThrow())
        assertEquals(respB, controller.cachedDetails())
    }

    private fun sampleTab(
        id: String,
        status: TabStatus = TabStatus.IDLE,
        pinned: Boolean = false,
        agent: AgentKind = AgentKind.Claude,
        shellMode: ShellMode? = null,
    ): TabRecord =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = agent,
            cwd = "/tmp",
            status = status,
            pinned = pinned,
            shellMode = shellMode,
        )
}

internal class TestAppContainer(
    private val dispatcher: CoroutineDispatcher,
    private val artifactCacheDir: File,
    initialConfig: ConnectionConfig = ConnectionConfig(),
    initialDebugSettings: DebugSharingSettings = DebugSharingSettings(),
) : AppContainer {
    var nowMs: Long = 10_000L

    val fakeSettings =
        InMemoryAppSettings(
            connection = initialConfig,
            debugSettings = initialDebugSettings,
        )
    override val settings: AppSettings = fakeSettings
    override val debugRecorder: DebugRecorder = DebugRecorder()
    override val jankStatsTracker: JankStatsTracker =
        JankStatsTracker(debugRecorder = debugRecorder)
    val fakeApi = FakeViewModelApiClient(debugRecorder)
    override val api: AgentsTermApiClient = fakeApi
    val fakeNetworkMonitor = FakeNetworkConnectivityMonitor()
    override val networkMonitor: NetworkConnectivityMonitor = fakeNetworkMonitor
    override val sshClient: SshBootstrapClient = SshBootstrapClient(settings, debugRecorder)
    val fakePtyClient = FakePtySocketClient()
    override val ptySocketClient: PtySocketClient = fakePtyClient
    val fakeDesktopClient = FakeDesktopSocketClient()
    override val appReleaseFetcher: AppReleaseFetcher =
        object : AppReleaseFetcher {
            override suspend fun fetchLatestRelease(): Result<AppReleaseInfo> =
                Result.failure(UnsupportedOperationException("Not used"))
        }
    val fakeDebugPlatform = FakeDebugPlatform()
    override val debugPlatform: DebugPlatform = fakeDebugPlatform
    override val ioDispatcher: CoroutineDispatcher = dispatcher
    override val defaultDispatcher: CoroutineDispatcher = dispatcher
    override val mainDispatcher: CoroutineDispatcher = dispatcher
    override val clockMs: () -> Long = { nowMs }
    override val autoStartSideEffects: Boolean = false
    override val appVersionLabel: String = "test-0.1.0"

    override fun createRepository(onOperationalError: (String) -> Unit): AgentsTermRepository =
        AgentsTermRepository(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            onOperationalError = onOperationalError,
            clockMs = clockMs,
            ioDispatcher = ioDispatcher,
            networkMonitor = networkMonitor,
            // Fake WS handles in MainViewModelTest do not synthesize tab_sync replies across
            // advanceUntilIdle() calls; watchdog behavior is covered in :core-sync and chaos tests.
            syncWatchdogTimeoutMs = 0L,
        )

    override fun createPtySessionManager(): PtySessionManager =
        PtySessionManager(
            socketClient = ptySocketClient,
            debugRecorder = debugRecorder,
            // Fake PTY sockets never send Ready; avoid infinite watchdog loops on advanceUntilIdle.
            handshakeTimeoutMs = 0L,
            ioDispatcher = ioDispatcher,
        )

    override fun createDesktopController(
        repo: AgentsTermRepository,
        scope: CoroutineScope,
    ): DesktopController =
        DesktopController(
            repo = repo,
            api = api,
            stream =
                DesktopStreamSession(
                    socketClient = fakeDesktopClient,
                    ioDispatcher = ioDispatcher,
                    presentDispatcher = mainDispatcher,
                    // Fake desktop sockets never send an initial frame across advanceUntilIdle().
                    connectWatchdogTimeoutMs = 0L,
                ),
            scope = scope,
        )

    override fun createChatFeedStore(scope: CoroutineScope): ChatFeedStore =
        ChatFeedStore(
            scope = scope,
            ownerDispatcher = mainDispatcher,
            parseDispatcher = defaultDispatcher,
            clockMs = clockMs,
        )

    override fun createAttachmentImageStore(
        readConfig: () -> ConnectionConfig,
    ): AttachmentImageStore =
        AttachmentImageStore(
            cacheDir = null,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        ) { _, _ ->
            Result.failure(UnsupportedOperationException("Not used"))
        }

    override fun createAttachmentController(
        scope: CoroutineScope,
        images: AttachmentImageStore,
        showBanner: (String) -> Unit,
        readConfig: () -> ConnectionConfig,
    ): AttachmentController =
        AttachmentController(
            scope = scope,
            open = { _, _ -> { error("Not used") } },
            upload = { _, _, _, _ -> Result.failure(UnsupportedOperationException("Not used")) },
            onError = showBanner,
            workDispatcher = ioDispatcher,
        )

    override fun createArtifactController(
        readConfig: () -> ConnectionConfig,
        onArtifactUpdated: (String, HtmlArtifact) -> Unit,
    ): HtmlArtifactController =
        HtmlArtifactController(
            cacheDir = artifactCacheDir,
            api = api,
            readConfig = readConfig,
            onArtifactUpdated = onArtifactUpdated,
            debugRecorder = debugRecorder,
        )
}

internal class InMemoryAppSettings(
    private var connection: ConnectionConfig = ConnectionConfig(),
    private var debugSettings: DebugSharingSettings = DebugSharingSettings(),
) : AppSettings {
    private var lastTabId: String? = null
    private val lastTabIdsByHost = mutableMapOf<String, String>()
    private val lastCwds = mutableMapOf<String, String>()
    private val savedVms = mutableListOf<SavedVmHost>()
    private var appUpdateState = CachedAppUpdateState()
    private var sshProfile = SshProfile()
    private val hostFingerprints = mutableMapOf<String, String>()
    private val bootstrappedHosts = mutableSetOf<String>()
    private var ptyTheme = PtyTheme.FOLLOW_APP
    private var appTheme = AppThemeId.Default
    private var autoContinueInterruptedTabs = true
    private var lastDebugUpload = DebugDumpUploadState()

    override fun loadConnection(): ConnectionConfig = connection

    override fun saveConnection(config: ConnectionConfig) {
        connection = config
    }

    override fun loadLastTabId(): String? = lastTabId

    override fun saveLastTabId(tabId: String?) {
        lastTabId = tabId
    }

    override fun loadLastTabId(host: String, port: Int): String? =
        lastTabIdsByHost[savedVmHostKey(host, port)] ?: lastTabId

    override fun saveLastTabId(host: String, port: Int, tabId: String?) {
        lastTabId = tabId
        val key = savedVmHostKey(host, port)
        if (tabId == null) lastTabIdsByHost.remove(key) else lastTabIdsByHost[key] = tabId
    }

    override fun loadSavedVmHosts(): List<SavedVmHost> = savedVms.toList()

    override fun saveVmHost(entry: SavedVmHost): Boolean {
        val existing = savedVms.firstOrNull { it.key == entry.key }
        val merged =
            entry.copy(
                token = entry.token.ifBlank { existing?.token.orEmpty() },
                hostname = entry.hostname.ifBlank { existing?.hostname.orEmpty() },
                sshHost = entry.sshHost.ifBlank { existing?.sshHost.orEmpty() },
                sshUsername = entry.sshUsername.ifBlank { existing?.sshUsername.orEmpty() },
                sshPort =
                    if (entry.sshUsername.isNotBlank() || entry.sshHost.isNotBlank()) entry.sshPort
                    else existing?.sshPort ?: entry.sshPort,
                sshAuthMethodKey = entry.sshAuthMethodKey ?: existing?.sshAuthMethodKey,
                lastConnectedAtMs =
                    if (entry.lastConnectedAtMs > 0L) entry.lastConnectedAtMs
                    else existing?.lastConnectedAtMs ?: 0L,
            )
        savedVms.removeAll { it.key == entry.key }
        savedVms.add(merged)
        savedVms.sortByDescending { it.lastConnectedAtMs }
        while (savedVms.size > MAX_SAVED_VM_HOSTS) {
            savedVms.removeAt(savedVms.lastIndex)
        }
        return true
    }

    override fun removeSavedVmHost(host: String, port: Int) {
        val targetKey = savedVmHostKey(host, port)
        savedVms.removeAll { it.key == targetKey }
    }

    override fun loadLastCwd(host: String): String? = lastCwds[host]

    override fun saveLastCwd(host: String, cwd: String?) {
        if (cwd == null) lastCwds.remove(host) else lastCwds[host] = cwd
    }

    override fun loadAppUpdateState(): CachedAppUpdateState = appUpdateState

    override fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long) {
        appUpdateState =
            appUpdateState.copy(latestTag = latestTag, lastSuccessCheckMs = checkedAtMs)
    }

    override fun saveDismissedAppUpdateTag(tag: String?) {
        appUpdateState = appUpdateState.copy(dismissedTag = tag)
    }

    override fun loadSshProfile(): SshProfile = sshProfile

    override fun saveSshProfile(profile: SshProfile) {
        sshProfile = profile
    }

    override fun getTrustedHostFingerprint(host: String, port: Int): String? =
        hostFingerprints["$host:$port"]

    override fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String) {
        hostFingerprints["$host:$port"] = fingerprint
    }

    override fun clearTrustedHostFingerprint(host: String, port: Int) {
        hostFingerprints.remove("$host:$port")
    }

    override fun isHostBootstrapped(host: String): Boolean = host in bootstrappedHosts

    override fun markHostBootstrapped(host: String) {
        bootstrappedHosts += host
    }

    override fun loadPtyTheme(): PtyTheme = ptyTheme

    override fun savePtyTheme(theme: PtyTheme) {
        ptyTheme = theme
    }

    override fun loadAppTheme(): AppThemeId = appTheme

    override fun saveAppTheme(theme: AppThemeId) {
        appTheme = theme
    }

    override fun loadAutoContinueInterruptedTabs(): Boolean = autoContinueInterruptedTabs

    override fun saveAutoContinueInterruptedTabs(enabled: Boolean) {
        autoContinueInterruptedTabs = enabled
    }

    override fun loadDebugSharingSettings(): DebugSharingSettings = debugSettings

    override fun saveDebugSharingSettings(settings: DebugSharingSettings) {
        debugSettings = settings
    }

    override fun loadLastDebugUpload(): DebugDumpUploadState = lastDebugUpload

    override fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long) {
        lastDebugUpload =
            DebugDumpUploadState(
                lastDumpId = response.dumpId,
                lastRemoteDir = response.remoteDir,
                lastLatestSymlink = response.latestSymlink,
                lastUploadedAt = uploadedAt,
            )
    }
}

internal class FakeDebugPlatform : DebugPlatform {
    var discardFinishedCount = 0

    override val crashLog: CrashLogPlatform =
        object : CrashLogPlatform {
            override fun install() = Unit

            override fun hasLastCrash(): Boolean = false

            override fun readLastCrash(): String? = null

            override fun clearLastCrash() = Unit
        }

    override val recording: ScreenRecordingPlatform =
        object : ScreenRecordingPlatform {
            override fun cleanupStale() = Unit

            override fun stopAndDiscard(reason: String) = Unit

            override fun discardFinished() {
                discardFinishedCount++
            }

            override fun createRecorder(): ScreenRecorder =
                object : ScreenRecorder {
                    override suspend fun start(maxDurationMs: Long, fps: Int): ScreenRecording =
                        error("Not used")

                    override suspend fun stop(): ScreenRecording = error("Not used")

                    override fun current(): ScreenRecording? = null

                    override fun discard(recordingId: String?) = Unit
                }
        }

    override val deviceInfoSummary: String = "TestDevice"

    override fun clearExportedDebugBundles() = Unit

    override suspend fun exportDebugBundleZip(payload: DebugDumpUploadRequest): File =
        TestIo.tempFile("${payload.dumpId}.zip")

    override suspend fun collectLogcat(maxLines: Int): String? = null

    override fun currentActivity(): Activity? = null

    override suspend fun captureScreenshot(activity: Activity): String? = null

    override suspend fun showScreenshotToast(activity: Activity) = Unit

    override fun showControlToast(activity: Activity) = Unit

    override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    override fun createUiDriver(): AppUiDriver =
        object : AppUiDriver {
            override suspend fun snapshot(): UiSnapshot = error("Not used")

            override suspend fun stroke(
                x1: Int,
                y1: Int,
                x2: Int,
                y2: Int,
                durationMs: Long,
                holdMs: Long,
            ): UiWindow = error("Not used")

            override suspend fun setText(nodeId: Int, text: String, replace: Boolean) = Unit

            override suspend fun imeAction(nodeId: Int) = Unit

            override suspend fun pressBack(): BackOutcome = error("Not used")
        }

    override fun createArtifactPreviewRenderer(daemonHost: () -> String): ArtifactPreviewRenderer =
        ArtifactPreviewRenderer { _, _ ->
            ArtifactPreviewCapture(
                image = ArtifactPreviewImage(ByteArray(0), 1, 1),
                pageLoaded = true,
                viewport = null,
                console = emptyList(),
                webViewVersion = null,
            )
        }
}

internal class FakeNetworkConnectivityMonitor(
    @Volatile var online: Boolean = true,
) : NetworkConnectivityMonitor {
    private val mutableEvents =
        MutableSharedFlow<NetworkConnectivityEvent>(extraBufferCapacity = 16)
    override val events: Flow<NetworkConnectivityEvent> = mutableEvents
    val subscriptionCount: StateFlow<Int> = mutableEvents.subscriptionCount
    override val isOnline: Boolean
        get() = online

    fun emit(event: NetworkConnectivityEvent) {
        when (event) {
            NetworkConnectivityEvent.Lost -> online = false
            NetworkConnectivityEvent.Available,
            NetworkConnectivityEvent.Changed,
            NetworkConnectivityEvent.VpnChanged -> online = true
        }
        check(mutableEvents.tryEmit(event)) { "Network event buffer overflow for $event" }
    }

    override fun close() = Unit
}

internal class FakePtySocketClient : PtySocketClient {
    val openedRequests = CopyOnWriteArrayList<PtyConnectRequest>()
    private val openedSockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()

    override fun openPtySocket(request: PtyConnectRequest, listener: WebSocketListener): WebSocket {
        openedRequests += request
        val socket = NoOpWebSocket()
        openedSockets += socket to listener
        return socket
    }

    fun lastSocket(): WebSocket? = openedSockets.lastOrNull()?.first

    fun lastListener(): WebSocketListener? = openedSockets.lastOrNull()?.second
}

internal class FakeDesktopSocketClient : DesktopSocketClient {
    private val openedSockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
    val openedCount: Int
        get() = openedSockets.size

    override fun openDesktopStream(
        config: ConnectionConfig,
        listener: WebSocketListener,
    ): WebSocket {
        val socket = NoOpWebSocket()
        openedSockets += socket to listener
        return socket
    }

    fun lastSocket(): WebSocket? = openedSockets.lastOrNull()?.first

    fun lastListener(): WebSocketListener? = openedSockets.lastOrNull()?.second
}

internal class FakeViewModelApiClient(
    debugRecorder: DebugRecorder,
) : AgentsTermApiClient(debugRecorder) {
    val openedSockets = CopyOnWriteArrayList<FakeSocketHandle>()
    val uploadedDumps = CopyOnWriteArrayList<DebugDumpUploadRequest>()
    val deletedTabIds = CopyOnWriteArrayList<String>()
    val reviveRequests = CopyOnWriteArrayList<String>()

    var nextGetInfoError: Throwable? = null
    var onGetTabMessages: (suspend () -> TabMessagesResponse)? = null
    var onGetToolCallDetails: (suspend () -> ToolCallItem)? = null
    var onReviveClosedTab: (suspend (String) -> ReviveTabResponse)? = null
    var onListDirectories: (suspend (ConnectionConfig, String?, String?, Int?) -> FsListResponse)? =
        null
    var onCreateTab: (suspend (ConnectionConfig, CreateTabRequest) -> TabRecord)? = null
    var onGetHostHealthDetails: (suspend (ConnectionConfig) -> HostHealthDetailsResponse)? = null

    val desktopRequests = CopyOnWriteArrayList<String>()
    var onDesktopRequest: () -> DesktopStatus = { DesktopStatus() }

    override suspend fun listDirectories(
        config: ConnectionConfig,
        path: String?,
        query: String?,
        limit: Int?,
    ): FsListResponse {
        onListDirectories?.let {
            return it(config, path, query, limit)
        }
        return FsListResponse(exists = true, path = path ?: "/home", directories = emptyList())
    }

    override suspend fun createTab(config: ConnectionConfig, body: CreateTabRequest): TabRecord {
        onCreateTab?.let {
            return it(config, body)
        }
        return TabRecord(
            id = "tab-created",
            title = body.title ?: "Created",
            agent = body.agent ?: AgentKind.Claude,
            cwd = body.cwd ?: "/home",
            permissionMode = body.permissionMode ?: PermissionMode.FULL_ACCESS,
            model = body.model,
            systemPrompt = body.systemPrompt,
            shellMode = body.shellMode,
            status = TabStatus.IDLE,
        )
    }

    override suspend fun startDesktop(config: ConnectionConfig): DesktopStatus {
        desktopRequests += "start"
        return onDesktopRequest()
    }

    override suspend fun stopDesktop(config: ConnectionConfig): DesktopStatus {
        desktopRequests += "stop"
        return onDesktopRequest()
    }

    override suspend fun getInfo(config: ConnectionConfig, refresh: Boolean): ServerInfo {
        nextGetInfoError?.let { throw it }
        return ServerInfo(version = "0.3.0", hostname = config.host)
    }

    override suspend fun getHostHealthDetails(
        config: ConnectionConfig,
    ): HostHealthDetailsResponse {
        onGetHostHealthDetails?.let {
            return it(config)
        }
        return HostHealthDetailsResponse(
            health =
                HostHealth(
                    cpuPercent = 10.0,
                    cpuCores = 8,
                    loadAvg1m = 0.5,
                    cpuLevel = HostHealthLevel.NORMAL,
                    cpuLevelSince = 1_000L,
                    memoryUsedBytes = 2L * 1024 * 1024 * 1024,
                    memoryTotalBytes = 16L * 1024 * 1024 * 1024,
                    memoryPercent = 12.5,
                    memoryLevel = HostHealthLevel.NORMAL,
                    memoryLevelSince = 1_000L,
                    historyIntervalSecs = 180,
                    historyWindowSecs = 21_600,
                    sampledAt = 10_000L,
                ),
            swapUsedBytes = 0L,
            swapTotalBytes = 0L,
            diskUsedBytes = 0L,
            diskAvailableBytes = 0L,
            diskTotalBytes = 0L,
            uptimeSecs = 600L,
        )
    }

    override suspend fun uploadDebugDump(
        config: ConnectionConfig,
        body: DebugDumpUploadRequest,
    ): DebugDumpUploadResponse {
        uploadedDumps += body
        val dumpId = body.dumpId ?: "dump-test"
        return DebugDumpUploadResponse(
            ok = true,
            dumpId = dumpId,
            remoteDir = "/tmp/$dumpId",
            files = listOf("events.ndjson"),
        )
    }

    override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse {
        deletedTabIds += tabId
        return DeleteTabResponse(
            ok = true,
            closedTab =
                ClosedTabSummary(
                    id = tabId,
                    title = "Closed $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                ),
            prunedTabIds = emptyList(),
        )
    }

    override suspend fun listClosedTabs(config: ConnectionConfig): ClosedTabsResponse =
        ClosedTabsResponse(closedTabs = emptyList())

    override suspend fun reviveClosedTab(
        config: ConnectionConfig,
        tabId: String,
    ): ReviveTabResponse {
        reviveRequests += tabId
        onReviveClosedTab?.let {
            return it(tabId)
        }
        return ReviveTabResponse(
            tab =
                TabRecord(
                    id = tabId,
                    title = "Revived $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                    status = TabStatus.IDLE,
                ),
            messages = emptyList(),
        )
    }

    override suspend fun getTabMessages(
        config: ConnectionConfig,
        tabId: String,
        afterSeq: Long?,
        before: String?,
        limit: Int?,
    ): TabMessagesResponse {
        onGetTabMessages?.let {
            return it()
        }
        return TabMessagesResponse(
            tab =
                TabRecord(
                    id = tabId,
                    title = "Tab $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                    status = TabStatus.IDLE,
                ),
            messages = emptyList(),
            hasMore = false,
        )
    }

    override suspend fun getToolCallDetails(
        config: ConnectionConfig,
        tabId: String,
        messageId: String,
        toolCallId: String,
    ): ToolCallItem {
        onGetToolCallDetails?.let {
            return it()
        }
        return ToolCallItem(id = toolCallId)
    }

    override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

    override fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket {
        val handle = FakeSocketHandle(config, onOpen, onEvent, onClosed)
        openedSockets += handle
        return handle.socket
    }
}

internal class FakeSocketHandle(
    val config: ConnectionConfig,
    private val onOpen: () -> Unit,
    private val onEvent: (WsServerEvent) -> Unit,
    private val onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
) {
    @Volatile
    var closed: Boolean = false
        private set

    val sentFrames = CopyOnWriteArrayList<String>()

    val socket: WebSocket =
        object : WebSocket {
            override fun request(): Request = Request.Builder().url("http://localhost/ws").build()

            override fun queueSize(): Long = 0L

            override fun send(text: String): Boolean {
                sentFrames += text
                return true
            }

            override fun send(bytes: ByteString): Boolean = true

            override fun close(code: Int, reason: String?): Boolean {
                closed = true
                return true
            }

            override fun cancel() {
                closed = true
            }
        }

    fun deliverOpen() = onOpen()

    fun deliverEvent(event: WsServerEvent) = onEvent(event)

    fun deliverClosed(reason: String?, httpStatusCode: Int?) = onClosed(reason, httpStatusCode)
}

private class NoOpWebSocket : WebSocket {
    override fun request(): Request = Request.Builder().url("http://localhost/pty").build()

    override fun queueSize(): Long = 0L

    override fun send(text: String): Boolean = true

    override fun send(bytes: ByteString): Boolean = true

    override fun close(code: Int, reason: String?): Boolean = true

    override fun cancel() = Unit
}
