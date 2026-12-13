package com.appevol.agentsterm.reminders

import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AttachReminderHtmlArtifactRequest
import com.appevol.agentsterm.data.CheckConflictsRequest
import com.appevol.agentsterm.data.CheckConflictsResponse
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.DeleteReminderResponse
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.ReminderMediaResponse
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.SingleReminderResponse
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.data.UpdateReminderRequest
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.HttpStatusException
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
 * Coordinates persistent notes/reminders between [AgentsTermRepository], [ReminderMirrorStore], and
 * [ReminderAlarmScheduling]. Immediately seeds [notes] from disk on init so the Notes tab works
 * offline before the VM connects.
 */
class ReminderController(
    private val repository: AgentsTermRepository,
    private val mirrorStore: ReminderMirrorStore,
    private val alarmScheduler: ReminderAlarmScheduling,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _notes = MutableStateFlow<List<ReminderNote>>(mirrorStore.loadNotes())
    val notes: StateFlow<List<ReminderNote>> = _notes.asStateFlow()

    private val outboxFlushMutex = Mutex()
    private val prefetchMutex = Mutex()

    /** Reloads cached notes from [mirrorStore] (e.g. after a background alarm receiver ack). */
    fun reloadFromMirror() {
        val loaded = mirrorStore.loadNotes()
        _notes.value = loaded
        alarmScheduler.syncAlarms(loaded, clockMs())
    }

    /**
     * Reconciles a freshly synced server snapshot with local mirror state, replays any queued
     * offline acknowledgements, updates alarms, and prefetches small media attachments.
     */
    fun onRemoteNotesSynced(remoteNotes: List<ReminderNote>) {
        val outbox = mirrorStore.loadOutbox()
        val reconciled = applyOutboxOverlay(remoteNotes, outbox)
        mirrorStore.saveNotes(reconciled)
        mirrorStore.pruneUnreferencedMedia(reconciled)
        _notes.value = reconciled
        alarmScheduler.syncAlarms(reconciled, clockMs())

        if (outbox.isNotEmpty()) {
            scope.launch(ioDispatcher) { flushOutbox() }
        }
        scope.launch(ioDispatcher) { prefetchSmallMedia(reconciled) }
    }

    suspend fun refreshNotes(): Result<List<ReminderNote>> =
        repository.listReminders().onSuccess(::onRemoteNotesSynced)

    suspend fun createNote(request: CreateReminderRequest): Result<SingleReminderResponse> =
        repository.createReminder(request).onSuccess { resp -> applyLocalUpsert(resp.reminder) }

    suspend fun updateNote(
        noteId: String,
        request: UpdateReminderRequest,
        clearSchedule: Boolean = false,
    ): Result<SingleReminderResponse> =
        repository.updateReminder(noteId, request, clearSchedule = clearSchedule).onSuccess { resp
            ->
            applyLocalUpsert(resp.reminder)
        }

    suspend fun deleteNote(noteId: String): Result<DeleteReminderResponse> =
        repository.deleteReminder(noteId).onSuccess {
            val existing = mirrorStore.getNote(noteId)
            existing?.media?.forEach { mirrorStore.deleteMediaFile(it.id) }
            mirrorStore.removeNote(noteId)
            val updated = mirrorStore.loadNotes()
            _notes.value = updated
            alarmScheduler.cancelAlarm(noteId)
            alarmScheduler.syncAlarms(updated, clockMs())
        }

    /**
     * Acknowledges a fired reminder online when connected, or falls back to local mirror + outbox
     * so alarms/notifications can always be snoozed, dismissed, or completed offline.
     */
    suspend fun ackNote(noteId: String, request: AckReminderRequest): Result<ReminderNote> {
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
        val local = mirrorStore.applyLocalAck(noteId, request, clockMs()) ?: return online
        val next = mirrorStore.loadNotes()
        _notes.value = next
        alarmScheduler.syncAlarms(next, clockMs())
        return Result.success(local)
    }

    suspend fun uploadImage(
        noteId: String,
        bytes: ByteArray,
        mimeType: String,
        filename: String? = null,
    ): Result<ReminderMediaResponse> =
        repository.uploadReminderImage(noteId, bytes, mimeType, filename).onSuccess { resp ->
            val ext = extensionForMedia(resp.media)
            withContext(ioDispatcher) { mirrorStore.saveMediaBytes(resp.media.id, bytes, ext) }
            applyLocalUpsert(resp.reminder)
        }

    suspend fun attachArtifact(
        noteId: String,
        request: AttachReminderHtmlArtifactRequest,
    ): Result<ReminderMediaResponse> =
        repository.attachReminderArtifact(noteId, request).onSuccess { resp ->
            request.html?.let { html ->
                withContext(ioDispatcher) {
                    mirrorStore.saveMediaBytes(
                        resp.media.id,
                        html.toByteArray(Charsets.UTF_8),
                        ext = "html",
                    )
                }
            }
            applyLocalUpsert(resp.reminder)
        }

    suspend fun deleteMedia(noteId: String, mediaId: String): Result<ReminderNote> =
        repository.deleteReminderMedia(noteId, mediaId).onSuccess { updated ->
            withContext(ioDispatcher) { mirrorStore.deleteMediaFile(mediaId) }
            applyLocalUpsert(updated)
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

    suspend fun attachNotesToTab(
        tabId: String,
        noteIds: List<String>,
    ): Result<TabNotesMutationResponse> =
        repository.attachTabNotes(tabId, noteIds).onSuccess { resp ->
            resp.reminders.forEach(mirrorStore::upsertNote)
            val updated = mirrorStore.loadNotes()
            _notes.value = updated
            alarmScheduler.syncAlarms(updated, clockMs())
        }

    suspend fun detachNoteFromTab(
        tabId: String,
        noteId: String,
    ): Result<TabNotesMutationResponse> =
        repository.detachTabNote(tabId, noteId).onSuccess { resp ->
            resp.reminders.forEach(mirrorStore::upsertNote)
            val updated = mirrorStore.loadNotes()
            _notes.value = updated
            alarmScheduler.syncAlarms(updated, clockMs())
        }

    suspend fun checkConflicts(request: CheckConflictsRequest): Result<CheckConflictsResponse> =
        repository.checkReminderConflicts(request)

    private fun applyLocalUpsert(note: ReminderNote) {
        mirrorStore.upsertNote(note)
        val updated = mirrorStore.loadNotes()
        _notes.value = updated
        alarmScheduler.syncAlarms(updated, clockMs())
    }

    private fun applyOutboxOverlay(
        remoteNotes: List<ReminderNote>,
        outbox: List<PendingReminderAck>,
    ): List<ReminderNote> {
        if (outbox.isEmpty()) return ReminderMirrorStore.sortNotes(remoteNotes)
        val byId = remoteNotes.associateByTo(LinkedHashMap()) { it.id }
        for (entry in outbox) {
            val current = byId[entry.noteId] ?: continue
            byId[entry.noteId] =
                ReminderMirrorStore.applyAckToNote(current, entry.request, entry.createdAtMs)
        }
        return ReminderMirrorStore.sortNotes(byId.values.toList())
    }

    private suspend fun flushOutbox() {
        outboxFlushMutex.withLock {
            val pending = mirrorStore.loadOutbox()
            if (pending.isEmpty()) return
            var flushed = 0
            for (entry in pending) {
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
                val next = mirrorStore.loadNotes()
                _notes.value = next
                alarmScheduler.syncAlarms(next, clockMs())
            }
        }
    }

    private suspend fun prefetchSmallMedia(notes: List<ReminderNote>) {
        prefetchMutex.withLock {
            for (note in notes) {
                for (item in note.media) {
                    if (item.bytes > MAX_PREFETCH_MEDIA_BYTES) continue
                    if (mirrorStore.mediaFile(item.id) != null) continue
                    val res = repository.downloadReminderMedia(note.id, item.id)
                    val bytes = res.getOrNull() ?: continue
                    mirrorStore.saveMediaBytes(item.id, bytes, extensionForMedia(item))
                }
            }
        }
    }

    companion object {
        private const val MAX_PREFETCH_MEDIA_BYTES = 2L * 1024L * 1024L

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
