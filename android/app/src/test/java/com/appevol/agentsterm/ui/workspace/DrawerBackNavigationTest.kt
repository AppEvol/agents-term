package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class DrawerBackNavigationTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val sampleState =
        WorkspaceChromeState(
            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
            connectionState = ConnectionState.CONNECTED,
            tabs =
                listOf(
                    TabRecord(
                        id = "tab_1",
                        title = "Antigravity · agents-term",
                        agent = AgentKind.Agy,
                        cwd = "/home/ned/projects/agents-term",
                        status = TabStatus.IDLE,
                    ),
                ),
            selectedTabId = "tab_1",
        )

    @Test
    fun backPressClosesOpenDrawerInsteadOfExitingApp() {
        var outerBackPresses by mutableIntStateOf(0)
        lateinit var capturedDrawerState: DrawerState

        composeRule.setContent {
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            capturedDrawerState = drawerState
            val scope = rememberCoroutineScope()

            AgentsTermTheme {
                BackHandler { outerBackPresses++ }
                WorkspaceNavigationShell(
                    isExpanded = false,
                    drawerState = drawerState,
                    state = sampleState,
                    debugSharingEnabled = false,
                ) {
                    Button(
                        onClick = { scope.launch { drawerState.open() } },
                        modifier = Modifier.testTag("open_drawer_button"),
                    ) {
                        Text("Open drawer")
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // When the drawer is closed, Back passes through to the activity/outer handler.
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(1, outerBackPresses)

        // Open the drawer, then press Back: drawer closes and outer handler is not invoked.
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        composeRule.waitForIdle()
        assertTrue("Drawer should be open after tapping open button", capturedDrawerState.isOpen)

        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertFalse("Drawer should close on Back press", capturedDrawerState.isOpen)
        assertTrue("Drawer should settle in closed state", capturedDrawerState.isClosed)
        assertEquals("Back press while drawer was open must not exit the app", 1, outerBackPresses)

        // Pressing Back again now that the drawer is closed passes through normally.
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(2, outerBackPresses)
    }

    @Test
    fun backPressPassesThroughInExpandedLayout() {
        var isExpanded by mutableStateOf(false)
        var outerBackPresses by mutableIntStateOf(0)
        lateinit var capturedDrawerState: DrawerState

        composeRule.setContent {
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            capturedDrawerState = drawerState
            val scope = rememberCoroutineScope()

            AgentsTermTheme {
                BackHandler { outerBackPresses++ }
                WorkspaceNavigationShell(
                    isExpanded = isExpanded,
                    drawerState = drawerState,
                    state = sampleState,
                    debugSharingEnabled = false,
                ) {
                    Button(
                        onClick = { scope.launch { drawerState.open() } },
                        modifier = Modifier.testTag("open_drawer_button"),
                    ) {
                        Text("Open drawer")
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Open drawer in compact layout, then switch to expanded layout (e.g. rotation/unfold).
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        composeRule.waitForIdle()
        assertTrue(capturedDrawerState.isOpen)

        isExpanded = true
        composeRule.waitForIdle()

        // BackHandler must no longer intercept Back once the modal drawer is replaced by the rail.
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(1, outerBackPresses)
    }

    @Test
    fun openingDrawerClearsFocusAndHidesSoftKeyboard() {
        var hideCalls = 0
        val fakeKeyboardController =
            object : SoftwareKeyboardController {
                override fun show() = Unit

                override fun hide() {
                    hideCalls++
                }
            }
        var text by mutableStateOf("draft")
        lateinit var capturedDrawerState: DrawerState

        composeRule.setContent {
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            capturedDrawerState = drawerState
            val scope = rememberCoroutineScope()

            CompositionLocalProvider(
                LocalSoftwareKeyboardController provides fakeKeyboardController,
            ) {
                AgentsTermTheme {
                    WorkspaceNavigationShell(
                        isExpanded = false,
                        drawerState = drawerState,
                        state = sampleState,
                        debugSharingEnabled = false,
                    ) {
                        Column {
                            Button(
                                onClick = { scope.launch { drawerState.open() } },
                                modifier = Modifier.testTag("open_drawer_button"),
                            ) {
                                Text("Open drawer")
                            }
                            BasicTextField(
                                value = text,
                                onValueChange = { text = it },
                                modifier = Modifier.testTag("drawer_test_input"),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val input = composeRule.onNodeWithTag("drawer_test_input")
        input.performClick()
        composeRule.waitForIdle()
        input.assertIsFocused()

        composeRule.onNodeWithTag("open_drawer_button").performClick()
        composeRule.waitForIdle()

        assertTrue("Drawer should be open", capturedDrawerState.isOpen)
        input.assertDoesNotExist()
        composeRule.onNodeWithTag("drawer_test_input", useUnmergedTree = true).assertIsNotFocused()
        assertTrue("Opening drawer must hide the soft keyboard", hideCalls >= 1)
    }

    @Test
    fun compactDrawerNewTabWaitsForDrawerToCloseBeforeInvokingOnNewTab() {
        var isExpanded by mutableStateOf(false)
        var newTabClicks = 0
        var drawerClosedWhenNewTabInvoked: Boolean? = null
        lateinit var capturedDrawerState: DrawerState

        composeRule.setContent {
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            capturedDrawerState = drawerState
            val scope = rememberCoroutineScope()

            AgentsTermTheme {
                WorkspaceNavigationShell(
                    isExpanded = isExpanded,
                    drawerState = drawerState,
                    state = sampleState,
                    debugSharingEnabled = false,
                    actions =
                        WorkspaceActions(
                            onNewTab = {
                                newTabClicks += 1
                                drawerClosedWhenNewTabInvoked = drawerState.isClosed
                            },
                        ),
                ) {
                    Button(
                        onClick = { scope.launch { drawerState.open() } },
                        modifier = Modifier.testTag("open_drawer_button"),
                    ) {
                        Text("Open drawer")
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("open_drawer_button").performClick()
        composeRule.waitForIdle()
        assertTrue(capturedDrawerState.isOpen)

        composeRule.onNodeWithTag("drawer_new_tab_button").performClick()
        composeRule.waitForIdle()

        assertEquals(1, newTabClicks)
        assertEquals(
            "Compact drawer must finish closing before opening NewTabSheet",
            true,
            drawerClosedWhenNewTabInvoked,
        )
        assertTrue(capturedDrawerState.isClosed)

        // Expanded persistent sidebar invokes onNewTab directly.
        isExpanded = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_new_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals(2, newTabClicks)
    }
}
