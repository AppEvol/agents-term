package com.appevol.agentsterm.ui.markdown

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.ui.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme

/*
 * Renders Markdown as the app shows it in chat.
 *
 * The pipeline has three parts, each on its own so it can be tested on its own:
 * 1. [MarkdownParser] turns the source into a tree of [MdBlock]s (commonmark-java does the
 *    parsing, so the syntax rules are the CommonMark and GitHub ones, not ours).
 * 2. [buildInlineText] turns inline content into an `AnnotatedString`.
 * 3. The composables in this package lay the blocks out.
 *
 * Nothing here knows about chat: this composable takes Markdown and a width and draws it. That is
 * what the golden screenshot tests render, with no app screen around it.
 */

/**
 * Shared [TextMeasurer] hoisted by `ChatWorkspace` / `MarkdownText` so list items don't allocate
 * one each.
 */
val LocalMarkdownTextMeasurer = staticCompositionLocalOf<TextMeasurer?> { null }

@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    isStreaming: Boolean = false,
) {
    val blocks = rememberParsedMarkdownBlocks(markdown = markdown, isStreaming = isStreaming)
    val measurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer()
    val iconPainters = LocalMarkdownIconPainters.current ?: rememberMarkdownIconPainters()
    val existingRenderCache = LocalMarkdownRenderCache.current
    val ownedRenderCache =
        remember(existingRenderCache) {
            if (existingRenderCache == null) MarkdownRenderCache() else null
        }
    if (ownedRenderCache != null) {
        AttachMarkdownLinkHandler(ownedRenderCache.linkRouter)
        DisposableEffect(ownedRenderCache) { onDispose { ownedRenderCache.clear() } }
    }
    val renderCache = existingRenderCache ?: requireNotNull(ownedRenderCache)
    val style = rememberMarkdownStyle(textColor = textColor, measurer = measurer)
    CompositionLocalProvider(
        LocalMarkdownRenderCache provides renderCache,
        LocalMarkdownTextMeasurer provides measurer,
        LocalMarkdownIconPainters provides iconPainters,
    ) {
        MarkdownSelectionContainer {
            MarkdownBlocks(blocks = blocks, style = style, modifier = modifier)
        }
    }
}

/** Colors and type for one Markdown rendering. A value, so unchanged blocks skip recomposition. */
@Immutable
data class MarkdownStyle(
    val textColor: Color,
    val mutedColor: Color,
    val accentColor: Color,
    val codeBackground: Color,
    val outlineColor: Color,
    val headerBackground: Color,
    val body: TextStyle,
    val headings: List<TextStyle>,
    val inline: InlineTextStyle,
    val bulletMarkerWidth: Dp = 8.dp,
) {
    fun heading(level: Int): TextStyle = headings[(level - 1).coerceIn(0, headings.lastIndex)]
}

@Composable
fun rememberMarkdownStyle(
    textColor: Color,
    measurer: TextMeasurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer(),
): MarkdownStyle {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val fonts = AppTheme.markdownFonts
    val density = LocalDensity.current
    return remember(colors, typography, textColor, fonts, density, measurer) {
        val bodySize =
            if (fonts.bodySize != TextUnit.Unspecified) fonts.bodySize
            else typography.bodyLarge.fontSize
        val body =
            typography.bodyLarge.copy(
                fontFamily = fonts.body,
                fontSize = bodySize,
                lineHeight = 23.sp,
            )
        val title =
            typography.titleLarge.copy(fontFamily = fonts.heading, fontWeight = FontWeight.SemiBold)
        val bulletWidth = with(density) { measurer.measure(bullets[0], body).size.width.toDp() }
        MarkdownStyle(
            textColor = textColor,
            mutedColor = colors.onSurfaceVariant,
            accentColor = colors.primary,
            codeBackground = colors.surfaceContainerHighest,
            outlineColor = colors.outlineVariant,
            headerBackground = colors.surfaceContainerHigh,
            body = body,
            headings =
                listOf(
                    title.copy(fontSize = 21.sp, lineHeight = 27.sp),
                    title.copy(fontSize = 18.5.sp, lineHeight = 25.sp),
                    title.copy(fontSize = 16.5.sp, lineHeight = 23.sp),
                    body.copy(fontWeight = FontWeight.SemiBold),
                ),
            inline =
                InlineTextStyle(
                    codeColor = colors.primary,
                    linkColor = colors.primary,
                ),
            bulletMarkerWidth = bulletWidth,
        )
    }
}

