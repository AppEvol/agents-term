package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R

/** Previous renderer, retained in tests for side-by-side prototype comparisons. */
@Composable
internal fun ReferenceMarkdownLayout(markdown: String) {
    val blocks = remember(markdown) { MarkdownParser.parse(markdown) }
    val style = rememberMarkdownStyle(MaterialTheme.colorScheme.onSurface)
    MarkdownSelectionContainer { MarkdownBlocks(blocks, style) }
}

private val BlockSpacing = 10.dp
private val TightSpacing = 4.dp

/** [listDepth] is how many lists these blocks are nested in; it picks the bullet shape. */
@Composable
internal fun MarkdownBlocks(
    blocks: List<MdBlock>,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    spacing: Dp = BlockSpacing,
    listDepth: Int = 0,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
        blocks.forEachIndexed { index, block ->
            MarkdownBlockContent(
                block = block,
                isFirst = index == 0,
                style = style,
                listDepth = listDepth,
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
) {
    when (block) {
        is MdBlock.Paragraph -> MarkdownParagraph(block = block, style = style)

        is MdBlock.Heading -> MarkdownHeading(block = block, isFirst = isFirst, style = style)

        is MdBlock.CodeBlock -> CodeBlockCard(language = block.language, code = block.code)

        is MdBlock.Quote -> MarkdownQuote(block, style, listDepth)

        is MdBlock.ItemList -> MarkdownList(block, style, listDepth)

        is MdBlock.Table -> MarkdownTable(block, style)

        MdBlock.Rule -> HorizontalDivider(
            color = style.outlineColor,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
}

/** Wrapper taking `@Immutable` [MdBlock.Paragraph] so unchanged paragraphs skip recomposition. */
@Composable
private fun MarkdownParagraph(block: MdBlock.Paragraph, style: MarkdownStyle) {
    MarkdownInlineText(block.content, style.body, style)
}

/** Wrapper taking `@Immutable` [MdBlock.Heading] so unchanged headings skip recomposition. */
@Composable
private fun MarkdownHeading(block: MdBlock.Heading, isFirst: Boolean, style: MarkdownStyle) {
    MarkdownInlineText(
        content = block.content,
        textStyle = style.heading(block.level),
        style = style,
        // A heading belongs to what follows it, so it sits further from what is above.
        modifier = if (isFirst) Modifier else Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun MarkdownQuote(quote: MdBlock.Quote, style: MarkdownStyle, listDepth: Int) {
    val barColor = style.outlineColor
    MarkdownBlocks(
        blocks = quote.blocks,
        style = remember(style) { style.copy(textColor = style.mutedColor) },
        listDepth = listDepth,
        modifier = Modifier
            .fillMaxWidth()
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
private fun MarkdownList(list: MdBlock.ItemList, style: MarkdownStyle, listDepth: Int) {
    val density = LocalDensity.current
    val lineHeight = with(density) { style.body.lineHeight.toDp() }
    val markerStyle = style.body.copy(color = style.accentColor)
    // Every number gets the width of the widest, so the item texts line up and "9." and "10."
    // end at the same place.
    val measurer = rememberTextMeasurer()
    val markerWidth = remember(list.ordered, list.start, list.items.size, markerStyle, density) {
        val widest = if (list.ordered) "${list.start + list.items.size - 1}." else bullets[0]
        with(density) { measurer.measure(widest, markerStyle).size.width.toDp() }
    }
    val spacing = if (list.tight) TightSpacing else BlockSpacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
        list.items.forEachIndexed { index, item ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val task = item.task
                if (task != null) {
                    TaskMarker(checked = task, style = style, lineHeight = lineHeight)
                } else {
                    Text(
                        text = if (list.ordered) "${list.start + index}." else bullets[listDepth.coerceAtMost(bullets.lastIndex)],
                        style = markerStyle,
                        textAlign = if (list.ordered) TextAlign.End else TextAlign.Center,
                        modifier = Modifier.width(markerWidth),
                    )
                }
                MarkdownBlocks(
                    blocks = item.blocks,
                    style = style,
                    spacing = spacing,
                    listDepth = listDepth + 1,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** A task list checkbox, as tall as one line of text so it centers on the item's first line. */
@Composable
private fun TaskMarker(checked: Boolean, style: MarkdownStyle, lineHeight: Dp) {
    Box(modifier = Modifier.height(lineHeight), contentAlignment = Alignment.Center) {
        Icon(
            imageVector = if (checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
            contentDescription = stringResource(if (checked) R.string.markdown_task_done else R.string.markdown_task_open),
            tint = if (checked) style.accentColor else style.mutedColor,
            modifier = Modifier.size(18.dp),
        )
    }
}
