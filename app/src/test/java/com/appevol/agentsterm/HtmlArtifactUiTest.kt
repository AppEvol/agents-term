package com.appevol.agentsterm

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.ARTIFACT_VIEWER_BASE_URL
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.HtmlArtifactCodec
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.exportHtmlArtifactFile
import com.appevol.agentsterm.ui.HtmlArtifactShareSheetContent
import com.appevol.agentsterm.ui.HtmlArtifactViewerDialog
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.util.Random
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Robolectric Compose UI tests for HTML Artifact Cards and the Zero-Setup Share Sheet. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class HtmlArtifactUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val tab =
        TabRecord(id = "tab_1", title = "Claude · app", agent = "claude", cwd = "/home/ned/app")

    private fun randomIncompressibleHtml(seed: Long, bodyChars: Int): String {
        val rng = Random(seed)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return buildString(bodyChars + 40) {
            append("<!doctype html><body><pre>")
            repeat(bodyChars) { append(alphabet[rng.nextInt(alphabet.length)]) }
            append("</pre></body>")
        }
    }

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
                    role = "assistant",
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
    fun shareSheetShowsLongUrlWarningAndHidesGistWhenUnavailable() {
        val bigBody = randomIncompressibleHtml(seed = 7L, bodyChars = 6_000)
        val artifact =
            HtmlArtifact(
                id = "art_long",
                tabId = "tab_1",
                title = "Large Report",
                bytes = bigBody.length.toLong(),
            )

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactShareSheetContent(
                    artifact = artifact,
                    gistPublishAvailable = false,
                    loadHtml = { Result.success(bigBody) },
                    onPublishGist = { Result.failure(IllegalStateException("unused")) },
                    onShowMessage = {},
                    encodeDispatcher = Dispatchers.Unconfined,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_share_link_long_warning").assertIsDisplayed()
        composeRule.onNodeWithTag("artifact_share_copy_link_button").assertIsEnabled()
        composeRule
            .onNodeWithTag("artifact_share_file_button")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onAllNodesWithTag("artifact_share_gist_section").assertCountEquals(0)
    }

    @Test
    fun shareSheetDisablesUrlCopyAbove32KbLimitAndAllowsSecretGistPublish() {
        val hugeBody = randomIncompressibleHtml(seed = 99L, bodyChars = 48_000)
        val artifact =
            HtmlArtifact(
                id = "art_huge",
                tabId = "tab_1",
                title = "Massive Canvas",
                bytes = hugeBody.length.toLong(),
            )
        val messagesShown = mutableListOf<String>()
        var publishCalls = 0

        composeRule.setContent {
            AgentsTermTheme {
                HtmlArtifactShareSheetContent(
                    artifact = artifact,
                    gistPublishAvailable = true,
                    loadHtml = { Result.success(hugeBody) },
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
                    encodeDispatcher = Dispatchers.Unconfined,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("artifact_share_link_too_large_warning").assertIsDisplayed()
        composeRule.onNodeWithTag("artifact_share_copy_link_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("artifact_share_send_link_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("artifact_share_file_button").performScrollTo().assertIsEnabled()

        // Publish Secret Gist transitions to showing the short #gist=<id> viewer link.
        composeRule
            .onNodeWithTag("artifact_share_gist_publish_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(1, publishCalls)
        composeRule
            .onNodeWithTag("artifact_share_gist_viewer_url")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("${ARTIFACT_VIEWER_BASE_URL}#gist=0123456789abcdef0123")
        composeRule.onNodeWithText("Open Gist on GitHub").performScrollTo().assertIsDisplayed()
        assertTrue(messagesShown.isNotEmpty())
    }

    @Test
    fun copyLinkWritesEncodedViewerUrlAndFileExportWritesHtmlUnderCacheDir() {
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
                    loadHtml = { Result.success(html) },
                    onPublishGist = { Result.failure(IllegalStateException("unused")) },
                    onShowMessage = {},
                    encodeDispatcher = Dispatchers.Unconfined,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("artifact_share_link_long_warning").assertCountEquals(0)
        composeRule.onNodeWithTag("artifact_share_copy_link_button").performClick()
        composeRule.waitForIdle()

        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
        assertEquals(
            HtmlArtifactCodec.encodeUrlHashLink(html).url,
            clip?.getItemAt(0)?.text?.toString(),
        )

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
}
