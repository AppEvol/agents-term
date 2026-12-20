package com.appevol.agentsterm.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import com.appevol.agentsterm.attachments.VmInlineImageFetchResult
import com.appevol.agentsterm.attachments.VmInlineImageStore
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.testing.RepoTestInput
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.markdown.LocalMarkdownInlineImageLoader
import com.appevol.agentsterm.ui.markdown.MarkdownInlineImageLoader
import com.appevol.agentsterm.ui.markdown.MarkdownInlineImageResult
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Golden screenshot tests for inline VM image rendering inside an agent chat tab and the
 * full-screen zoomable inline image viewer.
 *
 * Re-record on Linux after intentional layout changes and visually inspect every PNG:
 *
 *     gradle :app:testDebugUnitTest --tests '*ChatInlineImagesGoldenTest*' -Pgoldens=record
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChatInlineImagesGoldenTest(private val scene: Scene, private val theme: AppThemeId) {
    enum class Scene(val windowHeightDp: Int, val floating: Boolean = false) {
        AGENT_TAB_INLINE_IMAGES(windowHeightDp = 1280),
        INLINE_IMAGE_VIEWER(windowHeightDp = 760, floating = true);

        override fun toString(): String = name.lowercase()
    }

    @get:Rule val compose = createEmptyComposeRule()

    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun matchesGolden() {
        RuntimeEnvironment.setQualifiers("w${WIDTH_DP}dp-h${scene.windowHeightDp}dp-${DPI}dpi")
        RuntimeEnvironment.setFontScale(1f)
        val golden =
            TestIo.repoFile(
                RepoTestInput.APP_SNAPSHOTS,
                "chat/${scene}__${theme.name.lowercase()}.png",
            )

        val connectBitmap =
            drawGardenTeaMockup(
                width = 360,
                height = 560,
                accent = 0xFF5D7B61.toInt(),
                header = "Garden Tea · Connect",
            )
        val drawerBitmap =
            drawGardenTeaMockup(
                width = 480,
                height = 300,
                accent = 0xFF8C5A6A.toInt(),
                header = "Navigation Drawer",
            )
        val beforeBitmap =
            drawChartCard(width = 360, height = 240, primary = 0xFF4F7CAC.toInt(), label = "BEFORE")
        val afterBitmap =
            drawChartCard(width = 360, height = 240, primary = 0xFF5D8A66.toInt(), label = "AFTER")

        val imagesByPath =
            mapOf(
                "/tmp/garden_tea/01_connect.jpg" to connectBitmap,
                "/tmp/garden_tea/02_drawer.jpg" to drawerBitmap,
                "/tmp/garden_tea/before.png" to beforeBitmap,
                "/tmp/garden_tea/after.png" to afterBitmap,
            )

        val loader =
            object : MarkdownInlineImageLoader {
                override fun cachedPreview(path: String): MarkdownInlineImageResult? =
                    imagesByPath[path]?.let { MarkdownInlineImageResult.Loaded(it.asImageBitmap()) }
                        ?: MarkdownInlineImageResult.NotFound

                override suspend fun loadPreview(path: String): MarkdownInlineImageResult =
                    cachedPreview(path) ?: MarkdownInlineImageResult.NotFound

                override suspend fun loadFull(path: String): MarkdownInlineImageResult =
                    cachedPreview(path) ?: MarkdownInlineImageResult.NotFound
            }

        val viewerPng = encodePng(connectBitmap)
        val viewerStore =
            VmInlineImageStore(cacheDir = null) { _, _, _ ->
                VmInlineImageFetchResult.Ok(viewerPng, "image/png", "\"v1\"")
            }

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentsTermTheme(theme = theme) {
                        when (scene) {
                            Scene.AGENT_TAB_INLINE_IMAGES ->
                                CompositionLocalProvider(
                                    LocalMarkdownInlineImageLoader provides loader,
                                ) {
                                    Box(
                                        Modifier.fillMaxSize()
                                            .background(MaterialTheme.colorScheme.background)
                                            .testTag(ROOT_TAG),
                                    ) {
                                        ChatWorkspace(
                                            tab =
                                                TabRecord(
                                                    id = "tab_tea",
                                                    title = "afternoon tea theme",
                                                    agent = AgentKind.Agy,
                                                    cwd = "/home/ned/projects/agents-term",
                                                ),
                                            messages = sampleConversation(),
                                            isConnected = true,
                                            isLoading = false,
                                            actions = ChatWorkspaceActions(),
                                        )
                                    }
                                }

                            Scene.INLINE_IMAGE_VIEWER ->
                                CompositionLocalProvider(LocalVmInlineImages provides viewerStore) {
                                    VmInlineImageViewerDialog(
                                        tabId = "tab_tea",
                                        target =
                                            OpenInlineImageState(
                                                path = "/tmp/garden_tea/01_connect.jpg",
                                                caption = "Garden Tea Connect concept",
                                            ),
                                        onDismiss = {},
                                    )
                                }
                        }
                    }
                }
            }
            if (scene == Scene.INLINE_IMAGE_VIEWER) {
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose
                        .onAllNodesWithTag("inline_image_viewer_image")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
            }
            compose.waitForIdle()
            if (scene.floating) {
                captureScreenRoboImage(golden)
            } else {
                compose.onNodeWithTag(ROOT_TAG).captureRoboImage(golden)
            }
        }
    }

    private fun sampleConversation(): List<ChatMessage> =
        listOf(
            ChatMessage(
                id = "m_user_1",
                tabId = "tab_tea",
                role = MessageRole.USER,
                text =
                    "Generate the English Garden Afternoon Tea concept mockups so I can preview them here.",
                status = MessageStatus.COMPLETE,
            ),
            ChatMessage(
                id = "m_asst_1",
                tabId = "tab_tea",
                role = MessageRole.ASSISTANT,
                text =
                    """
                    Here are the generated **Garden Tea** concepts:

                    ![English Garden Connect mockup](/tmp/garden_tea/01_connect.jpg)

                    - [02_drawer.jpg](file:///tmp/garden_tea/02_drawer.jpg) — Navigation drawer preview

                    Compare [before.png](/tmp/garden_tea/before.png) and [after.png](/tmp/garden_tea/after.png) side by side.

                    ![Deleted draft](/tmp/garden_tea/deleted.png)
                    """
                        .trimIndent(),
                status = MessageStatus.COMPLETE,
            ),
        )

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun drawGardenTeaMockup(
        width: Int,
        height: Int,
        accent: Int,
        header: String,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader =
                    LinearGradient(
                        0f,
                        0f,
                        0f,
                        height.toFloat(),
                        0xFFFBF7EE.toInt(),
                        0xFFF1E7D6.toInt(),
                        Shader.TileMode.CLAMP,
                    )
            }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.16f, headerPaint)

        val titlePaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFAF6EE.toInt()
                textSize = width * 0.062f
                isFakeBoldText = true
            }
        canvas.drawText(header, width * 0.06f, height * 0.105f, titlePaint)

        val giltPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFC5A35A.toInt()
                strokeWidth = 3f
                style = Paint.Style.STROKE
            }
        canvas.drawLine(0f, height * 0.16f, width.toFloat(), height * 0.16f, giltPaint)

        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val cardRect = RectF(width * 0.08f, height * 0.24f, width * 0.92f, height * 0.68f)
        canvas.drawRoundRect(cardRect, 20f, 20f, cardPaint)
        canvas.drawRoundRect(cardRect, 20f, 20f, giltPaint)

        val rosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD9A7B0.toInt() }
        canvas.drawCircle(width * 0.5f, height * 0.42f, width * 0.14f, rosePaint)
        val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6B8E6E.toInt() }
        canvas.drawCircle(width * 0.36f, height * 0.47f, width * 0.07f, leafPaint)
        canvas.drawCircle(width * 0.64f, height * 0.47f, width * 0.07f, leafPaint)

        val ctaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9E4B5E.toInt() }
        val ctaRect = RectF(width * 0.14f, height * 0.76f, width * 0.86f, height * 0.88f)
        canvas.drawRoundRect(ctaRect, 18f, 18f, ctaPaint)
        return bmp
    }

    private fun drawChartCard(width: Int, height: Int, primary: Int, label: String): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFF1A2029.toInt())
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary }
        val bars = floatArrayOf(0.35f, 0.58f, 0.44f, 0.76f, 0.64f, 0.88f)
        val barW = width / (bars.size * 1.7f)
        bars.forEachIndexed { idx, frac ->
            val left = width * 0.1f + idx * barW * 1.45f
            val top = height * (0.86f - frac * 0.55f)
            canvas.drawRoundRect(RectF(left, top, left + barW, height * 0.86f), 8f, 8f, barPaint)
        }
        val textPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFE6ECF5.toInt()
                textSize = height * 0.12f
                isFakeBoldText = true
            }
        canvas.drawText(label, width * 0.1f, height * 0.19f, textPaint)
        return bmp
    }

    companion object {
        private const val ROOT_TAG = "inline-images-golden-root"
        private const val WIDTH_DP = 412
        private const val DPI = 320

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} on {1}")
        fun parameters(): List<Array<Any>> =
            listOf(
                arrayOf(Scene.AGENT_TAB_INLINE_IMAGES, AppThemeId.MIDNIGHT),
                arrayOf(Scene.AGENT_TAB_INLINE_IMAGES, AppThemeId.DAYLIGHT),
                arrayOf(Scene.INLINE_IMAGE_VIEWER, AppThemeId.MIDNIGHT),
            )
    }
}
