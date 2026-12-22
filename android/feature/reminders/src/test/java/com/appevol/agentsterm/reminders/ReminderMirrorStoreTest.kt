package com.appevol.agentsterm.reminders

import com.appevol.agentsterm.data.AckReminderHandoffRequest
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.DeleteReminderResponse
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderMediaResponse
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.SingleReminderResponse
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.testing.TestIo
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderMirrorStoreTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class MemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun saveConnectionChecked(config: ConnectionConfig): Boolean {
            cfg = config
            return true
        }

        override fun loadLastTabId(): String? = null

        override fun saveLastTabId(tabId: String?) = Unit

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    private class RecordingAlarmScheduler : ReminderAlarmScheduling {
        val syncedSnapshots = mutableListOf<List<ReminderNote>>()
        val cancelledNoteIds = mutableListOf<String>()

        override fun syncAlarms(notes: List<ReminderNote>, nowMs: Long) {
            syncedSnapshots.add(notes)
        }

        override fun cancelAlarm(noteId: String) {
            cancelledNoteIds.add(noteId)
        }
    }

    private class FakeReminderApi : AgentsTermApiClient() {
        var failAck = false
        var failDownload = false
        val ackCalls = mutableListOf<Pair<String, AckReminderRequest>>()
        val handoffAcks = mutableListOf<Pair<String, AckReminderHandoffRequest>>()
        val mediaDownloads = mutableMapOf<Pair<String, String>, ByteArray>()
        var downloadCount = 0

        override suspend fun createReminder(
            config: ConnectionConfig,
            body: CreateReminderRequest,
        ): SingleReminderResponse =
            SingleReminderResponse(
                reminder =
                    ReminderNote(
                        id = "note_created",
                        title = body.title,
                        body = body.body.orEmpty(),
                        schedule = body.schedule,
                        alert = body.alert ?: AlertConfig(),
                        updatedAt = 2_000L,
                    ),
            )

        override suspend fun deleteReminder(
            config: ConnectionConfig,
            noteId: String,
            actorTabId: String?,
        ): DeleteReminderResponse = DeleteReminderResponse(ok = true, deletedId = noteId)

        override suspend fun ackReminder(
            config: ConnectionConfig,
            noteId: String,
            body: AckReminderRequest,
        ): ReminderNote {
            ackCalls += noteId to body
            if (failAck) throw IOException("offline")
            return ReminderNote(
                id = noteId,
                title = "Server Acked",
                status =
                    if (body.action == ReminderAckAction.COMPLETE) NoteStatus.COMPLETED
                    else NoteStatus.ACTIVE,
                snoozedUntilMs = body.snoozedUntilMs,
                updatedAt = 9_000L,
            )
        }

        override suspend fun uploadReminderImage(
            config: ConnectionConfig,
            noteId: String,
            bytes: ByteArray,
            mimeType: String,
            filename: String?,
            actorTabId: String?,
        ): ReminderMediaResponse {
            val media =
                NoteMediaItem(
                    id = "med_img_1",
                    kind = NoteMediaKind.IMAGE,
                    name = filename ?: "photo.png",
                    mimeType = mimeType,
                    bytes = bytes.size.toLong(),
                )
            return ReminderMediaResponse(
                reminder = ReminderNote(id = noteId, title = "With Img", media = listOf(media)),
                media = media,
            )
        }

        override suspend fun ackReminderHandoff(
            config: ConnectionConfig,
            noteId: String,
            body: AckReminderHandoffRequest,
        ) {
            handoffAcks += noteId to body
        }

        override suspend fun downloadReminderMedia(
            config: ConnectionConfig,
            noteId: String,
            mediaId: String,
        ): ByteArray {
            downloadCount++
            if (failDownload) throw IOException("transient media error")
            return mediaDownloads[noteId to mediaId] ?: throw IOException("not found")
        }
    }

    @Test
    fun mirrorStorePersistsNotesOutboxAndMediaAtomically() {
        val dir = TestIo.childWithin(tempFolder.root, "mirror")
        val store = ReminderMirrorStore(dir)

        assertTrue(store.loadNotes().isEmpty())
        assertTrue(store.loadOutbox().isEmpty())

        val oneShot =
            ReminderNote(
                id = "n_once",
                title = "Doctor",
                lockedByTabId = "tab_1",
                schedule =
                    ReminderSchedule(
                        timezone = "UTC",
                        rules = listOf(ScheduleRule.Once(date = "2026-06-01", time = "09:00")),
                    ),
                alert = AlertConfig(alertType = AlertType.ALARM, snoozeMinutes = 15),
                updatedAt = 100L,
            )
        val recurring =
            ReminderNote(
                id = "n_daily",
                title = "Standup",
                pinned = true,
                lockedByTabId = "tab_1",
                schedule =
                    ReminderSchedule(
                        timezone = "UTC",
                        rules = listOf(ScheduleRule.Daily(times = listOf("10:00"), interval = 1)),
                    ),
                updatedAt = 50L,
            )

        store.saveNotes(listOf(oneShot, recurring))
        assertEquals(listOf("n_once", "n_daily"), store.loadNotes().map { it.id })

        // Upsert sorts pinned first.
        store.upsertNote(oneShot.copy(title = "Doctor Visit"))
        assertEquals(listOf("n_daily", "n_once"), store.loadNotes().map { it.id })
        assertEquals("Doctor Visit", store.getNote("n_once")?.title)

        // Offline snooze updates snoozedUntilMs & records outbox entry.
        val nowMs = 1_780_304_400_000L
        val snoozed =
            store.applyLocalAck(
                noteId = "n_once",
                request = AckReminderRequest(action = ReminderAckAction.SNOOZE),
                nowMs = nowMs,
            )
        assertNotNull(snoozed)
        assertEquals(nowMs + 15 * 60_000L, snoozed?.snoozedUntilMs)
        assertEquals(1, store.loadOutbox().size)
        assertEquals(ReminderAckAction.SNOOZE, store.loadOutbox().single().request.action)

        // Offline dismiss on one-shot auto-completes it; recurring stays active.
        val dismissedOnce =
            store.applyLocalAck(
                noteId = "n_once",
                request = AckReminderRequest(action = ReminderAckAction.DISMISS),
                nowMs = nowMs + 1_000L,
            )
        assertEquals(NoteStatus.COMPLETED, dismissedOnce?.status)
        assertNull(dismissedOnce?.nextTriggerAtMs)

        val dismissedDaily =
            store.applyLocalAck(
                noteId = "n_daily",
                request = AckReminderRequest(action = ReminderAckAction.DISMISS),
                nowMs = nowMs + 1_000L,
            )
        assertEquals(NoteStatus.ACTIVE, dismissedDaily?.status)
        assertEquals(1, dismissedDaily?.occurrenceCount)
        assertNotNull(dismissedDaily?.nextTriggerAtMs)
        assertEquals(3, store.loadOutbox().size)

        store.clearOutboxEntries(2)
        assertEquals(1, store.loadOutbox().size)
        assertEquals("n_daily", store.loadOutbox().single().noteId)

        // Media cache infers PNG/HTML extensions and rejects path traversal.
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val savedPng = store.saveMediaBytes("med_1", pngBytes)
        assertTrue(savedPng.name.endsWith(".png"))
        assertEquals(savedPng, store.mediaFile("med_1"))
        assertArrayEquals(pngBytes, store.mediaFile("med_1")?.readBytes())

        val htmlBytes = "<!doctype html><html><body>Hi</body></html>".toByteArray()
        val savedHtml = store.saveMediaBytes("med_2", htmlBytes)
        assertTrue(savedHtml.name.endsWith(".html"))
        assertNull(store.mediaFile("../evil"))

        store.pruneUnreferencedMedia(
            listOf(
                oneShot.copy(
                    media = listOf(NoteMediaItem(id = "med_1", kind = NoteMediaKind.IMAGE)),
                ),
            ),
        )
        assertNotNull(store.mediaFile("med_1"))
        assertNull(store.mediaFile("med_2"))

        store.removeNote("n_once")
        assertNull(store.getNote("n_once"))
    }

    @Test
    fun controllerPersistsLocallyAndReconcilesHostCheckoutsHandoffsAndDeletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = TestIo.childWithin(tempFolder.root, "ctrl_mirror")
        val mirror = ReminderMirrorStore(dir)
        val phoneOnlyNote =
            ReminderNote(
                id = "n_phone",
                title = "Phone-only permanent note",
                updatedAt = 200L,
            )
        val lockedNote =
            ReminderNote(
                id = "n_locked",
                title = "Agent Working Note",
                lockedByTabId = "tab_1",
                media =
                    listOf(
                        NoteMediaItem(
                            id = "med_small",
                            kind = NoteMediaKind.HTML_ARTIFACT,
                            bytes = 128L,
                        ),
                    ),
                updatedAt = 100L,
            )
        mirror.saveNotes(listOf(phoneOnlyNote, lockedNote))

        val api = FakeReminderApi()
        api.mediaDownloads["n_locked" to "med_small"] = "<html>ok</html>".toByteArray()
        val repo =
            AgentsTermRepository(
                api = api,
                settings =
                    MemorySettings(
                        ConnectionConfig(host = "100.64.0.10", port = 7501, token = "tok"),
                    ),
                ioDispatcher = dispatcher,
            )
        val scheduler = RecordingAlarmScheduler()
        var now = 1_780_304_400_000L
        val controller =
            ReminderController(
                repository = repo,
                mirrorStore = mirror,
                alarmScheduler = scheduler,
                scope = this,
                ioDispatcher = dispatcher,
                clockMs = { now },
            )
        try {
            // Immediately seeded from phone store before any network sync.
            assertEquals(listOf("n_phone", "n_locked"), controller.notes.value.map { it.id })

            // Local human edit saves immediately without network and updates alarms.
            val created =
                controller.saveDraftLocal(
                    existingNoteId = null,
                    title = "Created Offline",
                    body = "Body text",
                    schedule = null,
                    alert = AlertConfig(),
                )
            assertNotNull(created)
            assertTrue(controller.notes.value.any { it.id == created!!.id })

            // Offline ack on a locked note falls back to local store + outbox.
            api.failAck = true
            val snoozeReq =
                AckReminderRequest(action = ReminderAckAction.SNOOZE, snoozeMinutes = 10)
            val offlineAck = controller.ackNote("n_locked", snoozeReq)
            assertTrue(offlineAck.isSuccess)
            assertEquals(
                now + 600_000L,
                controller.notes.value.first { it.id == "n_locked" }.snoozedUntilMs,
            )
            assertEquals(1, mirror.loadOutbox().size)
            assertTrue(scheduler.syncedSnapshots.isNotEmpty())

            // Host snapshot with only n_locked keeps phone-only notes untouched, replays outbox,
            // and downloads missing media.
            api.failAck = false
            controller.reconcileHostSnapshot(
                hostNotes = listOf(lockedNote),
                pendingDeletedIds = emptyList(),
            )
            assertEquals(0, mirror.loadOutbox().size)
            assertTrue(controller.notes.value.any { it.id == "n_phone" })
            assertTrue(controller.notes.value.any { it.id == created!!.id })
            assertEquals(
                "Server Acked",
                controller.notes.value.first { it.id == "n_locked" }.title,
            )
            assertNotNull(mirror.mediaFile("med_small"))

            // Cached loadMediaBytes serves directly from disk without a second network call.
            val downloadsBefore = api.downloadCount
            val loaded = controller.loadMediaBytes("n_locked", "med_small")
            assertTrue(loaded.isSuccess)
            assertEquals("<html>ok</html>", loaded.getOrThrow().toString(Charsets.UTF_8))
            assertEquals(downloadsBefore, api.downloadCount)

            // Host detaches n_locked -> phone saves unlocked final copy and ACKs handoff.
            val detached =
                lockedNote.copy(
                    title = "Agent Final Edit",
                    lockedByTabId = null,
                    updatedAt = 50_000L,
                )
            controller.reconcileHostUpsert(detached)
            val savedDetached = controller.notes.value.first { it.id == "n_locked" }
            assertEquals("Agent Final Edit", savedDetached.title)
            assertNull(savedDetached.lockedByTabId)
            assertEquals(
                "n_locked" to AckReminderHandoffRequest(updatedAt = 50_000L, deleted = false),
                api.handoffAcks.last(),
            )

            // Agent deletion via pendingDeletedIds deletes locally and ACKs delete handoff.
            controller.reconcileHostSnapshot(
                hostNotes = emptyList(),
                pendingDeletedIds = listOf("n_locked"),
            )
            assertTrue(controller.notes.value.none { it.id == "n_locked" })
            assertTrue("n_locked" in scheduler.cancelledNoteIds)
            assertEquals(
                "n_locked" to AckReminderHandoffRequest(updatedAt = null, deleted = true),
                api.handoffAcks.last(),
            )

            // Deleting a phone-only note locally removes it and cancels its alarm.
            assertTrue(controller.deleteNoteLocal("n_phone"))
            assertTrue(controller.notes.value.none { it.id == "n_phone" })
            assertTrue("n_phone" in scheduler.cancelledNoteIds)
        } finally {
            repo.close()
        }
    }

    @Test
    fun pruneWithoutArgsPreservesNewlyAttachedMediaAndLoadMediaFallsBackOnReadError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = TestIo.childWithin(tempFolder.root, "race_mirror")
        val mirror = ReminderMirrorStore(dir)
        val created =
            mirror.createLocalNote(
                title = "With Photo",
                body = "",
                schedule = null,
                alert = AlertConfig(),
            )
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val withPhoto =
            checkNotNull(
                mirror.addLocalImage(created.id, pngBytes, "image/png", filename = "shot.png"),
            )
        val mediaId = withPhoto.media.single().id
        val orphan = mirror.saveMediaBytes("med_orphan", pngBytes, "png")
        assertTrue(orphan.isFile)

        // Lock-internal prune reads the latest notes.json so newly attached media survives.
        mirror.pruneUnreferencedMedia()
        assertNotNull(mirror.mediaFile(mediaId))
        assertNull(mirror.mediaFile("med_orphan"))

        // If the cached file becomes unreadable, loadMediaBytes falls back to downloading.
        val api = FakeReminderApi()
        api.mediaDownloads[created.id to mediaId] = "fallback-bytes".toByteArray()
        val repo =
            AgentsTermRepository(
                api = api,
                settings =
                    MemorySettings(
                        ConnectionConfig(host = "100.64.0.10", port = 7501, token = "tok"),
                    ),
                ioDispatcher = dispatcher,
            )
        val controller =
            ReminderController(
                repository = repo,
                mirrorStore = mirror,
                alarmScheduler = RecordingAlarmScheduler(),
                scope = this,
                ioDispatcher = dispatcher,
            )
        val mediaFile = checkNotNull(mirror.mediaFile(mediaId))
        mediaFile.setReadable(false)
        try {
            val loaded = controller.loadMediaBytes(created.id, mediaId)
            assertTrue(loaded.isSuccess)
            assertEquals("fallback-bytes", loaded.getOrThrow().toString(Charsets.UTF_8))
            assertEquals(1, api.downloadCount)
        } finally {
            mediaFile.setReadable(true)
            repo.close()
        }
    }
}
