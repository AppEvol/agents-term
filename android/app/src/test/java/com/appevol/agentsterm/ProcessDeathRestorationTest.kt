package com.appevol.agentsterm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.core.content.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import com.appevol.agentsterm.reminders.alarm.ReminderAlarmScheduler
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.ui.AppRoute
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.NoteFullModeTarget
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

/**
 * Simulates real Android OS process death by:
 * 1. Saving Activity/Compose/SavedStateHandle state into a `Bundle` via `saveInstanceState`.
 * 2. Marshalling and unmarshalling that `Bundle` through an Android [Parcel] (catching any
 *    non-Parcelable objects).
 * 3. Destroying the Activity and its `ViewModelStore`, then creating a fresh `MainActivity` /
 *    `MainViewModel` with the restored `Bundle`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ProcessDeathRestorationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        context = ApplicationProvider.getApplicationContext()
        clearLocalState()
    }

    @After
    fun tearDown() {
        ShadowChoreographer.reset()
        clearLocalState()
    }

    private fun clearLocalState() {
        context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
        context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
        ReminderMirrorStore.defaultDir(context).deleteRecursively()
    }

    private fun parcelRoundTrip(source: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(source)
            val bytes = parcel.marshall()
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            requireNotNull(parcel.readBundle(MainActivity::class.java.classLoader))
        } finally {
            parcel.recycle()
        }
    }

    private fun drainMainLooperBounded(maxTasks: Int = 32) {
        val shadowLooper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(maxTasks) {
            if (shadowLooper.isIdle) return
            shadowLooper.runOneTask()
        }
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            drainMainLooperBounded()
            if (predicate()) return
            Thread.sleep(15L)
        }
        drainMainLooperBounded()
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private fun seedSavedConnection(
        host: String = "127.0.0.1",
        port: Int = 7501,
        token: String = "saved-tok",
    ) {
        SettingsStore(context)
            .saveConnection(ConnectionConfig(host = host, port = port, token = token))
    }

    @Test
    fun mainActivityProcessDeathRestoresActiveTabStreamingMessageAndQueuedPrompt() {
        val tabOther =
            TabRecord(
                id = "tab_other",
                title = "Idle Tab",
                agent = AgentKind.Claude,
                cwd = "/work/other",
                status = TabStatus.IDLE,
            )
        val tabStream =
            TabRecord(
                id = "tab_stream",
                title = "Streaming Tab",
                agent = AgentKind.Claude,
                cwd = "/work/stream",
                status = TabStatus.WORKING,
                statusDetail = "Editing files",
                seq = 12L,
                queuedMessages = listOf(QueuedMessage(id = "q_1", text = "Run tests next")),
            )
        val userMsg =
            ChatMessage(
                id = "m_u1",
                tabId = tabStream.id,
                role = MessageRole.USER,
                text = "Implement state restoration",
            )
        val streamingMsg =
            ChatMessage(
                id = "m_a1",
                tabId = tabStream.id,
                role = MessageRole.ASSISTANT,
                text = "Partial streaming output...",
                status = MessageStatus.STREAMING,
            )
        val wsConnections = CopyOnWriteArrayList<WebSocket>()
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path == "/ws" ->
                            MockResponse()
                                .withWebSocketUpgrade(
                                    object : WebSocketListener() {
                                        override fun onOpen(
                                            webSocket: WebSocket,
                                            response: Response,
                                        ) {
                                            wsConnections.add(webSocket)
                                            webSocket.send(
                                                encodeAgentsTermJson<WsServerEvent>(
                                                    WsServerEvent.Snapshot(
                                                        activeTabId = tabOther.id,
                                                        tabs = listOf(tabOther, tabStream),
                                                        server = ServerInfo(version = "1.0.0"),
                                                        streamEpoch = "epoch-1",
                                                    ),
                                                ),
                                            )
                                        }

                                        override fun onMessage(
                                            webSocket: WebSocket,
                                            text: String,
                                        ) {
                                            val cmd = runCatching {
                                                decodeAgentsTermJson<WsClientMessage>(text)
                                            }
                                                .getOrNull()
                                            if (
                                                cmd is WsClientMessage.TabSubscribe &&
                                                    cmd.tabId == tabStream.id
                                            ) {
                                                webSocket.send(
                                                    encodeAgentsTermJson<WsServerEvent>(
                                                        WsServerEvent.TabSync(
                                                            mode = TabSyncMode.RESET,
                                                            tab = tabStream,
                                                            tabId = tabStream.id,
                                                            messages =
                                                                listOf(userMsg, streamingMsg),
                                                            seq = 12L,
                                                            streamEpoch = "epoch-1",
                                                            syncId = cmd.syncId,
                                                            totalCount = 2,
                                                        ),
                                                    ),
                                                )
                                            }
                                        }
                                    },
                                )

                        path == "/api/info" ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(encodeAgentsTermJson(ServerInfo(version = "1.0.0")))

                        path == "/api/tabs/${tabStream.id}/messages" ->
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    encodeAgentsTermJson(
                                        TabMessagesResponse(
                                            tab = tabStream,
                                            messages = listOf(userMsg, streamingMsg),
                                            seq = 12L,
                                            streamEpoch = "epoch-1",
                                            totalCount = 2,
                                        ),
                                    ),
                                )

                        path == "/api/tabs/${tabStream.id}/read" ->
                            MockResponse().setResponseCode(200).setBody("{}")

                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        server.start()
        try {
            seedSavedConnection(host = server.hostName, port = server.port, token = "tok-1")
            val launchIntent = Intent(context, MainActivity::class.java)
            val savedState = Bundle()
            lateinit var vmBeforeDeath: MainViewModel

            val c1 = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
            try {
                val activity1 = c1.get()
                vmBeforeDeath = ViewModelProvider(activity1)[MainViewModel::class.java]
                waitUntil {
                    vmBeforeDeath.chromeState.value.connectionState == ConnectionState.CONNECTED
                }
                // User selects tabStream (which is WORKING + STREAMING + has a queued prompt).
                vmBeforeDeath.selectTab(tabStream.id)
                waitUntil {
                    vmBeforeDeath.chromeState.value.activeTab?.id == tabStream.id &&
                        vmBeforeDeath.activeMessages.value.size == 2
                }
                assertEquals(
                    MessageStatus.STREAMING,
                    vmBeforeDeath.activeMessages.value.last().status,
                )
                assertEquals(
                    listOf("Run tests next"),
                    vmBeforeDeath.chromeState.value.activeTab?.queuedMessages?.map { it.text },
                )

                c1.saveInstanceState(savedState)
            } finally {
                c1.pause().stop().destroy()
            }

            val parcelRestored = parcelRoundTrip(savedState)
            val c2 =
                Robolectric.buildActivity(MainActivity::class.java, launchIntent)
                    .create(parcelRestored)
                    .start()
                    .postCreate(parcelRestored)
                    .resume()
                    .visible()
            try {
                val activity2 = c2.get()
                val vmAfterDeath = ViewModelProvider(activity2)[MainViewModel::class.java]
                assertNotSame(vmBeforeDeath, vmAfterDeath)

                waitUntil {
                    vmAfterDeath.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                        vmAfterDeath.chromeState.value.activeTab?.id == tabStream.id &&
                        vmAfterDeath.activeMessages.value.size == 2
                }
                assertEquals(AppRoute.Workspace, vmAfterDeath.route.value)
                assertEquals(
                    MessageStatus.STREAMING,
                    vmAfterDeath.activeMessages.value.last().status,
                )
                assertEquals(
                    "Partial streaming output...",
                    vmAfterDeath.activeMessages.value.last().text,
                )
                assertEquals(
                    listOf("Run tests next"),
                    vmAfterDeath.chromeState.value.activeTab?.queuedMessages?.map { it.text },
                )
            } finally {
                c2.pause().stop().destroy()
            }
        } finally {
            wsConnections.forEach { runCatching { it.close(1000, "test done") } }
            server.shutdown()
        }
    }

    @Test
    fun mainActivityProcessDeathRestoresSettingsAndConnectRoutes() {
        seedSavedConnection()
        val launchIntent = Intent(context, MainActivity::class.java)
        val savedState = Bundle()
        lateinit var vm1: MainViewModel

        val c1 = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        try {
            vm1 = ViewModelProvider(c1.get())[MainViewModel::class.java]
            vm1.openConnectionSettings(preferSsh = true)
            vm1.openAppSettings()
            assertEquals(
                AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
                vm1.route.value,
            )
            c1.saveInstanceState(savedState)
        } finally {
            c1.pause().stop().destroy()
        }

        val parcelRestored = parcelRoundTrip(savedState)
        val c2 =
            Robolectric.buildActivity(MainActivity::class.java, launchIntent)
                .create(parcelRestored)
                .start()
                .postCreate(parcelRestored)
                .resume()
                .visible()
        try {
            val vm2 = ViewModelProvider(c2.get())[MainViewModel::class.java]
            assertNotSame(vm1, vm2)
            assertEquals(
                AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
                vm2.route.value,
            )
            vm2.closeAppSettings()
            assertEquals(AppRoute.Connect(preferSsh = true), vm2.route.value)
        } finally {
            c2.pause().stop().destroy()
        }
    }

    @Test
    fun mainActivityProcessDeathRestoresAppearanceRouteWithSettingsReturnTo() {
        val launchIntent = Intent(context, MainActivity::class.java)
        val savedState = Bundle()
        val vm1: MainViewModel

        val c1 = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        try {
            vm1 = ViewModelProvider(c1.get())[MainViewModel::class.java]
            vm1.openConnectionSettings(preferSsh = true)
            vm1.openAppSettings()
            vm1.openAppearanceSettings()
            assertEquals(
                AppRoute.Appearance(
                    returnTo = AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
                ),
                vm1.route.value,
            )
            c1.saveInstanceState(savedState)
        } finally {
            c1.pause().stop().destroy()
        }

        val parcelRestored = parcelRoundTrip(savedState)
        val c2 =
            Robolectric.buildActivity(MainActivity::class.java, launchIntent)
                .create(parcelRestored)
                .start()
                .postCreate(parcelRestored)
                .resume()
                .visible()
        try {
            val vm2 = ViewModelProvider(c2.get())[MainViewModel::class.java]
            assertNotSame(vm1, vm2)
            assertEquals(
                AppRoute.Appearance(
                    returnTo = AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
                ),
                vm2.route.value,
            )
            vm2.closeAppearanceSettings()
            assertEquals(
                AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)),
                vm2.route.value,
            )
            vm2.closeAppSettings()
            assertEquals(AppRoute.Connect(preferSsh = true), vm2.route.value)
        } finally {
            c2.pause().stop().destroy()
        }
    }

    @Test
    fun mainActivityProcessDeathRestoresNotesTabAndFullModeOfflineFromMirror() {
        seedSavedConnection()
        val note =
            ReminderNote(
                id = "note_offline_1",
                title = "Offline Mirrored Note",
                body = "Survives process death without daemon connection.",
                status = NoteStatus.ACTIVE,
                updatedAt = 500L,
            )
        ReminderMirrorStore(ReminderMirrorStore.defaultDir(context)).saveNotes(listOf(note))

        val launchIntent = Intent(context, MainActivity::class.java)
        val savedState = Bundle()
        lateinit var vm1: MainViewModel

        val c1 = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        try {
            vm1 = ViewModelProvider(c1.get())[MainViewModel::class.java]
            vm1.notesNav.openNoteInFullMode(note.id)
            assertTrue(vm1.notesNav.isNotesSelected.value)
            assertEquals(NoteFullModeTarget.Existing(note.id), vm1.notesNav.fullModeTarget.value)
            c1.saveInstanceState(savedState)
        } finally {
            c1.pause().stop().destroy()
        }

        val parcelRestored = parcelRoundTrip(savedState)
        val c2 =
            Robolectric.buildActivity(MainActivity::class.java, launchIntent)
                .create(parcelRestored)
                .start()
                .postCreate(parcelRestored)
                .resume()
                .visible()
        try {
            val vm2 = ViewModelProvider(c2.get())[MainViewModel::class.java]
            assertNotSame(vm1, vm2)
            assertTrue(vm2.notesNav.isNotesSelected.value)
            assertEquals(NoteFullModeTarget.Existing(note.id), vm2.notesNav.fullModeTarget.value)
            assertEquals(listOf(note), vm2.reminders.notes.value)
        } finally {
            c2.pause().stop().destroy()
        }
    }

    @Test
    fun mainActivityProcessDeathDoesNotRefireConsumedDeepLinkOrNoteIntent() {
        seedSavedConnection()
        val pairingIntent =
            Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("agentsterm://connect?host=127.0.0.1&port=7501&token=link-tok"),
                )
                .setClass(context, MainActivity::class.java)
        val savedPairingBundle = Bundle()

        val c1 = Robolectric.buildActivity(MainActivity::class.java, pairingIntent).setup()
        try {
            val vm1 = ViewModelProvider(c1.get())[MainViewModel::class.java]
            assertEquals(AppRoute.Connect(preferSsh = false), vm1.route.value)
            vm1.clearPendingPairingConfig()
            vm1.closeConnectionSettingsIfConfigured()
            assertEquals(AppRoute.Workspace, vm1.route.value)
            c1.saveInstanceState(savedPairingBundle)
        } finally {
            c1.pause().stop().destroy()
        }

        val restoredPairingBundle = parcelRoundTrip(savedPairingBundle)
        val c2 =
            Robolectric.buildActivity(MainActivity::class.java, pairingIntent)
                .create(restoredPairingBundle)
                .start()
                .postCreate(restoredPairingBundle)
                .resume()
                .visible()
        try {
            val vm2 = ViewModelProvider(c2.get())[MainViewModel::class.java]
            assertEquals(AppRoute.Workspace, vm2.route.value)
            assertNull(vm2.pendingPairingConfig.value)
        } finally {
            c2.pause().stop().destroy()
        }

        // Verify EXTRA_OPEN_NOTE_ID also does not re-open Notes after user exited Notes.
        val noteIntent =
            Intent(context, MainActivity::class.java)
                .putExtra(ReminderAlarmScheduler.EXTRA_OPEN_NOTE_ID, "note_alarm_9")
        val savedNoteBundle = Bundle()
        val n1 = Robolectric.buildActivity(MainActivity::class.java, noteIntent).setup()
        try {
            val vm1 = ViewModelProvider(n1.get())[MainViewModel::class.java]
            assertTrue(vm1.notesNav.isNotesSelected.value)
            assertEquals(
                NoteFullModeTarget.Existing("note_alarm_9"),
                vm1.notesNav.fullModeTarget.value,
            )
            vm1.notesNav.exitNotes()
            n1.saveInstanceState(savedNoteBundle)
        } finally {
            n1.pause().stop().destroy()
        }

        val restoredNoteBundle = parcelRoundTrip(savedNoteBundle)
        val n2 =
            Robolectric.buildActivity(MainActivity::class.java, noteIntent)
                .create(restoredNoteBundle)
                .start()
                .postCreate(restoredNoteBundle)
                .resume()
                .visible()
        try {
            val vm2 = ViewModelProvider(n2.get())[MainViewModel::class.java]
            assertFalse(vm2.notesNav.isNotesSelected.value)
            assertNull(vm2.notesNav.fullModeTarget.value)
        } finally {
            n2.pause().stop().destroy()
        }
    }

    @Test
    fun mainViewModelSavedStateHandleRestoresReplyTargetsRouteAndNotesAcrossParcelRoundTrip() {
        seedSavedConnection()
        val app = ApplicationProvider.getApplicationContext<AgentsTermApplication>()
        val handle1 = SavedStateHandle()
        val vm1 = MainViewModel(app.container, handle1)
        try {
            val replyRef =
                MessageReplyRef(
                    messageId = "msg_42",
                    role = MessageRole.USER,
                    preview = "Quoted text",
                )
            vm1.setReplyTarget("tab_1", replyRef)
            vm1.notesNav.openNewNoteEditor()
            vm1.openAppSettings()

            val rawSaved = handle1.savedStateProvider().saveState()
            val parcelRestored = parcelRoundTrip(rawSaved)
            val handle2 = SavedStateHandle.createHandle(parcelRestored, null)
            val vm2 = MainViewModel(app.container, handle2)
            try {
                assertEquals(mapOf("tab_1" to replyRef), vm2.replyTargetsByTab.value)
                assertEquals(AppRoute.Settings(returnTo = AppRoute.Workspace), vm2.route.value)
                assertTrue(vm2.notesNav.isNotesSelected.value)
                assertEquals(NoteFullModeTarget.New, vm2.notesNav.fullModeTarget.value)

                vm2.clearReplyTarget("tab_1")
                val clearedBundle = parcelRoundTrip(handle2.savedStateProvider().saveState())
                val vm3 =
                    MainViewModel(
                        app.container,
                        SavedStateHandle.createHandle(clearedBundle, null),
                    )
                try {
                    assertTrue(vm3.replyTargetsByTab.value.isEmpty())
                } finally {
                    vm3.repo.close()
                    vm3.ptySessions.closeAll()
                    vm3.desktop.close()
                    vm3.chatFeedStore.close()
                }
            } finally {
                vm2.repo.close()
                vm2.ptySessions.closeAll()
                vm2.desktop.close()
                vm2.chatFeedStore.close()
            }
        } finally {
            vm1.repo.close()
            vm1.ptySessions.closeAll()
            vm1.desktop.close()
            vm1.chatFeedStore.close()
        }
    }
}
