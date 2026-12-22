package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AttachReminderHtmlArtifactRequest
import com.appevol.agentsterm.data.CheckConflictsRequest
import com.appevol.agentsterm.data.CheckConflictsResponse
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
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.UpcomingRemindersResponse
import com.appevol.agentsterm.data.UpdateReminderRequest
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderSyncRepositoryTest {
    private val validConfig = ConnectionConfig(host = "100.64.0.10", port = 7501, token = "tok")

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

    private class NoOpSocket : WebSocket {
        override fun request(): Request =
            Request.Builder().url("http://100.64.0.10:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = true

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakeReminderApi : AgentsTermApiClient() {
        var wsOnOpen: (() -> Unit)? = null
        var wsOnEvent: ((WsServerEvent) -> Unit)? = null
        val notes = linkedMapOf<String, ReminderNote>()
        var lastClearSchedule: Boolean? = null
        var tab = TabRecord(id = "t1", title = "Agent", agent = AgentKind.Claude, cwd = "/repo")

        override suspend fun listReminders(
            config: ConnectionConfig,
            status: NoteStatus?,
            tag: String?,
            query: String?,
            scheduledOnly: Boolean?,
            notesOnly: Boolean?,
        ): List<ReminderNote> = notes.values.toList()

        override suspend fun createReminder(
            config: ConnectionConfig,
            body: CreateReminderRequest,
        ): SingleReminderResponse {
            val created = ReminderNote(id = "n_new", title = body.title, body = body.body.orEmpty())
            notes[created.id] = created
            return SingleReminderResponse(reminder = created)
        }

        override suspend fun getReminder(config: ConnectionConfig, noteId: String): ReminderNote =
            notes.getValue(noteId)

        override suspend fun updateReminder(
            config: ConnectionConfig,
            noteId: String,
            body: UpdateReminderRequest,
            clearSchedule: Boolean,
        ): SingleReminderResponse {
            lastClearSchedule = clearSchedule
            val cur = notes.getValue(noteId)
            val updated =
                cur.copy(
                    title = body.title ?: cur.title,
                    schedule = if (clearSchedule) null else (body.schedule ?: cur.schedule),
                )
            notes[noteId] = updated
            return SingleReminderResponse(reminder = updated)
        }

        override suspend fun deleteReminder(
            config: ConnectionConfig,
            noteId: String,
            actorTabId: String?,
        ): DeleteReminderResponse {
            notes.remove(noteId)
            return DeleteReminderResponse(ok = true, deletedId = noteId)
        }

        override suspend fun ackReminder(
            config: ConnectionConfig,
            noteId: String,
            body: AckReminderRequest,
        ): ReminderNote {
            val updated = notes.getValue(noteId).copy(snoozedUntilMs = body.snoozedUntilMs)
            notes[noteId] = updated
            return updated
        }

        override suspend fun uploadReminderImage(
            config: ConnectionConfig,
            noteId: String,
            bytes: ByteArray,
            mimeType: String,
            filename: String?,
            actorTabId: String?,
        ): ReminderMediaResponse {
            val item =
                NoteMediaItem(
                    id = "m_img",
                    kind = NoteMediaKind.IMAGE,
                    name = filename ?: "pic.png",
                    mimeType = mimeType,
                    bytes = bytes.size.toLong(),
                )
            val updated = notes.getValue(noteId).copy(media = listOf(item))
            notes[noteId] = updated
            return ReminderMediaResponse(reminder = updated, media = item)
        }

        override suspend fun attachReminderArtifact(
            config: ConnectionConfig,
            noteId: String,
            body: AttachReminderHtmlArtifactRequest,
        ): ReminderMediaResponse {
            val item = NoteMediaItem(id = "m_html", kind = NoteMediaKind.HTML_ARTIFACT)
            val updated = notes.getValue(noteId).copy(media = notes.getValue(noteId).media + item)
            notes[noteId] = updated
            return ReminderMediaResponse(reminder = updated, media = item)
        }

        override suspend fun downloadReminderMedia(
            config: ConnectionConfig,
            noteId: String,
            mediaId: String,
        ): ByteArray = "media-$mediaId".toByteArray()

        override suspend fun deleteReminderMedia(
            config: ConnectionConfig,
            noteId: String,
            mediaId: String,
            actorTabId: String?,
        ): ReminderNote {
            val cur = notes.getValue(noteId)
            val updated = cur.copy(media = cur.media.filterNot { it.id == mediaId })
            notes[noteId] = updated
            return updated
        }

        override suspend fun getUpcomingReminders(
            config: ConnectionConfig,
            fromMs: Long?,
            toMs: Long?,
            days: Int?,
        ): UpcomingRemindersResponse =
            UpcomingRemindersResponse(
                fromMs = fromMs ?: 0L,
                toMs = toMs ?: 1000L,
                occurrences = emptyList(),
            )

        override suspend fun checkReminderConflicts(
            config: ConnectionConfig,
            body: CheckConflictsRequest,
        ): CheckConflictsResponse = CheckConflictsResponse(conflicts = emptyList())

        override suspend fun attachTabNotes(
            config: ConnectionConfig,
            tabId: String,
            noteIds: List<String>,
            notes: List<ReminderNote>,
        ): TabNotesMutationResponse {
            for (pushed in notes) {
                this.notes[pushed.id] = pushed
            }
            tab =
                tab.copy(
                    attachedNoteIds = (tab.attachedNoteIds + noteIds).distinct(),
                    seq = tab.seq + 1,
                )
            val locked = noteIds.map { id ->
                val updated = this.notes.getValue(id).copy(lockedByTabId = tabId)
                this.notes[id] = updated
                updated
            }
            return TabNotesMutationResponse(tab = tab, reminders = locked)
        }

        override suspend fun detachTabNote(
            config: ConnectionConfig,
            tabId: String,
            noteId: String,
        ): TabNotesMutationResponse {
            tab =
                tab.copy(
                    attachedNoteIds = tab.attachedNoteIds.filterNot { it == noteId },
                    seq = tab.seq + 1,
                )
            val unlocked = notes.getValue(noteId).copy(lockedByTabId = null)
            notes[noteId] = unlocked
            return TabNotesMutationResponse(tab = tab, reminders = listOf(unlocked))
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
        ): WebSocket {
            wsOnOpen = onOpen
            wsOnEvent = onEvent
            return NoOpSocket()
        }
    }

    @Test
    fun repositoryReminderAndTabNoteApisKeepChromeStateInSync() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeReminderApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(validConfig),
                ioDispatcher = dispatcher,
            )
        try {
            repo.connect(validConfig)
            api.wsOnOpen?.invoke()
            api.wsOnEvent?.invoke(
                WsServerEvent.Snapshot(
                    tabs = listOf(api.tab),
                    activeTabId = "t1",
                    streamEpoch = "ep1",
                ),
            )

            val created = repo.createReminder(CreateReminderRequest(title = "Camp")).getOrThrow()
            assertEquals("n_new", created.reminder.id)
            assertEquals(listOf("n_new"), repo.chromeState.value.reminders.map { it.id })

            val updated =
                repo
                    .updateReminder(
                        "n_new",
                        UpdateReminderRequest(title = "Summer Camp"),
                        clearSchedule = true,
                    )
                    .getOrThrow()
            assertEquals(true, api.lastClearSchedule)
            assertEquals("Summer Camp", updated.reminder.title)
            assertEquals("Summer Camp", repo.chromeState.value.reminders.single().title)

            val attached = repo.attachTabNotes("t1", listOf("n_new")).getOrThrow()
            assertEquals(listOf("n_new"), attached.tab.attachedNoteIds)
            assertEquals("t1", repo.chromeState.value.reminders.single().lockedByTabId)
            assertEquals(listOf("n_new"), repo.chromeState.value.tabs.single().attachedNoteIds)

            val detached = repo.detachTabNote("t1", "n_new").getOrThrow()
            assertTrue(detached.tab.attachedNoteIds.isEmpty())
            assertEquals(null, repo.chromeState.value.reminders.single().lockedByTabId)

            val imgRes =
                repo
                    .uploadReminderImage("n_new", byteArrayOf(1, 2, 3), "image/png", "a.png")
                    .getOrThrow()
            assertEquals("m_img", imgRes.media.id)
            assertArrayEquals(
                "media-m_img".toByteArray(),
                repo.downloadReminderMedia("n_new", "m_img").getOrThrow(),
            )

            val artRes =
                repo
                    .attachReminderArtifact(
                        "n_new",
                        AttachReminderHtmlArtifactRequest(html = "<h1>Hi</h1>", title = "Doc"),
                    )
                    .getOrThrow()
            assertEquals("m_html", artRes.media.id)
            assertEquals(2, repo.chromeState.value.reminders.single().media.size)

            repo.deleteReminderMedia("n_new", "m_img").getOrThrow()
            assertEquals(1, repo.chromeState.value.reminders.single().media.size)

            val acked =
                repo
                    .ackReminder(
                        "n_new",
                        AckReminderRequest(
                            action = ReminderAckAction.SNOOZE,
                            snoozedUntilMs = 999L,
                        ),
                    )
                    .getOrThrow()
            assertEquals(999L, acked.snoozedUntilMs)

            assertTrue(repo.getUpcomingReminders(days = 7).isSuccess)
            assertTrue(
                repo
                    .checkReminderConflicts(
                        CheckConflictsRequest(
                            schedule =
                                ReminderSchedule(
                                    timezone = "UTC",
                                    rules = listOf(ScheduleRule.Daily(times = listOf("09:00"))),
                                ),
                        ),
                    )
                    .isSuccess,
            )

            assertEquals("n_new", repo.getReminder("n_new").getOrThrow().id)
            assertEquals(1, repo.listReminders().getOrThrow().size)

            repo.deleteReminder("n_new").getOrThrow()
            assertTrue(repo.chromeState.value.reminders.isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test
    fun encodeUpdateReminderBodyEmitsExplicitNullScheduleOnlyWhenClearing() {
        val absent =
            encodeUpdateReminderBody(UpdateReminderRequest(title = "Keep"), clearSchedule = false)
        assertEquals("""{"title":"Keep"}""", absent)

        val clearedWithFields =
            encodeUpdateReminderBody(UpdateReminderRequest(title = "Plain"), clearSchedule = true)
        assertEquals("""{"title":"Plain","schedule":null}""", clearedWithFields)

        val clearedEmpty = encodeUpdateReminderBody(UpdateReminderRequest(), clearSchedule = true)
        assertEquals("""{"schedule":null}""", clearedEmpty)

        val sched =
            ReminderSchedule(
                timezone = "UTC",
                rules = listOf(ScheduleRule.Daily(times = listOf("09:00"))),
            )
        val nonNullSchedule =
            encodeUpdateReminderBody(UpdateReminderRequest(schedule = sched), clearSchedule = true)
        assertTrue(nonNullSchedule.contains("\"timezone\":\"UTC\""))
        assertTrue(!nonNullSchedule.contains("\"schedule\":null"))
    }
}
