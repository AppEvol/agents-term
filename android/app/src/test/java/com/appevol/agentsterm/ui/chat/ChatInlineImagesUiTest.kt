package com.appevol.agentsterm.ui.chat

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.attachments.VmInlineImageFetchResult
import com.appevol.agentsterm.attachments.VmInlineImageStore
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h1000dp-420dpi")
class ChatInlineImagesUiTest {
    @get:Rule val compose = createComposeRule()

    private fun solidPng(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun sampleTab() =
        TabRecord(
            id = "tab_inline",
            title = "afternoon tea theme",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
        )

    @Test
    fun rendersMarkdownImagesAndVmImageLinksInlineAndOpensFullScreenViewer() {
        val pngA = solidPng(240, 420, Color.rgb(122, 152, 126))
        val pngB = solidPng(320, 200, Color.rgb(198, 134, 146))
        val store =
            VmInlineImageStore(cacheDir = null) { _, path, _ ->
                when (path) {
                    "/tmp/concepts/connect.png" ->
                        VmInlineImageFetchResult.Ok(pngA, "image/png", "\"a\"")
                    "/tmp/concepts/drawer.jpg" ->
                        VmInlineImageFetchResult.Ok(pngB, "image/jpeg", "\"b\"")
                    else -> VmInlineImageFetchResult.NotFound
                }
            }

        val markdown =
            """
            Generated two theme mockups:

            ![Connect concept](/tmp/concepts/connect.png)

            - [drawer.jpg](file:///tmp/concepts/drawer.jpg) — Navigation drawer
            - [missing_ref.png](file:///tmp/concepts/missing_ref.png) — Hypothetical path
            """
                .trimIndent()

        val msg =
            ChatMessage(
                id = "m_assistant",
                tabId = "tab_inline",
                role = MessageRole.ASSISTANT,
                text = markdown,
                status = MessageStatus.COMPLETE,
            )

        compose.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalVmInlineImages provides store) {
                    ChatWorkspace(
                        tab = sampleTab(),
                        messages = listOf(msg),
                        isConnected = true,
                        isLoading = false,
                        actions = ChatWorkspaceActions(),
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("markdown_inline_image").fetchSemanticsNodes().size == 2
        }

        // Both the standalone ![alt](...) and the valid bullet file link render inline; the
        // missing VM file link collapses quietly while keeping its link text intact.
        compose.onAllNodesWithTag("markdown_inline_image").assertCountEquals(2)
        compose.onNodeWithText("Connect concept").assertIsDisplayed()
        compose.onNodeWithText("missing_ref.png — Hypothetical path").assertIsDisplayed()
        compose.onAllNodesWithTag("markdown_inline_image_missing").assertCountEquals(0)

        // Tapping an inline image card opens the full-screen zoom viewer with Copy path & Close.
        compose.onAllNodesWithTag("markdown_inline_image")[0].performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose
                .onAllNodesWithTag("inline_image_viewer_image")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.onNodeWithTag("inline_image_viewer").assertIsDisplayed()
        compose.onNodeWithTag("inline_image_viewer_copy_path").assertIsDisplayed()
        compose.onNodeWithTag("inline_image_viewer_share").assertIsDisplayed()

        // Closing the viewer dismisses it cleanly.
        compose.onNodeWithTag("inline_image_viewer_close").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag("inline_image_viewer").assertCountEquals(0)
    }

    @Test
    fun transientErrorShowsRetryChipAndRecoversOnTap() {
        val shouldFail = AtomicBoolean(true)
        val png = solidPng(200, 140, Color.rgb(68, 128, 180))
        val store =
            VmInlineImageStore(cacheDir = null) { _, _, _ ->
                if (shouldFail.get()) {
                    VmInlineImageFetchResult.Error("connection reset")
                } else {
                    VmInlineImageFetchResult.Ok(png, "image/png", "\"ok\"")
                }
            }

        val msg =
            ChatMessage(
                id = "m_retry",
                tabId = "tab_inline",
                role = MessageRole.ASSISTANT,
                text = "![Retry mockup](/tmp/retry.png)",
                status = MessageStatus.COMPLETE,
            )

        compose.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalVmInlineImages provides store) {
                    ChatWorkspace(
                        tab = sampleTab(),
                        messages = listOf(msg),
                        isConnected = true,
                        isLoading = false,
                        actions = ChatWorkspaceActions(),
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose
                .onAllNodesWithTag("markdown_inline_image_error")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.onNodeWithTag("markdown_inline_image_error").assertIsDisplayed()

        shouldFail.set(false)
        compose.onNodeWithTag("markdown_inline_image_error").performClick()

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("markdown_inline_image").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("markdown_inline_image").assertIsDisplayed()
    }
}
