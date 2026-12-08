package com.appevol.agentsterm.ui

import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.terminal.TerminalThemePalette

/**
 * Seeds a deterministic offline workspace strictly for the `benchmark` buildType harness. Rejects
 * calls in `debug` and `release` builds so no offline state injection is reachable there.
 */
internal fun MainViewModel.loadOfflineBenchmarkState(state: WorkspaceState) {
    check(BuildConfig.BENCHMARK_HARNESS_ENABLED) {
        "Offline benchmark harness is only enabled in the benchmark buildType."
    }
    repo.disconnect()
    repo.benchmark.replaceState(state)
    chatFeedStore.syncNow()
    mutableRoute.value = AppRoute.Workspace
}

/**
 * Applies a single synthetic WebSocket event directly to `WorkspaceStore` strictly for the
 * `benchmark` buildType harness so macrobenchmarks can drive offline streaming updates without any
 * network connection.
 */
internal fun MainViewModel.applyOfflineBenchmarkEvent(event: WsServerEvent) {
    check(BuildConfig.BENCHMARK_HARNESS_ENABLED) {
        "Offline benchmark harness is only enabled in the benchmark buildType."
    }
    repo.benchmark.applyEvent(event)
}

/**
 * Routes a synthetic `message_delta` frame through `PendingDeltaBuffer` (emitting `Ws.flushDeltas`
 * trace sections on flush) strictly for the `benchmark` buildType harness so streaming
 * macrobenchmarks exercise the real buffered delta path.
 */
internal fun MainViewModel.applyOfflineBenchmarkDeltaBuffered(
    event: WsServerEvent,
    flushNow: Boolean = false,
) {
    check(BuildConfig.BENCHMARK_HARNESS_ENABLED) {
        "Offline benchmark harness is only enabled in the benchmark buildType."
    }
    repo.benchmark.applyDeltaBuffered(event, flushNow = flushNow)
}

/**
 * Seeds an offline PTY terminal session for [tabId] with initial VT output strictly in the
 * `benchmark` buildType harness so macrobenchmarks can exercise the real Ghostty VT engine and
 * `TerminalGridCanvas` without a live VM daemon.
 */
internal fun MainViewModel.seedOfflinePtyBenchmarkSession(
    tabId: String,
    initialVtOutput: ByteArray,
    palette: TerminalThemePalette = TerminalThemePalette.Dark,
) {
    check(BuildConfig.BENCHMARK_HARNESS_ENABLED) {
        "Offline benchmark harness is only enabled in the benchmark buildType."
    }
    val session = ptySessions.getOrCreate(tabId, ConnectionConfig(), palette)
    session.injectOfflineVtOutput(initialVtOutput, flushImmediately = true)
}

/**
 * Injects a synthetic VT output chunk into an offline PTY benchmark session strictly in the
 * `benchmark` buildType harness.
 */
internal fun MainViewModel.injectOfflinePtyBenchmarkOutput(
    tabId: String,
    vtBytes: ByteArray,
    flushImmediately: Boolean = false,
) {
    check(BuildConfig.BENCHMARK_HARNESS_ENABLED) {
        "Offline benchmark harness is only enabled in the benchmark buildType."
    }
    val session = ptySessions.getOrCreate(tabId, ConnectionConfig(), TerminalThemePalette.Dark)
    session.injectOfflineVtOutput(vtBytes, flushImmediately = flushImmediately)
}