/**
 * Web links open in the browser; VM file links copy their path, since the phone can't open them.
 */
@Composable
internal fun rememberMarkdownLinkHandler(): MarkdownLinkHandler {
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val imageLoader = LocalMarkdownInlineImageLoader.current
    return remember(uriHandler, clipboard, context, resources, imageLoader) {
        MarkdownLinkHandler { target, isWeb ->
            if (isWeb) {
                // No app can handle some URIs; that must not crash the chat.
                runCatching { uriHandler.openUri(target) }
            } else if (
                imageLoader != null &&
                    isVmImagePath(target) &&
                    imageLoader.cachedPreview(target) !is MarkdownInlineImageResult.NotFound
            ) {
                imageLoader.onOpenImage(target, null)
            } else {
                clipboard.setText(AnnotatedString(target))
                Toast.makeText(
                        context,
                        resources.getString(R.string.markdown_path_copied, target),
                        Toast.LENGTH_SHORT,
                    )
                    .show()
            }
        }
    }
}

private val BlockSpacing = 10.dp
private val TightSpacing = 4.dp

/** Stable `LazyColumn` contentType for slot reuse across virtualized Markdown blocks. */
fun MdBlock.contentType(): String =
    when (this) {
        is MdBlock.Paragraph -> "md_paragraph"
        is MdBlock.Heading -> "md_heading"
        is MdBlock.CodeBlock -> "md_code"
        is MdBlock.Image -> "md_image"
        is MdBlock.MathBlock -> "md_math"
        is MdBlock.Quote -> "md_quote"
        is MdBlock.ItemList -> "md_list"
        is MdBlock.Table -> "md_table"
        MdBlock.Rule -> "md_rule"
    }

/**
 * Renders a single top-level [MdBlock] directly inside the chat `LazyColumn` without per-block
 * selection registration; text selection is provided on demand via `ChatMessageSelectionSheet`.
 */
@Composable
fun VirtualizedMarkdownBlock(
    block: MdBlock,
    isFirst: Boolean,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    if (block is MdBlock.Rule) {
        HorizontalDivider(
            color = style.outlineColor,
            modifier = modifier.padding(vertical = 4.dp),
        )
    } else {
        Box(modifier = modifier) {
            MarkdownBlockContent(
                block = block,
                isFirst = isFirst,
                style = style,
                listDepth = 0,
                leafPath = "",
            )
        }
    }
}

/**
 * Renders a single top-level [MdListItem] as its own virtualized `LazyColumn` item so long bullet
 * or numbered lists do not compose and measure all items in a single scroll frame.
 */
@Composable
fun VirtualizedMarkdownListItem(
    item: MdListItem,
    ordered: Boolean,
    number: Int,
    maxNumber: Int,
    tight: Boolean,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val lineHeight = with(density) { style.body.lineHeight.toDp() }
    val markerStyle =
        remember(style.body, style.accentColor) { style.body.copy(color = style.accentColor) }
    val markerWidth =
        rememberListMarkerWidth(
            ordered = ordered,
            start = 1,
            count = maxNumber,
            style = style,
        )
    val spacing = if (tight) TightSpacing else BlockSpacing
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val task = item.task
        if (task != null) {
            TaskMarker(checked = task, style = style, lineHeight = lineHeight)
        } else {
            Text(
                text = if (ordered) "$number." else bullets[0],
                style = markerStyle,
                textAlign = if (ordered) TextAlign.End else TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(markerWidth),
            )
        }
        MarkdownBlocks(
            blocks = item.blocks,
            style = style,
            spacing = spacing,
            listDepth = 1,
            modifier = Modifier.weight(1f),
        )
    }
}

