package com.appevol.agentsterm.ui.workspace

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.NoteFullModeTarget
import com.appevol.agentsterm.ui.TestAppContainer
import com.appevol.agentsterm.ui.WorkspaceModal
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class WorkspaceNotesPolishTest {

    @get:Rule val composeRule = createComposeRule()
    @get:Rule val tempFolder = TemporaryFolder()

    private val openStores = mutableListOf<ViewModelStore>()

    @After
    fun tearDown() {
        for (store in openStores) {
            store.clear()
        }
        openStores.clear()
    }

    @Test
    fun readStreamBoundedReturnsExactBytesAndStopsEarlyWhenOversized() {
        val exact = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(exact, readStreamBounded(ByteArrayInputStream(exact), maxBytes = 4))
        assertArrayEquals(
            ByteArray(0),
            readStreamBounded(ByteArrayInputStream(ByteArray(0)), maxBytes = 4),
        )

        var bytesServed = 0
        val oversizedStream =
            object : InputStream() {
                private val totalAvailable = 1_000_000

                override fun read(): Int {
                    if (bytesServed >= totalAvailable) return -1
                    bytesServed += 1
                    return 42
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val count = minOf(len, totalAvailable - bytesServed)
                    if (count <= 0) return -1
                    bytesServed += count
                    return count
                }
            }

        assertNull(readStreamBounded(oversizedStream, maxBytes = 100))
        assertTrue(
            "Expected bounded reader to stop immediately after exceeding cap, read $bytesServed",
            bytesServed <= 101,
        )
    }

    @Test
    fun switchingToUnloadedNoteTargetDoesNotDeletePreviousNote() {
        val config = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "tok-1")
        val container =
            TestAppContainer(
                dispatcher = Dispatchers.Unconfined,
                artifactCacheDir = tempFolder.root,
                initialConfig = config,
            )
        val store = ViewModelStore()
        openStores += store
        val viewModel =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]
        val noteA =
            requireNotNull(
                viewModel.reminders.saveDraftLocal(
                    existingNoteId = null,
                    title = "Note A",
                    body = "Keep me",
                    schedule = null,
                    alert = AlertConfig(),
                ),
            )
        val targetState = mutableStateOf<NoteFullModeTarget?>(NoteFullModeTarget.Existing(noteA.id))
        val activeModalState = mutableStateOf<WorkspaceModal?>(null)
        val chromeState =
            WorkspaceChromeState(
                config = config,
                connectionState = ConnectionState.CONNECTED,
            )

        composeRule.setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            AgentsTermTheme {
                WorkspaceNotesHost(
                    viewModel = viewModel,
                    state = chromeState,
                    notes = listOf(noteA),
                    fullModeTarget = targetState.value,
                    snackbarHostState = snackbarHostState,
                    activeModalState = activeModalState,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("note_full_mode_screen").assertIsDisplayed()

        // Switch directly to a note id not yet loaded in `notes`.
        composeRule.runOnIdle { targetState.value = NoteFullModeTarget.Existing("note_unloaded") }
        composeRule.waitForIdle()

        // Attempting to edit and save (via Back autosave flush) must not overwrite Note A.
        composeRule
            .onNodeWithTag("note_full_title_input")
            .performTextReplacement("Overwrite attempt")
        composeRule.onNodeWithTag("note_full_back_button").performClick()
        composeRule.waitForIdle()

        val remainingNoteA = viewModel.reminders.notes.value.firstOrNull { it.id == noteA.id }
        assertEquals("Note A", remainingNoteA?.title)
        assertEquals("Keep me", remainingNoteA?.body)
    }
}
