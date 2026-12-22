package com.appevol.agentsterm.ui

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.sync.NetworkConnectivityEvent
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Plain-JVM (non-Robolectric) ViewModel connectivity wiring test so `libghostty_vt_jni.so` is
 * loaded only in the shared app classloader alongside `PtyNetworkChaosTest` and VT fuzz tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelNetworkMonitorTest {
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

    private fun createManagedViewModel(
        container: TestAppContainer,
    ): Pair<MainViewModel, ViewModelStore> {
        val store = ViewModelStore()
        openStores += store
        val vm =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]
        return vm to store
    }

    @Test
    fun networkMonitorEventsPropagateToPtyAndDesktopAndStopOnCleared() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val remoteConfig = ConnectionConfig(host = "10.0.0.5", port = 7591, token = "tok")
        // Leave saved config empty so repo/DesktopController don't clear desktop source mid-test.
        val container =
            TestAppContainer(dispatcher = dispatcher, artifactCacheDir = tempFolder.root)
        val (vm, store) = createManagedViewModel(container)
        // Drain initial DesktopController.observeWorkspace emission (null) before setting source.
        advanceUntilIdle()
        val watchHandle = vm.desktop.stream.watch()
        vm.desktop.stream.setSource(remoteConfig)
        vm.ptySessions.setActiveTab("pty-1")
        vm.ptySessions
            .getOrCreate("pty-1", remoteConfig, TerminalThemePalette.Dark)
            .ensureConnected()
        advanceUntilIdle()

        assertEquals(1, container.fakePtyClient.openedRequests.size)
        assertEquals(1, container.fakeDesktopClient.openedCount)
        assertEquals(2, container.fakeNetworkMonitor.subscriptionCount.value)

        // Lost pauses reconnect attempts after both sockets drop.
        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Lost)
        advanceUntilIdle()
        container.fakePtyClient
            .lastListener()
            ?.onFailure(
                container.fakePtyClient.lastSocket()!!,
                IOException("network lost"),
                null,
            )
        container.fakeDesktopClient
            .lastListener()
            ?.onFailure(
                container.fakeDesktopClient.lastSocket()!!,
                IOException("network lost"),
                null,
            )
        advanceTimeBy(30_000L)
        advanceUntilIdle()
        assertEquals(1, container.fakePtyClient.openedRequests.size)
        assertEquals(1, container.fakeDesktopClient.openedCount)

        // Available wakes both disconnected streams immediately.
        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Available)
        advanceUntilIdle()
        assertEquals(2, container.fakePtyClient.openedRequests.size)
        assertEquals(2, container.fakeDesktopClient.openedCount)

        // Changed and VpnChanged forward networkChanged = true, recycling pre-ready handshakes.
        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Changed)
        advanceUntilIdle()
        assertEquals(3, container.fakePtyClient.openedRequests.size)
        assertEquals(3, container.fakeDesktopClient.openedCount)

        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.VpnChanged)
        advanceUntilIdle()
        assertEquals(4, container.fakePtyClient.openedRequests.size)
        assertEquals(4, container.fakeDesktopClient.openedCount)

        // onCleared() stops observing network events without leaking subscribers or opening
        // sockets.
        store.clear()
        openStores.remove(store)
        advanceUntilIdle()
        assertEquals(0, container.fakeNetworkMonitor.subscriptionCount.value)
        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Available)
        container.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Changed)
        advanceUntilIdle()
        assertEquals(4, container.fakePtyClient.openedRequests.size)
        assertEquals(4, container.fakeDesktopClient.openedCount)
        watchHandle.close()
    }

    @Test
    fun startingOfflineDefersInitialPtyAndDesktopConnectUntilAvailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val remoteConfig = ConnectionConfig(host = "10.0.0.5", port = 7591, token = "tok")
        val offlineContainer =
            TestAppContainer(dispatcher = dispatcher, artifactCacheDir = tempFolder.root).also {
                it.fakeNetworkMonitor.online = false
            }
        val (offlineVm, _) = createManagedViewModel(offlineContainer)
        // Drain initial DesktopController.observeWorkspace emission (null) before setting source.
        advanceUntilIdle()
        val offlineWatch = offlineVm.desktop.stream.watch()
        offlineVm.desktop.stream.setSource(remoteConfig)
        offlineVm.ptySessions.setActiveTab("pty-2")
        offlineVm.ptySessions
            .getOrCreate("pty-2", remoteConfig, TerminalThemePalette.Dark)
            .ensureConnected()
        advanceUntilIdle()
        assertEquals(0, offlineContainer.fakePtyClient.openedRequests.size)
        assertEquals(0, offlineContainer.fakeDesktopClient.openedCount)

        offlineContainer.fakeNetworkMonitor.emit(NetworkConnectivityEvent.Available)
        advanceUntilIdle()
        assertEquals(1, offlineContainer.fakePtyClient.openedRequests.size)
        assertEquals(1, offlineContainer.fakeDesktopClient.openedCount)
        offlineWatch.close()
    }
}