/** [listDepth] is how many lists these blocks are nested in; it picks the bullet shape. */
@Composable
fun MarkdownBlocks(
    blocks: List<MdBlock>,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    spacing: Dp = BlockSpacing,
    listDepth: Int = 0,
    leafPath: String = "",
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
        blocks.forEachIndexed { index, block ->
            MarkdownBlockContent(
                block = block,
                isFirst = index == 0,
                style = style,
                listDepth = listDepth,
                leafPath = childMarkdownLeafPath(leafPath, index.toString()),
            )
        }
    }
}

@Composable
private fun MarkdownBlockContent(
    block: MdBlock,
    isFirst: Boolean,
    style: MarkdownStyle,
    listDepth: Int,
    leafPath: String,
) {
    when (block) {
        is MdBlock.Paragraph -> MarkdownParagraph(block = block, style = style, leafKey = leafPath)

        is MdBlock.Heading ->
            MarkdownHeading(block = block, isFirst = isFirst, style = style, leafKey = leafPath)

        is MdBlock.CodeBlock ->
            CodeBlockCard(language = block.language, code = block.code, leafKey = leafPath)

        is MdBlock.Image -> MarkdownImageBlock(block = block, style = style, leafKey = leafPath)

        is MdBlock.MathBlock -> MarkdownMathBlock(block = block, style = style, leafKey = leafPath)

        is MdBlock.Quote -> MarkdownQuote(block, style, listDepth, leafPath = leafPath)

        is MdBlock.ItemList -> MarkdownList(block, style, listDepth, leafPath = leafPath)

        is MdBlock.Table -> MarkdownTable(block, style, leafPath = leafPath)

        MdBlock.Rule ->
            HorizontalDivider(
                color = style.outlineColor,
                modifier = Modifier.padding(vertical = 4.dp),
            )
    }
}

/** Wrapper taking `@Immutable` [MdBlock.Paragraph] so unchanged paragraphs skip recomposition. */
@Composable
private fun MarkdownParagraph(block: MdBlock.Paragraph, style: MarkdownStyle, leafKey: String) {
    val imageLoader = LocalMarkdownInlineImageLoader.current
    val vmImages =
        if (imageLoader != null) {
            remember(block.content) { InlineImageList(extractParagraphVmImages(block.content)) }
        } else {
            null
        }
    if (vmImages == null || vmImages.items.isEmpty()) {
        MarkdownInlineText(block.content, style.body, style, leafKey = leafKey)
        return
    }
    val imagesOnly = remember(block.content) { isVmImagesOnlyParagraph(block.content) }
    if (imagesOnly) {
        MarkdownParagraphInlineImages(
            images = vmImages,
            loader = imageLoader!!,
            style = style,
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MarkdownInlineText(block.content, style.body, style, leafKey = leafKey)
            MarkdownParagraphInlineImages(
                images = vmImages,
                loader = imageLoader!!,
                style = style,
            )
        }
    }
}

