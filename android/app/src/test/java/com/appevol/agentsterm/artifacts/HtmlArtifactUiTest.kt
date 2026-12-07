package com.appevol.agentsterm.artifacts

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Robolectric Compose UI tests for HTML Artifact Cards and the Share Sheet. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class HtmlArtifactUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val tab =
        TabRecord(
            id = "tab_1",
            title = "Claude · app",
            agent = AgentKind.Claude,
            cwd = "/home/ned/app",
        )

    @Test
    fun chatWorkspaceDisplaysArtifactCardWithOpenAndShareActions() {
        val opened = mutableListOf<HtmlArtifact>()
        val shared = mutableListOf<HtmlArtifact>()
        val artifact =
            HtmlArtifact(
                id = "art_chart_1",
                tabId = "tab_1",
                messageId = "msg_1",
                title = "Interactive Metrics Dashboard",
                bytes = 4820,
                createdAt = 1_732_800_000_000L,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "msg_1",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    text = "Here is your dashboard.",
                    artifacts = listOf(artifact),
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages = messages,
                    artifacts = listOf(artifact),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onOpenArtifact = { opened += it },
                            onShareArtifact = { shared += it },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("artifact_card_art_chart_1").assertIsDisplayed()
        composeRule
            .onNodeWithTag("artifact_card_title_art_chart_1", useUnmergedTree = true)
            .assertTextContains("Interactive Metrics Dashboard")
        composeRule
            .onNodeWithTag("artifact_card_size_art_chart_1", useUnmergedTree = true)
            .assertTextContains("4.7 KB", substring = true)

        composeRule
            .onNodeWithTag("artifact_open_button_art_chart_1", useUnmergedTree = true)
            .performClick()
        assertEquals(listOf(artifact), opened)

        composeRule
            .onNodeWithTag("artifact_share_button_art_chart_1", useUnmergedTree = true)
            .performClick()
        assertEquals(listOf(artifact), shared)
    }

    @Test
    fun shareSheetShowsGistSetupHintWhenUnavailableAndDoesNotEagerlyLoadHtml() {
        var loadCalls = 0
        val artifact =
            HtmlArtifact(
                id = "art_no_gist",
                tabId = "tab_1",
                title = "Large Report",
                bytes = 12_345,
            )

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactShareSheetContent(
                    artifact = artifact,
                    gistPublishAvailable = false,
                    loadHtml = {
                        loadCalls += 1
                        Result.success("<h1>Report</h1>")
                    },
                    onPublishGist = { Result.failure(IllegalStateException("unused")) },
                    onShowMessage = {},
                )
            }
        }

        composeRule.waitForIdle()
        assertEquals(0, loadCalls)
        composeRule.onNodeWithTag("artifact_share_gist_section").assertIsDisplayed()
        composeRule
            .onNodeWithTag("artifact_share_gist_unavailable_hint")
            .assertIsDisplayed()
            .assertTextContains("gh auth login", substring = true)
        composeRule.onAllNodesWithTag("artifact_share_gist_publish_button").assertCountEquals(0)
        composeRule
            .onNodeWithTag("artifact_share_file_button")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
    }

    @Test
    fun shareSheetPublishesSecretGistAndCopiesShortViewerLink() {
        val artifact =
            HtmlArtifact(
                id = "art_gist",
                tabId = "tab_1",
                title = "Architecture Explorer",
                bytes = 41_580,
            )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val messagesShown = mutableListOf<String>()
        var publishCalls = 0

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactShareSheetContent(
                    artifact = artifact,
                    gistPublishAvailable = true,
                    loadHtml = { Result.success("<h1>Architecture</h1>") },
                    onPublishGist = {
                        publishCalls += 1
                        val updated =
                            artifact.copy(
                                gistId = "0123456789abcdef0123",
                                gistUrl = "https://gist.github.com/user/0123456789abcdef0123",
                            )
                        Result.success(
                            PublishArtifactGistResponse(
                                artifact = updated,
                                gistId = "0123456789abcdef0123",
                                gistUrl = updated.gistUrl,
                                alreadyPublished = false,
                            ),
                        )
                    },
                    onShowMessage = { messagesShown += it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_share_file_button").performScrollTo().assertIsEnabled()

        composeRule
            .onNodeWithTag("artifact_share_gist_publish_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(1, publishCalls)
        val expectedUrl = "${ARTIFACT_VIEWER_BASE_URL}#gist=0123456789abcdef0123"
        composeRule
            .onNodeWithTag("artifact_share_gist_viewer_url")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(expectedUrl)
        composeRule.onNodeWithText("Open Gist on GitHub").performScrollTo().assertIsDisplayed()

        composeRule
            .onNodeWithTag("artifact_share_gist_copy_button")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
        assertEquals(expectedUrl, clip?.getItemAt(0)?.text?.toString())
        assertTrue(messagesShown.isNotEmpty())
    }

    @Test
    fun shareSheetShowsFileErrorOnLoadFailureAndExportsHtmlUnderCacheDir() {
        val html = "<h1>Hi</h1>"
        val artifact =
            HtmlArtifact(
                id = "art_small",
                tabId = "tab_1",
                title = "Quick Demo",
                bytes = html.length.toLong(),
            )
        val context = ApplicationProvider.getApplicationContext<Context>()

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactShareSheetContent(
                    artifact = artifact,
                    gistPublishAvailable = false,
                    loadHtml = { Result.failure(IllegalStateException("Network offline")) },
                    onPublishGist = { Result.failure(IllegalStateException("unused")) },
                    onShowMessage = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_share_file_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("artifact_share_file_error")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("Network offline")

        val exported = exportHtmlArtifactFile(context, artifact, html)
        assertTrue(exported.isFile)
        assertEquals("quick-demo.html", exported.name)
        assertEquals(html, exported.readText(Charsets.UTF_8))
    }

    @Test
    fun viewerDialogLoadsSandboxedWebViewAndInvokesShareAndClose() {
        var closed = false
        var shared = false
        val artifact =
            HtmlArtifact(
                id = "art_view_1",
                tabId = "tab_1",
                title = "Preview Artifact",
                bytes = 256,
            )

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactViewerDialog(
                    artifact = artifact,
                    daemonHost = "100.64.0.2",
                    loadHtml = { Result.success("<!doctype html><h1>Preview</h1>") },
                    onShare = { shared = true },
                    onShowMessage = {},
                    onDismiss = { closed = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_viewer_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("artifact_viewer_title").assertTextContains("Preview Artifact")
        composeRule.onNodeWithTag("artifact_viewer_webview").assertIsDisplayed()

        composeRule.onNodeWithTag("artifact_viewer_share").performClick()
        assertTrue(shared)

        composeRule.onNodeWithTag("artifact_viewer_close").performClick()
        assertTrue(closed)
    }

    @Test
    fun viewerDialogReleasesWebViewCleanlyWhenDismissed() {
        var showDialog by mutableStateOf(true)
        val artifact =
            HtmlArtifact(
                id = "art_release_1",
                tabId = "tab_1",
                title = "Release Lifecycle Artifact",
                bytes = 128,
            )

        composeRule.setContent {
            AgentsTermTheme {
                if (showDialog) {
                    HtmlArtifactViewerDialog(
                        artifact = artifact,
                        daemonHost = "100.64.0.2",
                        loadHtml = { Result.success("<!doctype html><h1>Hello</h1>") },
                        onShare = {},
                        onShowMessage = {},
                        onDismiss = { showDialog = false },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_viewer_webview").assertIsDisplayed()

        // Closing the dialog removes SandboxedArtifactWebView from composition and triggers
        // AndroidView(onRelease = ...) cleanly after detachment.
        composeRule.onNodeWithTag("artifact_viewer_close").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("artifact_viewer_dialog").assertCountEquals(0)
        composeRule.onAllNodesWithTag("artifact_viewer_webview").assertCountEquals(0)
    }
}
