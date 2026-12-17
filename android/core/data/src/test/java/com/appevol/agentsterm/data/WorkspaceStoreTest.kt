package com.appevol.agentsterm.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceStoreTest {

    private fun tab(
        id: String,
        status: TabStatus = TabStatus.IDLE,
        statusDetail: String? = null,
        updatedAt: Long = 100L,
        seq: Long = 0L,
    ): TabRecord =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = AgentKind.Claude,
            cwd = "/workspace/$id",
            status = status,
            statusDetail = statusDetail,
            updatedAt = updatedAt,
            seq = seq,
        )

    @Test
    fun newTabStoreInitializesHistoryAsUnsynced() {
        val store = WorkspaceStore()
        store.applyEvent(
            WsServerEvent.Snapshot(tabs = listOf(tab("t1")), activeTabId = "t1"),
        )
        val tabStore = store.tabStore("t1")
        assertNotNull(tabStore)
        assertFalse(tabStore!!.history.value.isSynced)
        assertFalse(store.activeHistory.value.isSynced)
        assertFalse(store.snapshot().activeTabHistoryState.isSynced)
    }

    @Test
    fun desktopStatusFollowsSnapshotsAndStatusEvents() {
        val store = WorkspaceStore()
        assertEquals(DesktopState.UNAVAILABLE, store.chromeState.value.desktopStatus.state)

        val running = DesktopStatus(state = DesktopState.RUNNING, width = 1280, height = 720)
        store.applyEvent(
            WsServerEvent.Snapshot(tabs = listOf(tab("t1")), activeTabId = "t1", desktop = running),
        )
        assertEquals(running, store.chromeState.value.desktopStatus)

        // A repeated status must not replace the chrome state, which would recompose its readers.
        val chromeRef = store.chromeState.value
        store.applyEvent(WsServerEvent.DesktopStatus(desktop = running))
        assertSame(chromeRef, store.chromeState.value)

        val stopped = DesktopStatus(state = DesktopState.STOPPED, detail = "The display stopped.")
        store.applyEvent(WsServerEvent.DesktopStatus(desktop = stopped))
        assertEquals(stopped, store.chromeState.value.desktopStatus)

        // A reconnect to a daemon whose desktop is gone must not keep showing the old one.
        store.applyEvent(WsServerEvent.Snapshot(tabs = listOf(tab("t1")), activeTabId = "t1"))
        assertEquals(DesktopState.UNAVAILABLE, store.chromeState.value.desktopStatus.state)
    }

    @Test
    fun hostHealthFollowsSnapshotsLiveMergesAndDisconnectsWithoutTouchingChrome() {
        val store = WorkspaceStore()
        assertEquals(null, store.hostHealth.value)

        val bucket1 =
            HostHealthSample(
                ts = 1_700_000_000_000L,
                cpuLevel = HostHealthLevel.NORMAL,
                memoryLevel = HostHealthLevel.NORMAL,
            )
        val initial =
            HostHealth(
                cpuPercent = 22.0,
                cpuCores = 8,
                loadAvg1m = 1.1,
                cpuLevel = HostHealthLevel.NORMAL,
                cpuLevelSince = 1_699_990_000_000L,
                memoryUsedBytes = 16L * 1024 * 1024 * 1024,
                memoryTotalBytes = 32L * 1024 * 1024 * 1024,
                memoryPercent = 50.0,
                memoryLevel = HostHealthLevel.NORMAL,
                memoryLevelSince = 1_699_990_000_000L,
                historyIntervalSecs = 180,
                historyWindowSecs = 21_600,
                sampledAt = 1_700_000_000_000L,
                history = listOf(bucket1),
            )

        store.applyEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tab("t1")),
                activeTabId = "t1",
                hostHealth = initial,
            ),
        )
        assertEquals(initial, store.hostHealth.value)

        // Routine live tick omits history -> preserves previous history and does NOT touch
        // chromeState.
        val chromeRef = store.chromeState.value
        val liveTick =
            initial.copy(
                cpuPercent = 82.0,
                cpuLevel = HostHealthLevel.ELEVATED,
                cpuLevelSince = 1_700_000_003_000L,
                sampledAt = 1_700_000_003_000L,
                history = null,
            )
        store.applyEvent(WsServerEvent.HostHealth(health = liveTick, ts = 1_700_000_003_000L))
        assertSame(chromeRef, store.chromeState.value)
        assertEquals(82.0, store.hostHealth.value?.cpuPercent)
        assertEquals(listOf(bucket1), store.hostHealth.value?.history)

        // New 3-minute bucket replaces history cleanly.
        val bucket2 =
            HostHealthSample(
                ts = 1_700_000_180_000L,
                cpuLevel = HostHealthLevel.ELEVATED,
                memoryLevel = HostHealthLevel.NORMAL,
            )
        val bucketTick =
            liveTick.copy(
                sampledAt = 1_700_000_180_000L,
                history = listOf(bucket1, bucket2),
            )
        store.applyEvent(WsServerEvent.HostHealth(health = bucketTick, ts = 1_700_000_180_000L))
        assertEquals(listOf(bucket1, bucket2), store.hostHealth.value?.history)

        // Switching to a different host clears stale hostHealth.
        store.applyConnectingState(
            config = ConnectionConfig(host = "10.0.0.2", port = 7501, token = "t"),
            hostChanged = true,
            resolvedLastCwd = null,
        )
        assertEquals(null, store.hostHealth.value)
    }

    @Test
    fun ephemeralTabStatusAndTabUpdatedSkipChromeStateWhileUpdatingTabStoreAndSnapshot() {
        val store = WorkspaceStore()
        val t1 = tab("t1", status = TabStatus.WORKING, statusDetail = "Booting…", updatedAt = 10L)
        val t2 = tab("t2", status = TabStatus.WORKING, statusDetail = "Indexing…", updatedAt = 10L)
        store.applyEvent(WsServerEvent.Snapshot(tabs = listOf(t1, t2), activeTabId = "t1"))

        val chromeRef = store.chromeState.value
        store.applyEvent(
            WsServerEvent.TabStatus(
                tabId = "t2",
                status = TabStatus.WORKING,
                statusDetail = "Background step 3",
                updatedAt = 20L,
            ),
        )
        assertSame(chromeRef, store.chromeState.value)
        assertEquals("Booting…", store.activeStatusDetail.value)
        assertEquals("Background step 3", store.tabStore("t2")!!.statusDetail.value)

        store.applyEvent(
            WsServerEvent.TabStatus(
                tabId = "t1",
                status = TabStatus.WORKING,
                statusDetail = "Active step 7",
                updatedAt = 30L,
            ),
        )
        assertSame(chromeRef, store.chromeState.value)
        assertEquals("Active step 7", store.activeStatusDetail.value)
        assertEquals("Active step 7", store.tabStore("t1")!!.statusDetail.value)

        store.applyEvent(
            WsServerEvent.TabUpdated(
                tab = t1.copy(statusDetail = "Active step 8", updatedAt = 40L, seq = 9L),
            ),
        )
        assertSame(chromeRef, store.chromeState.value)
        assertEquals("Active step 8", store.activeStatusDetail.value)
        assertEquals(9L, store.latestTab("t1")!!.seq)

        val snap = store.snapshot()
        assertEquals("Active step 8", snap.tabs.first { it.id == "t1" }.statusDetail)
        assertEquals("Background step 3", snap.tabs.first { it.id == "t2" }.statusDetail)
        assertEquals(9L, snap.tabs.first { it.id == "t1" }.seq)

        // Clearing statusDetail to null via progress-only TabStatus must not resurrect the stale
        // chrome tab statusDetail when switching away and back.
        store.applyEvent(
            WsServerEvent.TabStatus(
                tabId = "t1",
                status = TabStatus.WORKING,
                statusDetail = null,
                updatedAt = 50L,
            ),
        )
        assertSame(chromeRef, store.chromeState.value)
        assertNull(store.activeStatusDetail.value)
        store.updateChrome { it.copy(selectedTabId = "t2") }
        assertEquals("Background step 3", store.activeStatusDetail.value)
        store.updateChrome { it.copy(selectedTabId = "t1") }
        assertNull(store.activeStatusDetail.value)
    }

    @Test
    fun perTabMutationsIsolateSiblingTabStoresAndSyncActiveAliasesAtomicallyOnSwitch() {
        val store = WorkspaceStore()
        val t1 = tab("t1", status = TabStatus.WORKING, statusDetail = "Detail 1")
        val t2 = tab("t2", status = TabStatus.IDLE, statusDetail = "Detail 2")
        store.applyEvent(WsServerEvent.Snapshot(tabs = listOf(t1, t2), activeTabId = "t1"))

        val chromeBefore = store.chromeState.value
        val msg1 =
            ChatMessage(
                id = "m1",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "Hello",
                status = MessageStatus.STREAMING,
            )
        store.applyEvent(WsServerEvent.MessageCreated(tabId = "t1", message = msg1))

        val buffer =
            PendingDeltaBuffer(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                flushIntervalMs = 60L,
                clockMs = { 0L },
            )
        buffer.recordDelta(
            event =
                WsServerEvent.MessageDelta(tabId = "t1", messageId = "m1", textDelta = " world"),
            activeTabId = null,
            flushNow = {},
            onScheduledFlush = {},
        )
        assertTrue(buffer.applyToStore(store, tabId = "t1", consume = true))
        assertSame(chromeBefore, store.chromeState.value)
        assertEquals("Hello world", store.activeMessages.value.single().text)
        assertTrue(store.tabStore("t2")!!.messages.value.isEmpty())

        // Populate t2's slices while t1 is active.
        val msg2 = ChatMessage(id = "m2", tabId = "t2", role = MessageRole.USER, text = "Prompt 2")
        val art2 = HtmlArtifact(id = "a2", tabId = "t2", title = "Chart", createdAt = 1L)
        val pending2 = PendingOutgoingMessage(clientMutationId = "mut2", tabId = "t2", text = "Hi")
        store.applyEvent(WsServerEvent.MessageCreated(tabId = "t2", message = msg2))
        store.applyEvent(WsServerEvent.ArtifactCreated(tabId = "t2", artifact = art2))
        store.updateTabPendingOutgoing("t2") { it + pending2 }
        store.updateTabHistory("t2") { it.copy(isSynced = true, hasMoreBefore = true) }

        // Active aliases still reflect t1 until selectedTabId changes.
        assertEquals("m1", store.activeMessages.value.single().id)
        assertTrue(store.activeArtifacts.value.isEmpty())
        assertTrue(store.activePendingOutgoing.value.isEmpty())
        assertFalse(store.activeHistory.value.isSynced)
        assertEquals("Detail 1", store.activeStatusDetail.value)

        // Switching selectedTabId atomically updates all 5 active alias flows.
        store.updateChrome { it.copy(selectedTabId = "t2") }
        assertEquals(listOf(msg2), store.activeMessages.value)
        assertEquals(listOf(art2), store.activeArtifacts.value)
        assertEquals(listOf(pending2), store.activePendingOutgoing.value)
        assertTrue(store.activeHistory.value.isSynced)
        assertTrue(store.activeHistory.value.hasMoreBefore)
        assertEquals("Detail 2", store.activeStatusDetail.value)
    }

    @Test
    fun prunesTabStoresOnDeleteSnapshotAndHostChange() {
        val store = WorkspaceStore()
        store.applyEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tab("t1"), tab("t2"), tab("t3")),
                activeTabId = "t1",
            ),
        )
        assertEquals(3, store.tabStoreCount)

        store.applyEvent(WsServerEvent.TabDeleted(tabId = "t2"))
        assertEquals(2, store.tabStoreCount)
        assertNull(store.tabStore("t2"))

        store.applyEvent(WsServerEvent.Snapshot(tabs = listOf(tab("t3")), activeTabId = "t3"))
        assertEquals(1, store.tabStoreCount)
        assertNull(store.tabStore("t1"))
        assertNotNull(store.tabStore("t3"))

        store.applyConnectingState(
            config = ConnectionConfig(host = "10.0.0.2", port = 7501, token = "tok2"),
            hostChanged = true,
            resolvedLastCwd = "/new",
        )
        assertEquals(0, store.tabStoreCount)
        assertNull(store.tabStore("t3"))
        assertTrue(store.activeMessages.value.isEmpty())
        assertTrue(store.activeArtifacts.value.isEmpty())
        assertNull(store.activeStatusDetail.value)
    }
}