/** Wrapper taking `@Immutable` [MdBlock.Heading] so unchanged headings skip recomposition. */
@Composable
private fun MarkdownHeading(
    block: MdBlock.Heading,
    isFirst: Boolean,
    style: MarkdownStyle,
    leafKey: String,
) {
    MarkdownInlineText(
        content = block.content,
        textStyle = style.heading(block.level),
        style = style,
        leafKey = leafKey,
        // A heading belongs to what follows it, so it sits further from what is above.
        modifier = if (isFirst) Modifier else Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun MarkdownQuote(
    quote: MdBlock.Quote,
    style: MarkdownStyle,
    listDepth: Int,
    leafPath: String,
) {
    val barColor = style.accentColor.copy(alpha = 0.5f)
    MarkdownBlocks(
        blocks = quote.blocks,
        style = remember(style) { style.copy(textColor = style.mutedColor) },
        listDepth = listDepth,
        leafPath = leafPath,
        modifier =
            Modifier.fillMaxWidth()
                .drawBehind {
                    drawRoundRect(
                        color = barColor,
                        size = Size(3.dp.toPx(), size.height),
                        cornerRadius = CornerRadius(1.5.dp.toPx()),
                    )
                }
                .padding(start = 13.dp),
    )
}

private val bullets = listOf("•", "◦", "▪")

@Composable
private fun rememberListMarkerWidth(
    ordered: Boolean,
    start: Int,
    count: Int,
    style: MarkdownStyle,
): Dp {
    if (!ordered || count <= 0) return style.bulletMarkerWidth
    val density = LocalDensity.current
    val measurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer()
    return remember(start, count, style.body, density, measurer) {
        val maxPx =
            if (count <= 32) {
                (start until start + count).maxOf { n ->
                    measurer.measure("$n.", style.body).size.width
                }
            } else {
                val maxDigits = (start + count - 1).toString().length
                val widestDigitPx =
                    ('0'..'9').maxOf { ch -> measurer.measure("$ch", style.body).size.width }
                val dotPx = measurer.measure(".", style.body).size.width
                maxDigits * widestDigitPx + dotPx
            }
        with(density) { (maxPx + 1).toDp() }
    }
}

@Composable
private fun MarkdownList(
    list: MdBlock.ItemList,
    style: MarkdownStyle,
    listDepth: Int,
    leafPath: String,
) {
    val density = LocalDensity.current
    val lineHeight = with(density) { style.body.lineHeight.toDp() }
    val markerStyle =
        remember(style.body, style.accentColor) { style.body.copy(color = style.accentColor) }
    // Every number gets the width of the widest marker, so proportional digits like "2." never wrap
    // and "9." / "10." right-align cleanly.
    val markerWidth =
        rememberListMarkerWidth(
            ordered = list.ordered,
            start = list.start,
            count = list.items.size,
            style = style,
        )
    val spacing = if (list.tight) TightSpacing else BlockSpacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
        list.items.forEachIndexed { index, item ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val task = item.task
                if (task != null) {
                    TaskMarker(checked = task, style = style, lineHeight = lineHeight)
                } else {
                    Text(
                        text =
                            if (list.ordered) "${list.start + index}."
                            else bullets[listDepth.coerceAtMost(bullets.lastIndex)],
                        style = markerStyle,
                        textAlign = if (list.ordered) TextAlign.End else TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(markerWidth),
                    )
                }
                MarkdownBlocks(
                    blocks = item.blocks,
                    style = style,
                    spacing = spacing,
                    listDepth = listDepth + 1,
                    leafPath = childMarkdownLeafPath(leafPath, index.toString()),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** A task list checkbox, as tall as one line of text so it centers on the item's first line. */
@Composable
private fun TaskMarker(checked: Boolean, style: MarkdownStyle, lineHeight: Dp) {
    val iconPainters = LocalMarkdownIconPainters.current
    val painter =
        if (checked) {
            iconPainters?.checkBox ?: rememberVectorPainter(AppIcons.CheckBox)
        } else {
            iconPainters?.checkBoxOutlineBlank
                ?: rememberVectorPainter(AppIcons.CheckBoxOutlineBlank)
        }
    Box(modifier = Modifier.height(lineHeight), contentAlignment = Alignment.Center) {
        Icon(
            painter = painter,
            contentDescription =
                stringResource(
                    if (checked) R.string.markdown_task_done else R.string.markdown_task_open,
                ),
            tint = if (checked) style.accentColor else style.mutedColor,
            modifier = Modifier.size(18.dp),
        )
    }
}
