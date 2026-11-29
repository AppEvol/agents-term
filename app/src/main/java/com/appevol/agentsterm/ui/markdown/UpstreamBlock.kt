package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.markdown.ChatMarkdownBlock
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownAnnotatorConfig
import com.mikepenz.markdown.utils.resolveImageAlt
import com.mikepenz.markdown.utils.resolveImageLink
import org.intellij.markdown.MarkdownElementTypes.CODE_SPAN
import org.intellij.markdown.MarkdownElementTypes.IMAGE
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode

@Composable
internal fun VirtualizedMarkdownBlock(block: ChatMarkdownBlock, isFirst: Boolean, style: MarkdownStyle, modifier: Modifier) {
    Column(modifier) {
        MarkdownSelectionContainer { UpstreamBlock(block, isFirst, style) }
    }
}

@Composable
internal fun UpstreamBlock(block: ChatMarkdownBlock, isFirst: Boolean, style: MarkdownStyle) {
    val state = block.state
    if (state == null) {
        Text(block.source, style = style.body)
        return
    }
    val handler = remember(style.inline) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val web = isWebUrl(uri)
                style.inline.linkHandler?.onLink(if (web) uri else vmPathFromLink(uri), web)
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides handler) {
        Markdown(
            state = state,
            modifier = Modifier,
            typography = markdownTypography(
                text = style.body,
                paragraph = style.body,
                h1 = style.heading(1),
                h2 = style.heading(2),
                h3 = style.heading(3),
                h4 = style.heading(4),
                h5 = style.heading(5),
                h6 = style.heading(6),
            ),
            components = markdownComponents(
                paragraph = { model ->
                    val settings = annotatorSettings(
                        annotator = markdownAnnotator(markdownAnnotatorConfig(eolAsNewLine = true)) { content, child ->
                            if (child.type == CODE_SPAN && child.children.size >= 2) {
                                val raw = content.substring(child.children.first().endOffset, child.children.last().startOffset)
                                    .replace(Regex("\r\n?|\n"), " ")
                                val padded = raw.startsWith(' ') && raw.endsWith(' ') && raw.any { it != ' ' }
                                appendCode(if (padded) raw.drop(1).dropLast(1) else raw, style.inline)
                                true
                            } else if (child.type == MarkdownTokenTypes.HTML_TAG) {
                                val html = child.getTextInNode(content).toString()
                                append(if (htmlBreak.matches(html)) "\n" else html)
                                true
                            } else if (child.type == IMAGE) {
                                val url = child.resolveImageLink(content, state.referenceLinkHandler).orEmpty()
                                val label = child.resolveImageAlt(content) ?: url
                                append(buildInlineText(listOf(MdInline.Link(url, listOf(MdInline.Text(label)))), style.inline))
                                true
                            } else {
                                false
                            }
                        },
                    )
                    ChipText(model.content.buildMarkdownAnnotatedString(model.node, style.body, settings), style.body, style)
                },
                codeFence = { model ->
                    val children = model.node.children
                    val language = model.node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(model.content)
                    val start = children.firstOrNull { it.type == MarkdownTokenTypes.EOL }?.endOffset ?: model.node.endOffset
                    val end = model.node.findChildOfType(MarkdownTokenTypes.CODE_FENCE_END)?.startOffset ?: model.node.endOffset
                    CodeBlockCard(language?.toString().orEmpty(), model.content.substring(start, end).trimEnd('\r', '\n'))
                },
                table = { model ->
                    MarkdownTable(
                        model.content,
                        model.node,
                        model.typography.text,
                        headerBlock = { content, node, width, textStyle ->
                            MarkdownTableHeader(content, node, width, textStyle, maxLines = Int.MAX_VALUE)
                        },
                        rowBlock = { content, node, width, textStyle ->
                            MarkdownTableRow(content, node, width, textStyle, maxLines = Int.MAX_VALUE)
                        },
                    )
                },
                checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
            ),
            success = { parsed, components, modifier ->
                Column(modifier.padding(top = if (isFirst) 0.dp else 2.dp)) {
                    MarkdownElement(parsed.node, components, parsed.content, includeSpacer = false)
                }
            },
        )
    }
}

private val htmlBreak = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
