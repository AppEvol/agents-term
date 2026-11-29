package com.appevol.agentsterm.markdown

import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.ReferenceLinkHandlerImpl
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.parseMarkdown
import com.mikepenz.markdown.utils.lookupLinkDefinition
import org.intellij.markdown.MarkdownElementTypes.LINK_DEFINITION
import org.intellij.markdown.MarkdownTokenTypes.Companion.EOL
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.EmptyStreamingMarkdownFile
import org.intellij.markdown.parser.StreamingMarkdownFile

/** A renderable list item with document-wide offsets and reference links. */
class ChatMarkdownBlock(val source: String, val state: State.Success?) {
    val contentType: String get() = state?.node?.type.toString()
}

/** Adapts cumulative chat updates to the same streaming parser used by the upstream renderer. */
class ChatMarkdownDocument {
    private var previous = ""
    private var stream: StreamingMarkdownFile? = null
    private val stableLinks = mutableMapOf<String, String?>()
    private var stableCount = 0

    fun update(markdown: String, isStreaming: Boolean): List<ChatMarkdownBlock> {
        if (!isStreaming || stream == null || !markdown.startsWith(previous)) {
            previous = ""
            stream = if (isStreaming) EmptyStreamingMarkdownFile(GFMFlavourDescriptor()) else null
            stableLinks.clear()
            stableCount = 0
        }
        val file = stream
        if (file == null) {
            val state = parseMarkdown(markdown) as? State.Success ?: return listOf(ChatMarkdownBlock(markdown, null))
            return blocks(markdown, state.node.children, state.referenceLinkHandler)
        }
        file.append(markdown.substring(previous.length))
        previous = markdown
        val stable = file.stableChildren
        val tail = file.unstableTail
        while (stableCount < stable.size) {
            lookupLinkDefinition(stableLinks, stable[stableCount++], markdown)
        }
        // Each committed revision owns its reference map while a worker parses the next revision.
        val links = stableLinks.toMutableMap()
        tail.forEach { lookupLinkDefinition(links, it, markdown) }
        val handler = ReferenceLinkHandlerImpl()
        links.forEach(handler::store)
        return blocks(markdown, stable + tail, handler)
    }

    private fun blocks(
        markdown: String,
        nodes: List<ASTNode>,
        handler: ReferenceLinkHandler,
    ) = nodes.filter { it.type != EOL && it.type != LINK_DEFINITION }.map {
        ChatMarkdownBlock(markdown, State.Success(it, markdown, true, handler))
    }
}
