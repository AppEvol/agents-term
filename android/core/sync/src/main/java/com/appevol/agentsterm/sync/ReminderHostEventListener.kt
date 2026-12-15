package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.ReminderNote

/**
 * Receives temporary host checkout, handoff, and agent-deletion events delivered over the daemon
 * WebSocket so the phone's permanent notes store can stay synchronized without treating an empty
 * host snapshot as a deletion of phone-owned notes.
 */
interface ReminderHostEventListener {
    fun onHostReminderSnapshot(
        hostNotes: List<ReminderNote>,
        pendingDeletedIds: List<String>,
    )

    fun onHostReminderUpserted(note: ReminderNote)

    fun onHostReminderDeleted(noteId: String)
}
