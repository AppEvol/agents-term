package com.appevol.agentsterm.reminders

import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.HttpStatusException
import com.appevol.agentsterm.sync.ReminderHostEventListener
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Platform alarm-scheduling bridge implemented by `:feature-reminders`'s `ReminderAlarmScheduler`.
 */
interface ReminderAlarmScheduling {
    fun syncAlarms(notes: List<ReminderNote>, nowMs: Long = System.currentTimeMillis())

    fun cancelAlarm(noteId: String)
}

/**
 * Phone-first coordinator for permanent notes/reminders, Android alarms, and temporary host
 * checkouts while an agent tab holds an exclusive write lock.
 *
 * All permanent notes and media live in [ReminderMirrorStore] on the phone (always available
 * offline and online). When a note is attached to an agent tab, the phone checks out a temporary
 * copy to the host; agent edits stream back over WebSocket and save immediately to the phone. On
 * detach/close, the phone saves the final state (plus any new media) and acknowledges handoff so
 * the host deletes its temporary copy.
 */
class ReminderController(
    private val repository: AgentsTermRepository,
    private val mirrorStore: ReminderMirrorStore,
    private val alarmScheduler: ReminderAlarmScheduling,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : ReminderHostEventListener {
    private val _notes = MutableStateFlow<List<ReminderNote>>(mirrorStore.loadNotes())
    val notes: StateFlow<List<ReminderNote>> = _notes.asStateFlow()

    private val hostSyncMutex = Mutex()
    private val outboxFlushMutex = Mutex()

    /** Returns the phone's current permanent notes snapshot (used by live daemon read RPCs). */
    fun currentNotes(): List<ReminderNote> = _notes.value

    /** Reloads notes from [mirrorStore] (e.g. after a background alarm receiver ack). */
    fun reloadFromMirror() {
        val loaded = mirrorStore.loadNotes()
        _notes.value = loaded
        alarmScheduler.syncAlarms(loaded, clockMs())
    }

    /**
     * Creates or updates an unlocked note directly in the phone's permanent store and refreshes
     * alarms immediately. Returns the persisted note, or null if the target note is locked/missing.
     */
    fun saveDraftLocal(
        existingNoteId: String?,
        title: String,
        body: String,
        schedule: ReminderSchedule?,
        alert: AlertConfig,
        keepComplexSchedule: Boolean = false,
    ): ReminderNote? {
        val now = clockMs()
        val saved =
            if (existingNoteId == null) {
                mirrorStore.createLocalNote(
                    title = title,
                    body = body,
                    schedule = schedule,
                    alert = alert,
                    nowMs = now,
                )
            } else {
                mirrorStore.updateLocalNote(existingNoteId, nowMs = now) { existing ->
                    val nextSchedule = if (keepComplexSchedule) existing.schedule else schedule
                    val clearedSchedule = existing.schedule != null && nextSchedule == null
                    existing.copy(
                        title = title.trim(),
                        body = body,
                        schedule = nextSchedule,
                        alert = if (keepComplexSchedule) existing.alert else alert,
                        snoozedUntilMs = if (clearedSchedule) null else existing.snoozedUntilMs,
                        occurrenceCount = if (clearedSchedule) 0 else existing.occurrenceCount,
                    )
                }
            } ?: return null
        publishMirrorNotes()
        return saved
    }

    /** Updates the status (`ACTIVE`, `COMPLETED`, `ARCHIVED`) of an unlocked note on the phone. */
    fun setStatusLocal(noteId: String, status: NoteStatus): ReminderNote? {
        val updated =
            mirrorStore.updateLocalNote(noteId, nowMs = clockMs()) { existing ->
                existing.copy(
                    status = status,
                    snoozedUntilMs =
                        if (status == NoteStatus.ACTIVE) existing.snoozedUntilMs else null,
                )
            } ?: return null
        publishMirrorNotes()
        return updated
    }

    /** Pins or unpins an unlocked note on the phone. */
    fun setPinnedLocal(noteId: String, pinned: Boolean): ReminderNote? {
        val updated =
            mirrorStore.updateLocalNote(noteId, nowMs = clockMs()) { existing ->
                existing.copy(pinned = pinned)
            } ?: return null
        publishMirrorNotes()
        return updated
    }

    /** Permanently deletes an unlocked note and its owned media from the phone store. */
    fun deleteNoteLocal(noteId: String): Boolean {
        val existing = mirrorStore.getNote(noteId) ?: return false
        if (existing.lockedByTabId != null) return false
        val deleted = mirrorStore.deleteLocalNote(noteId)
        if (deleted) {
            alarmScheduler.cancelAlarm(noteId)
            publishMirrorNotes()
        }
        return deleted
    }

    /** Stores a photo directly on the phone and attaches it to an unlocked note. */
    fun attachPhotoLocal(
        noteId: String,
        bytes: ByteArray,
        mimeType: String,
        filename: String? = null,
    ): ReminderNote? {
        val updated =
            mirrorStore.addLocalImage(
                noteId = noteId,
                bytes = bytes,
                mimeType = mimeType,
                filename = filename,
                nowMs = clockMs(),
            ) ?: return null
        publishMirrorNotes()
        return updated
    }

    /** Removes a media attachment from an unlocked note and deletes its local file. */
    fun deleteMediaLocal(noteId: String, mediaId: String): ReminderNote? {
        val updated =
            mirrorStore.removeLocalMedia(noteId = noteId, mediaId = mediaId, nowMs = clockMs())
                ?: return null
        publishMirrorNotes()
        return updated
    }

    /**
     * Acknowledges a fired reminder (dismiss, snooze, or complete).
     *
     * For unlocked notes, applies immediately to the phone's permanent store. For notes currently
     * checked out to an agent tab, forwards the ack to the host when online or queues it in the
     * outbox so the agent sees the ack on reconnect.
     */
    suspend fun ackNote(noteId: String, request: AckReminderRequest): Result<ReminderNote> {
        val existing = mirrorStore.getNote(noteId)
        if (existing?.lockedByTabId == null) {
            val local =
                mirrorStore.applyLocalAck(
                    noteId = noteId,
                    request = request,
                    nowMs = clockMs(),
                    recordOutboxIfLocked = false,
                ) ?: return Result.failure(IllegalStateException("Note not found: $noteId"))
            publishMirrorNotes()
            return Result.success(local)
        }
        val online = repository.ackReminder(noteId, request)
        if (online.isSuccess) {
            val updated = online.getOrThrow()
            applyLocalUpsert(updated)
            return online
        }
        val err = online.exceptionOrNull()
        if (err is CancellationException) throw err
        if (err is HttpStatusException && err.statusCode in 400..499) {
            return online
        }
        val local =
            mirrorStore.applyLocalAck(
                noteId = noteId,
                request = request,
                nowMs = clockMs(),
                recordOutboxIfLocked = true,
            ) ?: return online
        publishMirrorNotes()
        return Result.success(local)
    }

    suspend fun loadMediaBytes(noteId: String, mediaId: String): Result<ByteArray> {
        val cached =
            withContext(ioDispatcher) {
                mirrorStore.mediaFile(mediaId)?.takeIf { it.isFile }?.readBytes()
            }
        if (cached != null) return Result.success(cached)
        return repository.downloadReminderMedia(noteId, mediaId).onSuccess { bytes ->
            val ext =
                _notes.value
                    .firstOrNull { it.id == noteId }
                    ?.media
                    ?.firstOrNull { it.id == mediaId }
                    ?.let(::extensionForMedia)
            withContext(ioDispatcher) { mirrorStore.saveMediaBytes(mediaId, bytes, ext) }
        }
    }

    fun cachedMediaFile(mediaId: String): File? = mirrorStore.mediaFile(mediaId)

    /** Returns unlocked phone notes matching [noteIds] ready to be checked out to an agent tab. */
    fun notesForCheckout(noteIds: List<String>): List<ReminderNote> {
        val byId = _notes.value.associateBy { it.id }
        return noteIds.distinct().mapNotNull { id -> byId[id]?.takeIf { it.lockedByTabId == null } }
    }

    /**
     * Marks notes checked out to [tabId] on the phone and stages any local media files onto the
     * host's temporary checkout directory in the background.
     */
    fun onNotesCheckedOutToTab(tabId: String, notes: List<ReminderNote>) {
        if (notes.isEmpty()) return
        for (note in notes) {
            mirrorStore.upsertNote(note.copy(lockedByTabId = tabId))
        }
        publishMirrorNotes()
        scope.launch(ioDispatcher) { stageMediaForNotes(notes) }
    }

    suspend fun attachNotesToTab(
        tabId: String,
        noteIds: List<String>,
    ): Result<TabNotesMutationResponse> {
        val checkoutNotes = notesForCheckout(noteIds)
        return repository.attachTabNotes(tabId, noteIds, checkoutNotes).onSuccess { resp ->
            resp.reminders.forEach(mirrorStore::upsertNote)
            publishMirrorNotes()
            scope.launch(ioDispatcher) { stageMediaForNotes(resp.reminders) }
        }
    }

    suspend fun detachNoteFromTab(
        tabId: String,
        noteId: String,
    ): Result<TabNotesMutationResponse> =
        repository.detachTabNote(tabId, noteId).onSuccess { resp ->
            scope.launch(ioDispatcher) {
                hostSyncMutex.withLock {
                    for (note in resp.reminders) {
                        absorbAndAckUnlockedHostNote(note)
                    }
                    publishMirrorNotes()
                }
            }
        }

    override fun onHostReminderSnapshot(
        hostNotes: List<ReminderNote>,
        pendingDeletedIds: List<String>,
    ) {
        scope.launch(ioDispatcher) { reconcileHostSnapshot(hostNotes, pendingDeletedIds) }
    }

    override fun onHostReminderUpserted(note: ReminderNote) {
        scope.launch(ioDispatcher) { reconcileHostUpsert(note) }
    }

    override fun onHostReminderDeleted(noteId: String) {
        scope.launch(ioDispatcher) { reconcileHostDelete(noteId) }
    }

    internal suspend fun reconcileHostSnapshot(
        hostNotes: List<ReminderNote>,
        pendingDeletedIds: List<String>,
    ) {
        hostSyncMutex.withLock {
            val activeLockedIds =
                hostNotes.filter { it.lockedByTabId != null }.mapTo(HashSet()) { it.id }
            mirrorStore.clearStaleLocks(activeLockedIds)

            for (deletedId in pendingDeletedIds) {
                if (mirrorStore.deleteLocalNote(deletedId)) {
                    alarmScheduler.cancelAlarm(deletedId)
                }
                repository.ackReminderHandoff(deletedId, deleted = true)
            }

            for (hostNote in hostNotes) {
                if (hostNote.lockedByTabId != null) {
                    downloadMissingMedia(hostNote)
                    mirrorStore.upsertNote(hostNote)
                } else {
                    absorbAndAckUnlockedHostNote(hostNote)
                }
            }

            val allNotes = mirrorStore.loadNotes()
            mirrorStore.pruneUnreferencedMedia(allNotes)
            publishMirrorNotes()
            flushOutbox(activeLockedIds)
        }
    }

    internal suspend fun reconcileHostUpsert(hostNote: ReminderNote) {
        hostSyncMutex.withLock {
            if (hostNote.lockedByTabId != null) {
                downloadMissingMedia(hostNote)
                mirrorStore.upsertNote(hostNote)
            } else {
                absorbAndAckUnlockedHostNote(hostNote)
            }
            mirrorStore.pruneUnreferencedMedia(mirrorStore.loadNotes())
            publishMirrorNotes()
        }
    }

    internal suspend fun reconcileHostDelete(noteId: String) {
        hostSyncMutex.withLock {
            mirrorStore.deleteLocalNote(noteId)
            alarmScheduler.cancelAlarm(noteId)
            publishMirrorNotes()
            repository.ackReminderHandoff(noteId, deleted = true)
        }
    }

    private suspend fun absorbAndAckUnlockedHostNote(hostNote: ReminderNote) {
        val unlocked = hostNote.copy(lockedByTabId = null)
        val local = mirrorStore.getNote(unlocked.id)
        val shouldAdopt =
            local == null || local.lockedByTabId != null || unlocked.updatedAt >= local.updatedAt
        if (shouldAdopt) {
            val mediaReady = downloadMissingMedia(unlocked)
            if (!mediaReady) {
                // Keep the host copy unacknowledged until transient media download succeeds.
                return
            }
            mirrorStore.upsertNote(unlocked)
        }
        repository.ackReminderHandoff(unlocked.id, updatedAt = unlocked.updatedAt)
    }

    /**
     * Downloads any media files referenced by [note] that are not yet saved in [mirrorStore].
     * Returns `true` when all media are present locally (or permanently absent via 404), or `false`
     * on a transient network/server error so the caller defers handoff acknowledgement.
     */
    private suspend fun downloadMissingMedia(note: ReminderNote): Boolean {
        for (item in note.media) {
            if (mirrorStore.mediaFile(item.id) != null) continue
            val res = repository.downloadReminderMedia(note.id, item.id)
            if (res.isSuccess) {
                mirrorStore.saveMediaBytes(item.id, res.getOrThrow(), extensionForMedia(item))
            } else {
                val err = res.exceptionOrNull()
                if (err is CancellationException) throw err
                if (err is HttpStatusException && err.statusCode == 404) {
                    continue
                }
                return false
            }
        }
        return true
    }

    private suspend fun stageMediaForNotes(notes: List<ReminderNote>) {
        for (note in notes) {
            for (item in note.media) {
                val file = mirrorStore.mediaFile(item.id)?.takeIf { it.isFile } ?: continue
                val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
                repository.stageReminderMedia(
                    noteId = note.id,
                    mediaId = item.id,
                    bytes = bytes,
                    mimeType = item.mimeType,
                )
            }
        }
    }

    private fun applyLocalUpsert(note: ReminderNote) {
        mirrorStore.upsertNote(note)
        publishMirrorNotes()
    }

    private fun publishMirrorNotes() {
        val updated = mirrorStore.loadNotes()
        _notes.value = updated
        alarmScheduler.syncAlarms(updated, clockMs())
    }

    private suspend fun flushOutbox(activeHostLockedIds: Set<String>) {
        outboxFlushMutex.withLock {
            val pending = mirrorStore.loadOutbox()
            if (pending.isEmpty()) return
            var flushed = 0
            for (entry in pending) {
                if (entry.noteId !in activeHostLockedIds) {
                    // Note is no longer checked out on the host; local phone store already has it.
                    flushed++
                    continue
                }
                val res = repository.ackReminder(entry.noteId, entry.request)
                if (res.isSuccess) {
                    mirrorStore.upsertNote(res.getOrThrow())
                    flushed++
                } else {
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is HttpStatusException && err.statusCode in 400..499) {
                        flushed++
                    } else {
                        break
                    }
                }
            }
            if (flushed > 0) {
                mirrorStore.clearOutboxEntries(flushed)
                publishMirrorNotes()
            }
        }
    }

    companion object {
        private fun extensionForMedia(item: NoteMediaItem): String? =
            when (item.kind) {
                NoteMediaKind.HTML_ARTIFACT -> "html"
                NoteMediaKind.IMAGE ->
                    when (item.mimeType.lowercase()) {
                        "image/png" -> "png"
                        "image/jpeg",
                        "image/jpg" -> "jpg"
                        "image/gif" -> "gif"
                        "image/webp" -> "webp"
                        "image/bmp" -> "bmp"
                        else -> item.name.substringAfterLast('.', "").takeIf { it.isNotEmpty() }
                    }
            }
    }
}
