package com.appevol.agentsterm

import com.appevol.agentsterm.data.MESSAGES_PAGE_SIZE
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TLA+ trace-validation and stateful fuzz verification suite for [TabMessageSyncTracker],
 * [PendingDeltaBuffer], and [AgentsTermRepository].
 *
 * Each test drives the real Kotlin implementation across adversarial or seeded randomized
 * interleavings, emits the observed state transitions as a `TraceData.tla` module, and runs TLC
 * against `specs/tla/TabHistorySyncTrace.tla` to check all protocol invariants.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TabHistorySyncVerificationTest {

    @Test
    fun bufferedDeltaNotDroppedWhenInFlightRefreshCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = "streaming")
            // First active-tab delta flushes immediately (leading edge).
            harness.serverStreamDelta("t1", textDelta = "A", advanceClockMs = 100L)

            // Start an HTTP refresh that captures the server snapshot at "A".
            harness.startForegroundRefresh()
            val getReq = harness.pendingGets().single()

            // Second delta arrives within the throttle window, so it stays buffered in
            // PendingDeltaBuffer while the GET is still in flight.
            harness.serverStreamDelta("t1", textDelta = "B", advanceClockMs = 10L)
            assertEquals("A", harness.repo.state.value.messagesByTab["t1"]?.single()?.text)
            assertEquals(
                "AB",
                harness.repo.snapshotStateWithPendingDeltas().messagesByTab["t1"]?.single()?.text,
            )

            // Stale GET response ("A") completes: buffered delta "B" must NOT be dropped.
            harness.completePendingGet(getReq)
            harness.settleAndCheck()

            assertEquals("AB", harness.repo.state.value.messagesByTab["t1"]?.single()?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "buffered-delta-in-flight-get",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun staleRefreshDoesNotResurrectDeletedTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t1", status = "done", text = "hello")

            harness.startForegroundRefresh()
            val getReq = harness.pendingGets().single()

            // Simulate tab_deleted arriving on the WebSocket thread right after api.getTabMessages
            // has received its response body and before applyRefreshSuccess acquires socketLock.
            getReq.onBeforeReturn = { harness.serverDeleteTab("t1", recordStep = false) }
            harness.completePendingGet(getReq)

            val ui = harness.repo.state.value
            assertFalse("Deleted tab must not be in syncedTabIds", "t1" in ui.syncedTabIds)
            assertFalse("Deleted tab must not be in messagesByTab", "t1" in ui.messagesByTab)
            assertFalse("Deleted tab must not be in loadingTabIds", "t1" in ui.loadingTabIds)

            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "stale-refresh-deleted-tab",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun thinkingOnlyDeltaNotRegressedWhenInFlightRefreshCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = "streaming")
            harness.serverStreamDelta("t1", thinkingDelta = "T1", advanceClockMs = 100L)

            // GET captures thinking="T1", text="".
            harness.startForegroundRefresh()
            val getReq = harness.pendingGets().single()

            // Newer thinking delta arrives and is flushed while text is still empty.
            harness.serverStreamDelta("t1", thinkingDelta = "T2", advanceClockMs = 100L)
            assertEquals("T1T2", harness.repo.state.value.messagesByTab["t1"]?.single()?.thinking)

            // Older GET response must not overwrite newer thinking with "T1".
            harness.completePendingGet(getReq)
            harness.settleAndCheck()

            assertEquals("T1T2", harness.repo.state.value.messagesByTab["t1"]?.single()?.thinking)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "thinking-only-delta-in-flight-get",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun olderPageDoesNotResurrectDeletedTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            // Disconnect while server creates > 1 page of messages so initial sync has
            // hasMore=true.
            harness.disconnect()
            repeat(MESSAGES_PAGE_SIZE + 2) {
                harness.serverCreateMessage("t1", status = "done", text = "x")
            }
            harness.reconnectSnapshot()
            val initialGet = harness.pendingGets().single()
            harness.completePendingGet(initialGet)
            assertTrue(harness.repo.state.value.hasMoreBeforeByTab["t1"] == true)

            harness.startLoadOlder("t1")
            val olderGet = harness.pendingGets().single()
            olderGet.onBeforeReturn = { harness.serverDeleteTab("t1", recordStep = false) }
            harness.completePendingGet(olderGet, action = "http_older_ok")

            val ui = harness.repo.state.value
            assertFalse("Deleted tab must not be in messagesByTab", "t1" in ui.messagesByTab)
            assertFalse(
                "Deleted tab must not be in hasMoreBeforeByTab",
                "t1" in ui.hasMoreBeforeByTab,
            )

            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "older-page-deleted-tab",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun multiTabBackgroundDeltaBufferingSwitchAndReconnectValidatedByTlc() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            assertEquals("t1", harness.repo.state.value.selectedTabId)

            // Background tab t2 streams deltas (buffered in PendingDeltaBuffer, not yet in UI
            // state).
            harness.serverCreateMessage("t2", status = "streaming")
            harness.serverStreamDelta("t2", textDelta = "bg1", advanceClockMs = 10L)
            harness.serverStreamDelta("t2", thinkingDelta = "th1", advanceClockMs = 10L)
            assertEquals("", harness.repo.state.value.messagesByTab["t2"]?.single()?.text)

            // Switching to t2 must flush buffered deltas immediately.
            harness.selectTab("t2")
            assertEquals("bg1", harness.repo.state.value.messagesByTab["t2"]?.single()?.text)
            assertEquals("th1", harness.repo.state.value.messagesByTab["t2"]?.single()?.thinking)

            // Disconnect, daemon finishes message and appends a new one offline, then reconnect.
            harness.disconnect()
            harness.serverStreamDelta("t2", textDelta = "+off", advanceClockMs = 10L)
            harness.serverFinishMessage("t2")
            harness.serverCreateMessage("t2", status = "done", text = "second")
            harness.reconnectSnapshot()

            // Incremental catch-up for selected tab t2 settles cleanly to daemon truth.
            val refreshGet = harness.pendingGets().single()
            harness.completePendingGet(refreshGet)
            harness.settleAndCheck()

            assertEquals(2, harness.repo.state.value.messagesByTab["t2"]?.size)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "multi-tab-buffering-and-reconnect",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun staleTabWithLiveWsMessageDoesNotSkipOfflineGap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t2", status = "done", text = "m1")

            // Disconnect while daemon appends m2 on background tab t2.
            harness.disconnect()
            harness.serverCreateMessage("t2", status = "done", text = "m2-offline")
            harness.reconnectSnapshot()

            // Before t2 is selected (so t2 is still stale), a live WS message m3 arrives on t2.
            harness.serverCreateMessage("t2", status = "done", text = "m3-live")

            // Switching to t2 must fetch from the preserved pre-gap anchor m1 (not m3),
            // recovering m2-offline without duplicates or gaps.
            harness.selectTab("t2")
            val catchUpGet = harness.pendingGets().single()
            assertEquals("m1", catchUpGet.after)
            harness.completePendingGet(catchUpGet)
            harness.settleAndCheck()

            assertEquals(
                listOf("m1", "m2-offline", "m3-live"),
                harness.repo.state.value.messagesByTab["t2"]?.map { it.text },
            )
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "stale-tab-live-ws-gap",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun reconnectSnapshotPrunesMessagesForOfflineDeletedTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t2", status = "done", text = "stale")

            harness.disconnect()
            harness.serverDeleteTab("t2")
            harness.reconnectSnapshot()
            harness.settleAndCheck()

            val ui = harness.repo.state.value
            assertFalse(
                "Offline-deleted tab must be pruned from messagesByTab",
                "t2" in ui.messagesByTab,
            )
            assertFalse(
                "Offline-deleted tab must be pruned from syncedTabIds",
                "t2" in ui.syncedTabIds,
            )
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "offline-deleted-tab-snapshot-prune",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun unknownStreamingMessageDeltaTriggersFollowUpRefresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = "done", text = "m1")

            // Offline, daemon creates streaming m2.
            harness.disconnect()
            harness.serverCreateMessage("t1", status = "streaming", text = "")
            harness.reconnectSnapshot()
            val firstGet = harness.pendingGets().single()

            // While initial catch-up GET (which captured m2 with text="") is in flight,
            // live WS delivers a delta for m2 before m2 exists locally.
            harness.serverStreamDelta("t1", textDelta = "live", advanceClockMs = 100L)

            // First GET completes and triggers a single follow-up refresh to catch up "live".
            harness.completePendingGet(firstGet)
            val followUpGet = harness.pendingGets().single()
            harness.completePendingGet(followUpGet)
            harness.settleAndCheck()

            assertEquals("live", harness.repo.state.value.messagesByTab["t1"]?.last()?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "unknown-streaming-delta-followup",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun staleInFlightRefreshCannotDowngradeFinalizedMessage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = "streaming")
            harness.serverStreamDelta("t1", textDelta = "part1", advanceClockMs = 100L)

            // GET captures streaming "part1".
            harness.startForegroundRefresh()
            val staleGet = harness.pendingGets().single()

            // While GET is in flight, message streams more text and finalizes via WS.
            harness.serverStreamDelta("t1", textDelta = "+part2", advanceClockMs = 100L)
            harness.serverFinishMessage("t1")

            // Stale GET response ("part1", streaming) must not downgrade the finalized message.
            harness.completePendingGet(staleGet)
            harness.settleAndCheck()

            val msg = harness.repo.state.value.messagesByTab["t1"]?.single()
            assertEquals("done", msg?.status)
            assertEquals("part1+part2", msg?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "stale-refresh-no-downgrade",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun randomizedInterleavingsAcrossSeedsValidatedByTlc() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val allTabs = listOf("t1", "t2")
        val combinedRecorder = TlaTraceRecorder(allTabs)

        for (seed in 1..25) {
            val rng = Random(seed * 9973)
            val harness =
                TabSyncVerificationHarness(
                    testScope = this,
                    dispatcher = dispatcher,
                    allTabs = allTabs,
                    recorder = combinedRecorder,
                )
            try {
                harness.connectInitial(listOf("t1"))
                runRandomizedScenario(harness, rng, steps = 28)
                if (!harness.connected) {
                    harness.reconnectSnapshot()
                }
                harness.settleAndCheck()
                // Also finalize any remaining streaming messages and confirm byte-for-byte match.
                for (tab in harness.serverTabs.toList()) {
                    if (harness.serverMsgs[tab]?.lastOrNull()?.status == "streaming") {
                        harness.serverFinishMessage(tab)
                    }
                }
                harness.settleAndCheck()
            } finally {
                harness.close()
            }
        }

        TlcTraceValidator.validateTrace(
            combinedRecorder.toTlaModule(),
            label = "randomized-25-seeds",
        )
    }

    private fun runRandomizedScenario(
        harness: TabSyncVerificationHarness,
        rng: Random,
        steps: Int,
    ) {
        val createdTabs = mutableSetOf("t1")
        repeat(steps) {
            val actions = buildList {
                addServerActions(harness, createdTabs, rng)
                addClientActions(harness, rng)
            }
            if (actions.isNotEmpty()) {
                actions[rng.nextInt(actions.size)].invoke()
            }
        }
    }

    private fun MutableList<() -> Unit>.addServerActions(
        harness: TabSyncVerificationHarness,
        createdTabs: MutableSet<String>,
        rng: Random,
    ) {
        val uncreated = harness.allTabs.filter { it !in createdTabs }
        if (uncreated.isNotEmpty()) {
            add {
                val tab = uncreated.first()
                createdTabs.add(tab)
                harness.serverCreateTab(tab)
            }
        }
        for (tab in harness.serverTabs.toList()) {
            addTabMessageActions(harness, tab, rng)
            if (harness.serverTabs.size > 1) {
                add { harness.serverDeleteTab(tab) }
            }
        }
    }

    private fun MutableList<() -> Unit>.addTabMessageActions(
        harness: TabSyncVerificationHarness,
        tab: String,
        rng: Random,
    ) {
        val msgs = harness.serverMsgs[tab].orEmpty()
        val tail = msgs.lastOrNull()
        if (tail == null || tail.status == "done") {
            if (msgs.size < 4) {
                add { harness.serverCreateMessage(tab, status = "streaming") }
            }
            return
        }
        if (tail.text.length < 4) {
            add {
                harness.serverStreamDelta(
                    tab,
                    textDelta = "x",
                    advanceClockMs = if (rng.nextBoolean()) 10L else 80L,
                )
            }
        }
        if ((tail.thinking ?: "").length < 4) {
            add {
                harness.serverStreamDelta(
                    tab,
                    thinkingDelta = "t",
                    advanceClockMs = if (rng.nextBoolean()) 10L else 80L,
                )
            }
        }
        add { harness.serverFinishMessage(tab) }
    }

    private fun MutableList<() -> Unit>.addClientActions(
        harness: TabSyncVerificationHarness,
        rng: Random,
    ) {
        if (harness.connected) {
            val clientTabIds = harness.repo.state.value.tabs.map { it.id }
            val selected = harness.repo.state.value.selectedTabId
            clientTabIds
                .filter { it != selected }
                .forEach { other -> add { harness.selectTab(other) } }
            if (selected != null) {
                add { harness.startForegroundRefresh() }
            }
            add { harness.flushPendingTimer() }
            add { harness.disconnect() }
        } else {
            add { harness.reconnectSnapshot() }
        }
        val pending = harness.pendingGets()
        if (pending.isNotEmpty()) {
            val chosen = pending[rng.nextInt(pending.size)]
            add { harness.completePendingGet(chosen) }
        }
    }
}
