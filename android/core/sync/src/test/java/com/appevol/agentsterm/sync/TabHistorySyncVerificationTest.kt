package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.MessageStatus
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
 * [PendingDeltaBuffer], and [AgentsTermRepository] under the 3-plane `tab_subscribe` / `tab_sync`
 * WebSocket FIFO protocol.
 *
 * Each test drives the real Kotlin implementation across adversarial or seeded randomized
 * interleavings, emits the observed state transitions as a `TraceData.tla` module, and runs TLC
 * against `specs/tla/TabHistorySyncTrace.tla` to check all protocol invariants.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TabHistorySyncVerificationTest {

    @Test
    fun bufferedDeltaNotDroppedWhenResubscribingOnForeground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = MessageStatus.STREAMING)
            // First active-tab delta flushes immediately (leading edge).
            harness.serverStreamDelta("t1", textDelta = "A", advanceClockMs = 100L)

            // Second delta arrives within the throttle window, staying in PendingDeltaBuffer.
            harness.serverStreamDelta("t1", textDelta = "B", advanceClockMs = 10L)
            assertEquals("A", harness.repo.snapshotState().messagesByTab["t1"]?.single()?.text)
            assertEquals(
                "AB",
                harness.repo.snapshotStateWithPendingDeltas().messagesByTab["t1"]?.single()?.text,
            )

            // Background flushes buffered delta "B" before sending tab_unsubscribe, then foreground
            // re-subscribes at seq=3 and receives up_to_date without regressing "AB".
            harness.backgroundUnsubscribe()
            harness.foregroundResubscribe()
            harness.settleAndCheck()

            assertEquals("AB", harness.repo.snapshotState().messagesByTab["t1"]?.single()?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "buffered-delta-background-resubscribe",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun staleTabSyncInFifoDoesNotResurrectDeletedTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t1", status = MessageStatus.COMPLETE, text = "hello")

            // Hold WS FIFO so tab_sync for t1 is queued while tab_deleted arrives.
            harness.holdWsFifo = true
            harness.foregroundResubscribe()
            assertEquals(1, harness.pendingFifoSize())

            harness.serverDeleteTab("t1")
            // Deliver the stale in-flight tab_sync for deleted tab t1.
            harness.deliverAllFifo()

            val ui = harness.repo.snapshotState()
            assertFalse("Deleted tab must not be in syncedTabIds", "t1" in ui.syncedTabIds)
            assertFalse("Deleted tab must not be in messagesByTab", "t1" in ui.messagesByTab)
            assertFalse("Deleted tab must not be in loadingTabIds", "t1" in ui.loadingTabIds)

            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "stale-tab-sync-deleted-tab",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun thinkingOnlyDeltaNotRegressedAcrossTabSwitchAndResubscribe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t1", status = MessageStatus.STREAMING)
            harness.serverStreamDelta("t1", thinkingDelta = "T1", advanceClockMs = 100L)
            harness.serverStreamDelta("t1", thinkingDelta = "T2", advanceClockMs = 10L)

            // Switch away to t2 (must flush buffered thinking delta T2 on t1), stream T3 on t1 in
            // background, then switch back to t1 -> atomic delta sync catches up cleanly to T1T2T3.
            harness.selectTab("t2")
            harness.serverStreamDelta("t1", thinkingDelta = "T3", advanceClockMs = 100L)
            harness.selectTab("t1")
            harness.settleAndCheck()

            assertEquals(
                "T1T2T3",
                harness.repo.snapshotState().messagesByTab["t1"]?.single()?.thinking,
            )
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "thinking-only-delta-switch-resubscribe",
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
            // Disconnect while server creates > 1 page of messages so tab_sync sets hasMore=true.
            harness.disconnect()
            repeat(MESSAGES_PAGE_SIZE + 2) {
                harness.serverCreateMessage("t1", status = MessageStatus.COMPLETE, text = "x")
            }
            harness.reconnectSnapshot()
            assertTrue(harness.repo.snapshotState().hasMoreBeforeByTab["t1"] == true)

            harness.startLoadOlder("t1")
            val olderGet = harness.pendingGets().single()
            olderGet.onBeforeReturn = { harness.serverDeleteTab("t1", recordStep = false) }
            harness.completePendingGet(olderGet, action = "http_older_ok")

            val ui = harness.repo.snapshotState()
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
    fun backgroundTabSilenceSwitchDeltaAndReconnectValidatedByTlc() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            assertEquals("t1", harness.repo.snapshotState().selectedTabId)

            // Background tab t2 streams while unsubscribed -> zero live frames arrive on client.
            harness.serverCreateMessage("t2", status = MessageStatus.STREAMING)
            harness.serverStreamDelta("t2", textDelta = "bg1", advanceClockMs = 10L)
            harness.serverStreamDelta("t2", thinkingDelta = "th1", advanceClockMs = 10L)
            assertTrue(harness.repo.snapshotState().messagesByTab["t2"].isNullOrEmpty())

            // Switching to t2 sends tab_subscribe -> atomic tab_sync delivers coalesced state.
            harness.selectTab("t2")
            assertEquals("bg1", harness.repo.snapshotState().messagesByTab["t2"]?.single()?.text)
            assertEquals(
                "th1",
                harness.repo.snapshotState().messagesByTab["t2"]?.single()?.thinking,
            )

            // Disconnect, daemon finishes message and appends a new one offline, then reconnect.
            harness.disconnect()
            harness.serverStreamDelta("t2", textDelta = "+off", advanceClockMs = 10L)
            harness.serverFinishMessage("t2")
            harness.serverCreateMessage("t2", status = MessageStatus.COMPLETE, text = "second")
            harness.reconnectSnapshot()
            harness.settleAndCheck()

            assertEquals(2, harness.repo.snapshotState().messagesByTab["t2"]?.size)
            assertEquals("bg1+off", harness.repo.snapshotState().messagesByTab["t2"]?.first()?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "background-silence-switch-and-reconnect",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun rapidAbaTabSwitchWithInFlightFifoConvergesWithoutCorruption() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            harness.serverCreateMessage("t1", status = MessageStatus.STREAMING, text = "a")

            // Hold WS FIFO and execute rapid t1 -> t2 -> t1 switch while live events interleave.
            harness.holdWsFifo = true
            harness.selectTab("t2")
            harness.serverCreateMessage("t2", status = MessageStatus.COMPLETE, text = "b1")
            harness.selectTab("t1")
            harness.serverStreamDelta("t1", textDelta = "2", advanceClockMs = 100L)
            harness.serverFinishMessage("t1")

            // Deliver FIFO frames one by one: stale tab_sync(t2) + live(t2) are dropped,
            // matching tab_sync(t1) applies cleanly, then live delta+finish apply in order.
            harness.deliverAllFifo()
            harness.settleAndCheck()

            assertEquals("a2", harness.repo.snapshotState().messagesByTab["t1"]?.single()?.text)
            assertEquals(
                MessageStatus.COMPLETE,
                harness.repo.snapshotState().messagesByTab["t1"]?.single()?.status,
            )
            assertEquals("b1", harness.repo.snapshotState().messagesByTab["t2"]?.single()?.text)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "rapid-aba-tab-switch-fifo",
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
            harness.selectTab("t2")
            harness.serverCreateMessage("t2", status = MessageStatus.COMPLETE, text = "stale")

            harness.disconnect()
            harness.serverDeleteTab("t2")
            harness.reconnectSnapshot()
            harness.settleAndCheck()

            val ui = harness.repo.snapshotState()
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
                runRandomizedScenario(harness, rng, steps = 32)
                if (!harness.connected) {
                    harness.reconnectSnapshot()
                }
                harness.settleAndCheck()
                // Also finalize any remaining streaming messages and confirm byte-for-byte match.
                for (tab in harness.serverTabs.toList()) {
                    if (harness.serverMsgs[tab]?.lastOrNull()?.status == MessageStatus.STREAMING) {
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
        if (tail == null || tail.status == MessageStatus.COMPLETE) {
            if (msgs.size < 4) {
                add { harness.serverCreateMessage(tab, status = MessageStatus.STREAMING) }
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
        add { harness.deliverTabUpdated(tab) }
    }

    @Test
    fun backgroundFinishedTabIsNotMarkedFinishedWhileSyncingStaleStreamingTail() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1", "t2"))
        try {
            harness.connectInitial(listOf("t1", "t2"))
            // t1 is actively streaming on screen.
            harness.serverCreateMessage("t1", status = MessageStatus.STREAMING, text = "Working...")
            harness.deliverTabUpdated("t1")
            assertFalse("t1" in harness.repo.chromeState.value.finishedTabIds)

            // User switches to t2; while in background, t1 finishes and broadcasts
            // tab_updated(DONE).
            harness.selectTab("t2")
            harness.serverStreamDelta("t1", textDelta = " merged!", advanceClockMs = 100L)
            harness.serverFinishMessage("t1")
            harness.deliverTabUpdated("t1")
            assertTrue(
                "Background t1 with live tab_updated(DONE) can show finished in drawer/strip",
                "t1" in harness.repo.chromeState.value.finishedTabIds,
            )

            // User taps t1 while network delays tab_sync: cached tail is STILL STREAMING and behind
            // tab.seq, so t1 MUST NOT be marked finished until tab_sync arrives!
            harness.holdWsFifo = true
            harness.selectTab("t1")
            assertFalse(
                "Active tab with stale STREAMING cache and in-flight tab_sync must not show finished",
                "t1" in harness.repo.chromeState.value.finishedTabIds,
            )
            assertTrue(
                "Active stale tab must expose isSyncingLatest while tab_sync is in flight",
                harness.repo.activeTabHistory.value.isSyncingLatest,
            )

            // Once tab_sync arrives with the finalized message, finished becomes true cleanly.
            harness.deliverAllFifo()
            assertTrue("t1" in harness.repo.chromeState.value.finishedTabIds)
            assertFalse(harness.repo.activeTabHistory.value.isSyncingLatest)

            harness.settleAndCheck()
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "background-finished-stale-sync-invariant",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun disconnectedAndPreSnapshotSocketNeverMarksFinished() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TabSyncVerificationHarness(this, dispatcher, allTabs = listOf("t1"))
        try {
            harness.connectInitial(listOf("t1"))
            harness.serverCreateMessage("t1", status = MessageStatus.STREAMING, text = "Hi")
            harness.serverFinishMessage("t1")
            harness.deliverTabUpdated("t1")
            assertTrue("t1" in harness.repo.chromeState.value.finishedTabIds)

            // Disconnect immediately clears finished state.
            harness.disconnect()
            assertFalse("t1" in harness.repo.chromeState.value.finishedTabIds)

            // Socket opens BEFORE Snapshot arrives: must STILL not mark finished.
            harness.reconnectOpenOnly()
            assertFalse("t1" in harness.repo.chromeState.value.finishedTabIds)

            // Snapshot arrives while tab_sync is held on FIFO: active tab must STILL wait for
            // tab_sync.
            harness.holdWsFifo = true
            harness.deliverReconnectSnapshot()
            assertFalse("t1" in harness.repo.chromeState.value.finishedTabIds)

            // Delivering tab_sync confirms state and restores finished cleanly.
            harness.deliverAllFifo()
            assertTrue("t1" in harness.repo.chromeState.value.finishedTabIds)

            harness.settleAndCheck()
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "disconnect-presnapshot-presync-finished-invariant",
            )
        } finally {
            harness.close()
        }
    }

    private fun MutableList<() -> Unit>.addClientActions(
        harness: TabSyncVerificationHarness,
        rng: Random,
    ) {
        if (harness.connected) {
            val clientTabIds = harness.repo.snapshotState().tabs.map { it.id }
            val selected = harness.repo.snapshotState().selectedTabId
            clientTabIds
                .filter { it != selected }
                .forEach { other -> add { harness.selectTab(other) } }
            if (selected != null) {
                add { harness.backgroundUnsubscribe() }
                add { harness.foregroundResubscribe() }
            }
            add { harness.holdWsFifo = !harness.holdWsFifo }
            if (harness.pendingFifoSize() > 0) {
                add { harness.deliverNextFifoFrame() }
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
