package com.appevol.agentsterm.ui.chat

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h2000dp-420dpi")
class ChatMessageTimestampsUiTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val originalTimeZone: TimeZone = TimeZone.getDefault()
    private val originalLocale: Locale = Locale.getDefault()

    // 2026-01-15T10:04:00Z -> 2:04 AM in America/Los_Angeles (PST), 02:04 in 24h
    private val userSentMs = 1_768_471_440_000L

    // 2026-01-15T10:15:00Z -> 2:15 AM in America/Los_Angeles (PST), 02:15 in 24h
    private val assistantDoneMs = 1_768_472_100_000L

    // 2026-01-15T10:20:00Z -> 2:20 AM in America/Los_Angeles (PST)
    private val imageOnlySentMs = 1_768_472_400_000L

    // 2026-01-15T10:25:00Z -> 2:25 AM in America/Los_Angeles (PST)
    private val pendingSentMs = 1_768_472_700_000L

    private val agentTab =
        TabRecord(
            id = "tab_agent",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    private val shellTab =
        TabRecord(
            id = "tab_shell",
            title = "Shell · agents-term",
            agent = AgentKind.Shell,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @After
    fun restoreTimeDefaults() {
        TimeZone.setDefault(originalTimeZone)
        Locale.setDefault(originalLocale)
    }

    @Test
    fun displaysLocalCompletionTimeAcrossUserAssistantImagePendingAndErrorMessages() {
        val la12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "u_text",
                    tabId = agentTab.id,
                    role = MessageRole.USER,
                    text = "Check auto update schedule",
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs,
                    updatedAt = userSentMs,
                ),
                ChatMessage(
                    id = "a_complete",
                    tabId = agentTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Tailscale handles updates dynamically.",
                    status = MessageStatus.COMPLETE,
                    usage = UsageStats(inputTokens = 120, outputTokens = 45, durationMs = 11_000),
                    createdAt = userSentMs + 1L,
                    updatedAt = assistantDoneMs,
                ),
                ChatMessage(
                    id = "u_image_only",
                    tabId = agentTab.id,
                    role = MessageRole.USER,
                    text = "",
                    attachments =
                        listOf(
                            MessageAttachment(
                                id = "att_1",
                                name = "screen.png",
                                mimeType = "image/png",
                                bytes = 1024,
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                    createdAt = imageOnlySentMs,
                    updatedAt = imageOnlySentMs,
                ),
                ChatMessage(
                    id = "a_error_only",
                    tabId = agentTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.ERROR,
                    error = "Request timed out",
                    model = "sonnet",
                    createdAt = imageOnlySentMs + 1L,
                    updatedAt = imageOnlySentMs + 60_000L,
                ),
                ChatMessage(
                    id = "a_tool_only",
                    tabId = agentTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    toolCalls =
                        listOf(
                            ToolCallItem(
                                id = "tc_1",
                                name = "Bash",
                                inputSummary = "git status",
                                status = ToolCallStatus.DONE,
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                    createdAt = imageOnlySentMs + 120_000L,
                    updatedAt = imageOnlySentMs + 180_000L,
                ),
            )
        val pending =
            listOf(
                PendingOutgoingMessage(
                    clientMutationId = "mut_1",
                    tabId = agentTab.id,
                    text = "Still sending",
                    createdAt = pendingSentMs,
                    target = OutgoingTarget.MESSAGE,
                    deliveryState = OutgoingDeliveryState.SENDING,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMessageTimeFormatter provides la12h) {
                    ChatWorkspace(
                        tab = agentTab,
                        messages = messages,
                        pendingOutgoing = pending,
                        throughput = mapOf("sonnet" to "48 tok/s"),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_u_text")
            .assertIsDisplayed()
            .assertTextEquals("2:04 AM")
        // Assistant shows completion time (updatedAt = 2:15 AM), not prompt start time (2:04 AM).
        composeRule
            .onNodeWithTag("message_timestamp_a_complete")
            .assertIsDisplayed()
            .assertTextEquals("2:15 AM")
        // Image-only user message has no text bubble but still displays its time in the footer.
        composeRule
            .onNodeWithTag("message_timestamp_u_image_only")
            .assertIsDisplayed()
            .assertTextEquals("2:20 AM")
        // Error-only and tool-only completed assistant messages still display completion time
        // and must not spuriously display throughput rate when there is no text or usage.
        composeRule
            .onNodeWithTag("message_timestamp_a_error_only")
            .assertIsDisplayed()
            .assertTextEquals("2:21 AM")
        assertTrue(composeRule.onAllNodesWithTag("48 tok/s").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("48 tok/s", substring = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("message_timestamp_a_tool_only")
            .assertIsDisplayed()
            .assertTextEquals("2:23 AM")
        // Optimistic pending user message shows its local send time right away.
        composeRule
            .onNodeWithTag("message_timestamp_pending:mut_1")
            .assertIsDisplayed()
            .assertTextEquals("2:25 AM")
    }

    @Test
    fun hidesAssistantTimestampWhileStreamingThenShowsCompletionTimeWhenFinished() {
        val la12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        var assistantMsg by
            mutableStateOf(
                ChatMessage(
                    id = "a_stream",
                    tabId = agentTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Working on it...",
                    status = MessageStatus.STREAMING,
                    createdAt = userSentMs,
                    updatedAt = userSentMs,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMessageTimeFormatter provides la12h) {
                    ChatWorkspace(
                        tab = agentTab.copy(status = TabStatus.WORKING),
                        messages = listOf(assistantMsg),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        assertTrue(
            composeRule
                .onAllNodesWithTag("message_timestamp_a_stream")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.runOnIdle {
            assistantMsg =
                assistantMsg.copy(
                    text = "Done!",
                    status = MessageStatus.COMPLETE,
                    updatedAt = assistantDoneMs,
                )
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_a_stream")
            .assertIsDisplayed()
            .assertTextEquals("2:15 AM")
    }

    @Test
    fun shellTabMessagesDisplayLocalTimeBesideExitCode() {
        val utc24h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("UTC"),
                locale = Locale.US,
                is24Hour = true,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "sh_cmd",
                    tabId = shellTab.id,
                    role = MessageRole.USER,
                    text = "mkdir build-out",
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs,
                    updatedAt = userSentMs,
                ),
                ChatMessage(
                    id = "sh_out",
                    tabId = shellTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    exitCode = 0,
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs + 1L,
                    updatedAt = assistantDoneMs,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMessageTimeFormatter provides utc24h) {
                    ChatWorkspace(
                        tab = shellTab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_sh_cmd")
            .assertIsDisplayed()
            .assertTextEquals("10:04")
        composeRule.onNodeWithTag("shell_exit_code_sh_out").assertIsDisplayed()
        composeRule
            .onNodeWithTag("message_timestamp_sh_out")
            .assertIsDisplayed()
            .assertTextEquals("10:15")
    }

    @Test
    fun copyingMessageExcludesDisplayedTimestamp() {
        val la12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "u_copy",
                    tabId = agentTab.id,
                    role = MessageRole.USER,
                    text = "git status",
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs,
                    updatedAt = userSentMs,
                ),
                ChatMessage(
                    id = "a_copy",
                    tabId = agentTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Working tree clean.",
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs + 1L,
                    updatedAt = assistantDoneMs,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMessageTimeFormatter provides la12h) {
                    ChatWorkspace(
                        tab = agentTab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val clipboard =
            composeRule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        composeRule.onNodeWithContentDescription("Copy command").performClick()
        composeRule.waitForIdle()
        assertEquals("git status", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        composeRule.onNodeWithContentDescription("Copy response").performClick()
        composeRule.waitForIdle()
        assertEquals("Working tree clean.", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun respondsLiveToPhoneTimeZoneAnd24HourClockSettingChanges() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        Locale.setDefault(Locale.US)
        Settings.System.putString(
            composeRule.activity.contentResolver,
            Settings.System.TIME_12_24,
            "12",
        )

        val messages =
            listOf(
                ChatMessage(
                    id = "u_live",
                    tabId = agentTab.id,
                    role = MessageRole.USER,
                    text = "Live timezone check",
                    status = MessageStatus.COMPLETE,
                    createdAt = userSentMs,
                    updatedAt = userSentMs,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = agentTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_u_live")
            .assertIsDisplayed()
            .assertTextEquals("2:04 AM")

        // Switch phone timezone to Asia/Tokyo (UTC+9 -> 7:04 PM) and broadcast TIMEZONE_CHANGED.
        composeRule.runOnIdle {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            composeRule.activity.sendBroadcast(
                Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra("time-zone", "Asia/Tokyo"),
            )
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_u_live")
            .assertIsDisplayed()
            .assertTextEquals("7:04 PM")

        // Switch phone clock preference to 24-hour format and broadcast TIME_CHANGED.
        composeRule.runOnIdle {
            Settings.System.putString(
                composeRule.activity.contentResolver,
                Settings.System.TIME_12_24,
                "24",
            )
            composeRule.activity.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
        }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("message_timestamp_u_live")
            .assertIsDisplayed()
            .assertTextEquals("19:04")
    }
}
