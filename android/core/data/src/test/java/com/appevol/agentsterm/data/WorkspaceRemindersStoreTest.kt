package com.appevol.agentsterm.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceRemindersStoreTest {
    @Test
    fun snapshotAndReminderWsEventsUpdateChromeAndSnapshotState() {
        val store = WorkspaceStore()
        val note1 = ReminderNote(id = "n1", title = "First", updatedAt = 100L)
        val note2 = ReminderNote(id = "n2", title = "Pinned", pinned = true, updatedAt = 50L)

        store.applyEvent(
            WsServerEvent.Snapshot(
                tabs = emptyList(),
                reminders = listOf(note2, note1),
                streamEpoch = "ep1",
            ),
        )
        assertEquals(listOf("n2", "n1"), store.chromeState.value.reminders.map { it.id })
        assertEquals(listOf("n2", "n1"), store.snapshot().reminders.map { it.id })

        // ReminderCreated inserts & sorts (pinned first, then updatedAt desc).
        val note3 = ReminderNote(id = "n3", title = "Newest", updatedAt = 200L)
        store.applyEvent(WsServerEvent.ReminderCreated(reminder = note3))
        assertEquals(listOf("n2", "n3", "n1"), store.chromeState.value.reminders.map { it.id })

        // ReminderUpdated replaces in place and re-sorts when pinned changes.
        store.applyEvent(
            WsServerEvent.ReminderUpdated(
                reminder = note1.copy(title = "First Pinned", pinned = true, updatedAt = 300L),
            ),
        )
        assertEquals(listOf("n1", "n2", "n3"), store.chromeState.value.reminders.map { it.id })
        assertEquals("First Pinned", store.chromeState.value.reminders.first().title)

        // ReminderDeleted removes the note.
        store.applyEvent(WsServerEvent.ReminderDeleted(reminderId = "n2"))
        assertEquals(listOf("n1", "n3"), store.chromeState.value.reminders.map { it.id })

        // Round-trip via WorkspaceState snapshot & fromSnapshot preserves reminders.
        val snap = store.snapshot()
        assertEquals(listOf("n1", "n3"), snap.toChromeState().reminders.map { it.id })
        val restored = WorkspaceStore.fromSnapshot(snap)
        assertEquals(listOf("n1", "n3"), restored.chromeState.value.reminders.map { it.id })

        // Host change clears stale reminders; same host keeps them.
        store.applyConnectingState(
            config = ConnectionConfig(host = "100.64.0.2", port = 7501, token = "tok"),
            hostChanged = false,
            resolvedLastCwd = null,
        )
        assertEquals(2, store.chromeState.value.reminders.size)

        store.applyConnectingState(
            config = ConnectionConfig(host = "100.64.0.3", port = 7501, token = "tok"),
            hostChanged = true,
            resolvedLastCwd = null,
        )
        assertTrue(store.chromeState.value.reminders.isEmpty())
    }
}
