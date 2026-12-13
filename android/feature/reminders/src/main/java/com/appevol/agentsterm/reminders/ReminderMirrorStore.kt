package com.appevol.agentsterm.reminders

import android.content.Context
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.RemindersResponse
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import okio.Buffer

data class PendingReminderAck(
    val noteId: String,
    val request: AckReminderRequest,
    val createdAtMs: Long,
)

/**
 * Atomic local mirror of notes/reminders, offline acknowledgement outbox, and cached media files.
 * Safe to instantiate from the main app process, BroadcastReceivers, and foreground services.
 */
class ReminderMirrorStore(private val rootDir: File) {
    private val lock: Any = locksByDir.computeIfAbsent(rootDir.absolutePath) { Any() }
    private val notesFile: File
        get() = File(rootDir, NOTES_FILENAME)

    private val outboxFile: File
        get() = File(rootDir, OUTBOX_FILENAME)

    private val mediaDir: File
        get() = File(rootDir, MEDIA_DIRNAME)

    fun loadNotes(): List<ReminderNote> =
        synchronized(lock) {
            val file = notesFile
            if (!file.isFile) return emptyList()
            runCatching {
                    decodeAgentsTermJson<RemindersResponse>(file.readText(Charsets.UTF_8)).reminders
                }
                .getOrDefault(emptyList())
        }

    fun saveNotes(notes: List<ReminderNote>) {
        synchronized(lock) {
            writeAtomicText(notesFile, encodeAgentsTermJson(RemindersResponse(notes)))
        }
    }

    fun upsertNote(note: ReminderNote) {
        synchronized(lock) {
            val current = loadNotesLocked()
            val updated =
                if (current.any { it.id == note.id }) {
                    current.map { if (it.id == note.id) note else it }
                } else {
                    current + note
                }
            writeAtomicText(notesFile, encodeAgentsTermJson(RemindersResponse(sortNotes(updated))))
        }
    }

    fun removeNote(noteId: String) {
        synchronized(lock) {
            val current = loadNotesLocked()
            val filtered = current.filterNot { it.id == noteId }
            if (filtered.size != current.size) {
                writeAtomicText(notesFile, encodeAgentsTermJson(RemindersResponse(filtered)))
            }
        }
    }

    fun getNote(noteId: String): ReminderNote? =
        synchronized(lock) { loadNotesLocked().firstOrNull { it.id == noteId } }

    /**
     * Applies an alarm/notification acknowledgement locally for immediate offline feedback and
     * records it in `outbox.json` to be flushed once the daemon reconnects.
     */
    fun applyLocalAck(
        noteId: String,
        request: AckReminderRequest,
        nowMs: Long = System.currentTimeMillis(),
    ): ReminderNote? =
        synchronized(lock) {
            val current = loadNotesLocked()
            val idx = current.indexOfFirst { it.id == noteId }
            if (idx < 0) return null
            val updated = applyAckToNote(current[idx], request, nowMs)
            val nextNotes = ArrayList(current).apply { set(idx, updated) }
            writeAtomicText(
                notesFile,
                encodeAgentsTermJson(RemindersResponse(sortNotes(nextNotes))),
            )
            val nextOutbox =
                loadOutboxLocked() +
                    PendingReminderAck(noteId = noteId, request = request, createdAtMs = nowMs)
            writeAtomicText(outboxFile, encodeOutbox(nextOutbox))
            updated
        }

    fun loadOutbox(): List<PendingReminderAck> = synchronized(lock) { loadOutboxLocked() }

    fun clearOutboxEntries(upToCount: Int) {
        if (upToCount <= 0) return
        synchronized(lock) {
            val current = loadOutboxLocked()
            val remaining = if (upToCount >= current.size) emptyList() else current.drop(upToCount)
            writeAtomicText(outboxFile, encodeOutbox(remaining))
        }
    }

    fun mediaFile(mediaId: String): File? {
        val safeId = sanitizeMediaId(mediaId) ?: return null
        return synchronized(lock) {
            val dir = mediaDir
            if (!dir.isDirectory) return null
            val prefix = "$safeId."
            dir.listFiles()?.firstOrNull { f ->
                f.isFile && (f.name == safeId || f.name.startsWith(prefix))
            }
        }
    }

