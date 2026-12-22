package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlin.math.ceil

private val MATH_DISPLAY_FONT_SIZE = 15.5.sp
private val MATH_CANVAS_SAFETY_PAD_DP = 2.dp

/**
 * Renders a structured display [MdBlock.MathBlock] on a single pre-measured Compose [Canvas] with
 * horizontal scrolling and per-tab [MathLayoutCache] reuse.
 */
@Composable
internal fun MarkdownMathBlock(
    block: MdBlock.MathBlock,
    style: MarkdownStyle,
    leafKey: String = "",
) {
    val density = LocalDensity.current
    val baseFontSizePx = with(density) { MATH_DISPLAY_FONT_SIZE.toPx() }
    val safetyPadPx = with(density) { MATH_CANVAS_SAFETY_PAD_DP.toPx() }
    val cache = LocalMarkdownRenderCache.current?.mathLayoutCache

    val layoutBox =
        remember(block, baseFontSizePx, cache) {
            cache?.getOrMeasure(block, baseFontSizePx)
                ?: MathLayoutEngine(baseFontSizePx).layout(block.node)
        }
    val drawPaints = remember { MathDrawPaints() }
    val colorArgb = style.textColor.toArgb()

    val widthDp = with(density) { ceil(layoutBox.width + safetyPadPx * 2f).toDp() }
    val heightDp = with(density) { ceil(layoutBox.height + safetyPadPx * 2f).toDp() }

    val searchHighlight = LocalMarkdownSearchHighlight.current
    val isActiveSearchMatch =
        searchHighlight != null && searchHighlight.activeMatchIndexFor(leafKey) >= 0
    val hasAnySearchMatch =
        searchHighlight != null &&
            remember(block.text, searchHighlight.matcher) {
                searchHighlight.matcher.findAll(block.text, maxMatches = 1).isNotEmpty()
            }
    val containerColor =
        when {
            isActiveSearchMatch -> searchHighlight.activeMatchBackground.copy(alpha = 0.28f)
            hasAnySearchMatch -> searchHighlight.matchBackground
            else -> style.codeBackground.copy(alpha = 0.45f)
        }
    val borderStroke =
        when {
            isActiveSearchMatch -> BorderStroke(1.5.dp, searchHighlight.activeMatchBackground)
            hasAnySearchMatch ->
                BorderStroke(1.dp, searchHighlight.activeMatchBackground.copy(alpha = 0.6f))
            else -> BorderStroke(1.dp, style.outlineColor)
        }

    Surface(
        shape = themedCorner(10.dp),
        color = containerColor,
        border = borderStroke,
        modifier =
            Modifier.fillMaxWidth().semantics {
                contentDescription = block.text
            },
    ) {
        val scrollState = rememberScrollState()
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalFadingEdges(scrollState)
                    .horizontalScroll(scrollState)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Canvas(modifier = Modifier.size(width = widthDp, height = heightDp)) {
                drawPaints.setColor(colorArgb)
                drawIntoCanvas { canvas ->
                    layoutBox.draw(
                        canvas = canvas.nativeCanvas,
                        x = safetyPadPx,
                        baselineY = safetyPadPx + layoutBox.ascent,
                        paints = drawPaints,
                    )
                }
            }
        }
    }
}
