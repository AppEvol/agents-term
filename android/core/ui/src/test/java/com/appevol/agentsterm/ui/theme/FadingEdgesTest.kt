package com.appevol.agentsterm.ui.theme

import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
class FadingEdgesTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun computeFadeLengthPxHandlesZeroRampAndViewportClamping() {
        assertEquals(
            0f,
            computeFadeLengthPx(overflowPx = 0f, maxFadePx = 20f, viewportSpanPx = 200f),
            0.001f,
        )
        assertEquals(
            0f,
            computeFadeLengthPx(overflowPx = -5f, maxFadePx = 20f, viewportSpanPx = 200f),
            0.001f,
        )
        assertEquals(
            0f,
            computeFadeLengthPx(overflowPx = 10f, maxFadePx = 0f, viewportSpanPx = 200f),
            0.001f,
        )
        assertEquals(
            0f,
            computeFadeLengthPx(overflowPx = 10f, maxFadePx = 20f, viewportSpanPx = 0f),
            0.001f,
        )
        // Smooth ramp at 2x overflow before saturating at maxFadePx.
        assertEquals(
            6f,
            computeFadeLengthPx(overflowPx = 3f, maxFadePx = 20f, viewportSpanPx = 200f),
            0.001f,
        )
        assertEquals(
            20f,
            computeFadeLengthPx(overflowPx = 10f, maxFadePx = 20f, viewportSpanPx = 200f),
            0.001f,
        )
        assertEquals(
            20f,
            computeFadeLengthPx(overflowPx = 80f, maxFadePx = 20f, viewportSpanPx = 200f),
            0.001f,
        )
        // Never exceeds half the viewport so opposing fades cannot overlap.
        assertEquals(
            15f,
            computeFadeLengthPx(overflowPx = 80f, maxFadePx = 40f, viewportSpanPx = 30f),
            0.001f,
        )
    }

    @Test
    fun unmeasuredScrollStateReportsZeroEndOverflow() {
        val state = ScrollState(initial = 0)
        assertEquals(0f, scrollStateStartOverflowPx(state), 0.001f)
        assertEquals(0f, scrollStateEndOverflowPx(state), 0.001f)
    }

    @Test
    fun verticalScrollFadingEdgesBlendContentIntoBackdropOnlyOnClippedSides() {
        lateinit var scrollState: ScrollState
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            scrollState = rememberScrollState()
            scope = rememberCoroutineScope()
            Box(
                modifier =
                    Modifier.size(width = 100.dp, height = 100.dp)
                        .background(Color.Blue)
                        .testTag("viewport"),
            ) {
                Column(
                    modifier =
                        Modifier.fillMaxSize()
                            .verticalFadingEdges(scrollState, fadeLength = 20.dp)
                            .verticalScroll(scrollState),
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(300.dp).background(Color.Red))
                }
            }
        }

        // At top: top edge is unclipped (pure red), center is pure red, bottom edge dissolves
        // toward blue.
        composeRule.waitForIdle()
        var pixels = composeRule.onNodeWithTag("viewport").captureToImage().toPixelMap()
        assertRedDominant(pixels[50, 1], "top unclipped at scroll=0")
        assertRedDominant(pixels[50, 50], "center at scroll=0")
        assertBlueDominant(pixels[50, 98], "bottom clipped at scroll=0")

        // Mid-scroll: both top and bottom edges dissolve toward blue while center stays pure red.
        composeRule.runOnIdle { scope.launch { scrollState.scrollTo(100) } }
        composeRule.waitForIdle()
        pixels = composeRule.onNodeWithTag("viewport").captureToImage().toPixelMap()
        assertBlueDominant(pixels[50, 1], "top clipped at mid-scroll")
        assertRedDominant(pixels[50, 50], "center at mid-scroll")
        assertBlueDominant(pixels[50, 98], "bottom clipped at mid-scroll")

        // At bottom: top edge dissolves toward blue, bottom edge is unclipped (pure red).
        composeRule.runOnIdle { scope.launch { scrollState.scrollTo(scrollState.maxValue) } }
        composeRule.waitForIdle()
        pixels = composeRule.onNodeWithTag("viewport").captureToImage().toPixelMap()
        assertBlueDominant(pixels[50, 1], "top clipped at bottom")
        assertRedDominant(pixels[50, 50], "center at bottom")
        assertRedDominant(pixels[50, 98], "bottom unclipped at bottom")
    }

    @Test
    fun nonOverflowingScrollLeavesBothEdgesCrisp() {
        composeRule.setContent {
            val scrollState = rememberScrollState()
            Box(
                modifier =
                    Modifier.size(width = 100.dp, height = 100.dp)
                        .background(Color.Blue)
                        .testTag("viewport"),
            ) {
                Column(
                    modifier =
                        Modifier.fillMaxSize()
                            .verticalFadingEdges(scrollState, fadeLength = 20.dp)
                            .verticalScroll(scrollState),
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(100.dp).background(Color.Red))
                }
            }
        }

        composeRule.waitForIdle()
        val pixels = composeRule.onNodeWithTag("viewport").captureToImage().toPixelMap()
        assertRedDominant(pixels[50, 1], "top unclipped when content fits")
        assertRedDominant(pixels[50, 98], "bottom unclipped when content fits")
    }

    @Test
    fun horizontalScrollFadingEdgesRespectRtlDirection() {
        composeRule.setContent {
            val scrollState = rememberScrollState()
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(
                    modifier =
                        Modifier.size(width = 100.dp, height = 40.dp)
                            .background(Color.Blue)
                            .testTag("rtl_viewport"),
                ) {
                    Row(
                        modifier =
                            Modifier.fillMaxSize()
                                .horizontalFadingEdges(scrollState, fadeLength = 20.dp)
                                .horizontalScroll(scrollState),
                    ) {
                        Box(modifier = Modifier.width(300.dp).height(40.dp).background(Color.Red))
                    }
                }
            }
        }

        // In RTL at scroll=0, leading edge (right) is unclipped and trailing edge (left) overflows.
        composeRule.waitForIdle()
        val pixels = composeRule.onNodeWithTag("rtl_viewport").captureToImage().toPixelMap()
        assertBlueDominant(pixels[1, 20], "left (trailing in RTL) clipped at scroll=0")
        assertRedDominant(pixels[50, 20], "center in RTL")
        assertRedDominant(pixels[98, 20], "right (leading in RTL) unclipped at scroll=0")
    }

    @Test
    fun lazyColumnFadingEdgesRespectContentPaddingAndScrollPosition() {
        lateinit var listState: LazyListState
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            listState = rememberLazyListState()
            scope = rememberCoroutineScope()
            Box(
                modifier =
                    Modifier.size(width = 100.dp, height = 100.dp)
                        .background(Color.Blue)
                        .testTag("lazy_viewport"),
            ) {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(top = 16.dp, bottom = 16.dp),
                    modifier =
                        Modifier.fillMaxSize().verticalFadingEdges(listState, fadeLength = 20.dp),
                ) {
                    items(6) {
                        Box(modifier = Modifier.fillMaxWidth().height(40.dp).background(Color.Red))
                    }
                }
            }
        }

        // At scroll=0: item 0 starts inside top padding, so top overflow is 0 and bottom overflows.
        composeRule.waitForIdle()
        assertEquals(0f, lazyListStartOverflowPx(listState, 20f), 0.001f)
        assertTrue(lazyListEndOverflowPx(listState, 20f) > 0f)

        // Scrolling 8px stays inside the 16dp top padding; item 0 is still not clipped.
        composeRule.runOnIdle { scope.launch { listState.scrollToItem(0, scrollOffset = 8) } }
        composeRule.waitForIdle()
        assertEquals(0f, lazyListStartOverflowPx(listState, 20f), 0.001f)

        // Scrolling 24px clips item 0 by 8px past the top viewport edge.
        composeRule.runOnIdle { scope.launch { listState.scrollToItem(0, scrollOffset = 24) } }
        composeRule.waitForIdle()
        assertEquals(8f, lazyListStartOverflowPx(listState, 20f), 1f)
        var pixels = composeRule.onNodeWithTag("lazy_viewport").captureToImage().toPixelMap()
        assertBlueDominant(pixels[50, 1], "top fades once scrolled past top contentPadding")
        assertBlueDominant(pixels[50, 98], "bottom fades while more items remain below")

        // Scrolled all the way to the bottom: end overflow is 0 and start overflows.
        composeRule.runOnIdle { scope.launch { listState.scrollToItem(5, scrollOffset = 40) } }
        composeRule.waitForIdle()
        assertTrue(lazyListStartOverflowPx(listState, 20f) > 0f)
        assertEquals(0f, lazyListEndOverflowPx(listState, 20f), 0.001f)
        pixels = composeRule.onNodeWithTag("lazy_viewport").captureToImage().toPixelMap()
        assertBlueDominant(pixels[50, 1], "top fades at bottom of LazyColumn")
    }

    @Test
    fun multilineBasicTextFieldReportsScrollOverflowForFadingEdges() {
        lateinit var textScrollState: ScrollState
        lateinit var scope: CoroutineScope
        val longDraft = (1..12).joinToString("\n") { "Line $it of a long composer message" }
        composeRule.setContent {
            val draft = rememberTextFieldState(initialText = longDraft)
            textScrollState = rememberScrollState()
            scope = rememberCoroutineScope()
            Box(modifier = Modifier.width(200.dp).background(Color.White).testTag("field_host")) {
                BasicTextField(
                    state = draft,
                    scrollState = textScrollState,
                    textStyle =
                        TextStyle(color = Color.Black, fontSize = 16.sp, lineHeight = 20.sp),
                    lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
                    decorator = { inner ->
                        Box(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .verticalFadingEdges(textScrollState, CompactFadeLength),
                        ) {
                            inner()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("multiline_field"),
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(
            "Expected multi-line BasicTextField to overflow vertically",
            textScrollState.maxValue > 0,
        )
        assertEquals(0f, scrollStateStartOverflowPx(textScrollState), 0.001f)
        assertTrue(scrollStateEndOverflowPx(textScrollState) > 0f)

        composeRule.runOnIdle {
            scope.launch { textScrollState.scrollTo(textScrollState.maxValue) }
        }
        composeRule.waitForIdle()
        assertTrue(scrollStateStartOverflowPx(textScrollState) > 0f)
        assertEquals(0f, scrollStateEndOverflowPx(textScrollState), 0.001f)
    }

    private fun assertRedDominant(color: Color, label: String) {
        assertTrue(
            "Expected red-dominant pixel for $label, got $color",
            color.red > 0.85f && color.blue < 0.15f,
        )
    }

    private fun assertBlueDominant(color: Color, label: String) {
        assertTrue(
            "Expected blue-dominant faded pixel for $label, got $color",
            color.blue > 0.7f && color.red < 0.3f,
        )
    }
}