    fun saveMediaBytes(mediaId: String, bytes: ByteArray, ext: String? = null): File {
        val safeId = sanitizeMediaId(mediaId) ?: throw IllegalArgumentException("Invalid mediaId")
        val resolvedExt = sanitizeExt(ext) ?: inferExtension(bytes)
        return synchronized(lock) {
            ensureDir(mediaDir)
            // Remove any stale file under a different extension for the same mediaId.
            val prefix = "$safeId."
            mediaDir.listFiles()?.forEach { existing ->
                if (
                    existing.isFile && (existing.name == safeId || existing.name.startsWith(prefix))
                ) {
                    val targetName = "$safeId.$resolvedExt"
                    if (existing.name != targetName) existing.delete()
                }
            }
            val target = File(mediaDir, "$safeId.$resolvedExt")
            writeAtomicBytes(target, bytes)
            target
        }
    }

    fun deleteMediaFile(mediaId: String) {
        val safeId = sanitizeMediaId(mediaId) ?: return
        synchronized(lock) {
            val dir = mediaDir
            if (!dir.isDirectory) return
            val prefix = "$safeId."
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name == safeId || f.name.startsWith(prefix))) {
                    f.delete()
                }
            }
        }
    }

    fun pruneUnreferencedMedia(activeNotes: List<ReminderNote>) {
        val referenced = HashSet<String>()
        for (note in activeNotes) {
            for (item in note.media) referenced.add(item.id)
        }
        synchronized(lock) {
            val dir = mediaDir
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                if (f.isFile) {
                    val baseId = f.name.substringBefore('.')
                    if (baseId !in referenced) f.delete()
                }
            }
        }
    }

    private fun loadNotesLocked(): List<ReminderNote> {
        val file = notesFile
        if (!file.isFile) return emptyList()
        return runCatching {
                decodeAgentsTermJson<RemindersResponse>(file.readText(Charsets.UTF_8)).reminders
            }
            .getOrDefault(emptyList())
    }

    private fun loadOutboxLocked(): List<PendingReminderAck> {
        val file = outboxFile
        if (!file.isFile) return emptyList()
        return runCatching { decodeOutbox(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    private fun ensureDir(dir: File) {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create directory: ${dir.absolutePath}")
        }
    }

    private fun writeAtomicText(target: File, content: String) {
        writeAtomicBytes(target, content.toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomicBytes(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null) ensureDir(parent)
        val tmp = File(parent ?: rootDir, "${target.name}.tmp.${UUID.randomUUID()}")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    throw IOException("Atomic rename failed for ${target.name}")
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        private const val NOTES_FILENAME = "notes.json"
        private const val OUTBOX_FILENAME = "outbox.json"
        private const val MEDIA_DIRNAME = "media"
        private const val MAX_SNOOZE_MINUTES = 24 * 60
        private val locksByDir = ConcurrentHashMap<String, Any>()
        private val ackRequestAdapter: JsonAdapter<AckReminderRequest> =
            AgentsTermMoshi.adapter(AckReminderRequest::class.java)

        fun defaultDir(context: Context): File = File(context.filesDir, "reminders_mirror")

        internal fun applyAckToNote(
            note: ReminderNote,
            request: AckReminderRequest,
            nowMs: Long,
        ): ReminderNote {
            val mutated =
                when (request.action) {
                    ReminderAckAction.DISMISS -> applyDismiss(note, request, nowMs)
                    ReminderAckAction.SNOOZE -> applySnooze(note, request, nowMs)
                    ReminderAckAction.COMPLETE ->
                        note.copy(
                            status = NoteStatus.COMPLETED,
                            snoozedUntilMs = null,
                            lastDismissedAtMs = nowMs,
                            lastTriggeredAtMs = request.triggeredAtMs ?: note.lastTriggeredAtMs,
                            updatedAt = nowMs,
                        )
                }
            val nextTrigger = ReminderScheduleEngine.nextEffectiveTriggerMs(mutated, nowMs)
            return mutated.copy(nextTriggerAtMs = nextTrigger)
        }

        private fun applyDismiss(
            note: ReminderNote,
            request: AckReminderRequest,
            nowMs: Long,
        ): ReminderNote {
            val nextCount = note.occurrenceCount + 1
            val anchor = request.triggeredAtMs?.let { maxOf(it, nowMs) } ?: nowMs
            val candidate =
                note.copy(
                    snoozedUntilMs = null,
                    lastTriggeredAtMs = request.triggeredAtMs ?: note.lastTriggeredAtMs ?: nowMs,
                    lastDismissedAtMs = nowMs,
                    occurrenceCount = nextCount,
                    updatedAt = nowMs,
                )
            val shouldComplete = shouldCompleteAfterDismiss(candidate, anchor)
            return if (shouldComplete) candidate.copy(status = NoteStatus.COMPLETED) else candidate
        }

        private fun applySnooze(
            note: ReminderNote,
            request: AckReminderRequest,
            nowMs: Long,
        ): ReminderNote {
            val snoozeUntil =
                request.snoozedUntilMs?.takeIf { it > nowMs }
                    ?: run {
                        val mins =
                            (request.snoozeMinutes ?: note.alert.snoozeMinutes).coerceIn(
                                1,
                                MAX_SNOOZE_MINUTES,
                            )
                        nowMs + mins * 60_000L
                    }
            return note.copy(
                snoozedUntilMs = snoozeUntil,
                lastTriggeredAtMs = request.triggeredAtMs ?: note.lastTriggeredAtMs,
                updatedAt = nowMs,
            )
        }

        private fun shouldCompleteAfterDismiss(note: ReminderNote, anchorMs: Long): Boolean {
            val sched = note.schedule ?: return false
            val maxOcc = sched.maxOccurrences
            if (maxOcc != null && note.occurrenceCount >= maxOcc) {
                return true
            }
            if (ReminderScheduleEngine.isOneShot(sched)) return true
            val allExplicitDates =
                sched.rules.all { it is ScheduleRule.Once || it is ScheduleRule.Dates }
            return allExplicitDates &&
                ReminderScheduleEngine.nextTriggerAfter(sched, anchorMs, note.occurrenceCount) ==
                    null
        }

        internal fun sortNotes(notes: List<ReminderNote>): List<ReminderNote> =
            notes.sortedWith(
                compareByDescending<ReminderNote> { it.pinned }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.id },
            )

        private fun sanitizeMediaId(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 128) return null
            return if (trimmed.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                trimmed
            } else {
                null
            }
        }

        private fun sanitizeExt(raw: String?): String? {
            val cleaned = raw?.trim()?.trimStart('.')?.lowercase() ?: return null
            if (cleaned.isEmpty() || cleaned.length > 10) return null
            return if (cleaned.all { it.isLetterOrDigit() }) cleaned else null
        }

        private fun hasBytesAt(bytes: ByteArray, offset: Int, vararg expected: Int): Boolean {
            if (bytes.size < offset + expected.size) return false
            for (i in expected.indices) {
                if ((bytes[offset + i].toInt() and 0xFF) != expected[i]) return false
            }
            return true
        }

        private fun inferExtension(bytes: ByteArray): String =
            when {
                hasBytesAt(bytes, 0, 0x89, 0x50, 0x4E, 0x47) -> "png"
                hasBytesAt(bytes, 0, 0xFF, 0xD8, 0xFF) -> "jpg"
                hasBytesAt(bytes, 0, 'G'.code, 'I'.code, 'F'.code) -> "gif"
                hasBytesAt(bytes, 0, 'R'.code, 'I'.code) &&
                    hasBytesAt(bytes, 8, 'W'.code, 'E'.code) -> "webp"
                hasBytesAt(bytes, 0, 'B'.code, 'M'.code) -> "bmp"
                looksLikeHtml(bytes) -> "html"
                else -> "bin"
            }

        private fun looksLikeHtml(bytes: ByteArray): Boolean {
            var idx = 0
            while (idx < bytes.size && idx < 64 && bytes[idx].toInt().toChar().isWhitespace()) {
                idx++
            }
            return idx < bytes.size && bytes[idx] == '<'.code.toByte()
        }

        private fun encodeOutbox(entries: List<PendingReminderAck>): String {
            val buf = Buffer()
            val writer = JsonWriter.of(buf)
            writer.beginArray()
            for (entry in entries) {
                writer.beginObject()
                writer.name("noteId").value(entry.noteId)
                writer.name("request")
                ackRequestAdapter.toJson(writer, entry.request)
                writer.name("createdAtMs").value(entry.createdAtMs)
                writer.endObject()
            }
            writer.endArray()
            writer.flush()
            return buf.readUtf8()
        }

        private fun decodeOutbox(raw: String): List<PendingReminderAck> {
            val reader = JsonReader.of(Buffer().writeUtf8(raw))
            val out = ArrayList<PendingReminderAck>()
            reader.beginArray()
            while (reader.hasNext()) {
                out.add(readPendingAck(reader))
            }
            reader.endArray()
            return out
        }

        private fun readPendingAck(reader: JsonReader): PendingReminderAck {
            var noteId: String? = null
            var request: AckReminderRequest? = null
            var createdAtMs = 0L
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "noteId" -> noteId = reader.nextString()
                    "request" -> request = ackRequestAdapter.fromJson(reader)
                    "createdAtMs" -> createdAtMs = reader.nextLong()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            return PendingReminderAck(
                noteId = noteId ?: throw JsonDataException("Missing noteId in PendingReminderAck"),
                request =
                    request ?: throw JsonDataException("Missing request in PendingReminderAck"),
                createdAtMs = createdAtMs,
            )
        }
    }
}
