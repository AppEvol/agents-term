package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

/**
 * Incrementally parses streaming chat Markdown using parser-provided
 * [org.commonmark.node.SourceSpan] boundaries so earlier completed top-level blocks are parsed once
 * and reused by reference while only the live tail is re-parsed on each delta.
 *
 * Also fast-paths open top-level fenced code blocks in O(delta) time without re-parsing Markdown
 * until a candidate closing fence line arrives.
 *
 * When [isStreaming] transitions to `false`, reuses the already-verified streaming blocks by
 * reference when no unparsed tail or open fast-path fence remains (and re-parses only the unfrozen
 * tail when a trailing delta or open fence arrives without link reference definitions), preserving
 * downstream `MdBlock` / `MdInline` object identity across caches.
 */
class StreamingMarkdownState {
    private var lastMarkdown: String = ""
    private var wasStreaming: Boolean = false
    private var frozenOffset: Int = 0
    private val frozenBlocks = ArrayList<MdBlock>()
    private var frozenSnapshot: List<MdBlock>? = null
    private var cachedBlocks: List<MdBlock> = emptyList()
    private var hasLinkRefDef: Boolean = false
    private var activeOpenFence: ActiveOpenFence? = null

    /** Number of characters currently locked into [frozenBlocks]; exposed for tests. */
    val frozenLength: Int
        get() = frozenOffset

    /** Number of blocks currently cached in the frozen prefix; exposed for tests. */
    val frozenBlockCount: Int
        get() = frozenBlocks.size

    /**
     * Number of streaming updates satisfied by the O(1) open-fence fast path; exposed for tests.
     */
    var openFenceFastPathHits: Int = 0
        private set

    val currentBlocks: List<MdBlock>
        get() = cachedBlocks

    fun isUpToDate(markdown: String, isStreaming: Boolean): Boolean =
        markdown == lastMarkdown && isStreaming == wasStreaming

    /**
     * Estimates how many characters will be parsed by [update], so callers can decide whether to
     * run synchronously (small initial renders / small tails / O(1) open-fence appends) or dispatch
     * off the UI thread.
     */
    fun estimatedWorkChars(markdown: String, isStreaming: Boolean): Int {
        if (markdown.isEmpty() || isUpToDate(markdown, isStreaming)) return 0
        if (!isStreaming) {
            return when {
                markdown == lastMarkdown && activeOpenFence == null -> 0
                canReuseFrozenPrefix(markdown) -> (markdown.length - frozenOffset).coerceAtLeast(0)
                else -> markdown.length
            }
        }
        val canAppend =
            wasStreaming && markdown.startsWith(lastMarkdown) && markdown.length >= frozenOffset
        if (!canAppend || hasLinkRefDef) return markdown.length
        val fence = activeOpenFence
        if (fence != null) {
            return (markdown.length - fence.lineStartOffset).coerceAtLeast(0)
        }
        return (markdown.length - frozenOffset).coerceAtLeast(0)
    }

    private fun canReuseFrozenPrefix(markdown: String): Boolean {
        if (!wasStreaming || hasLinkRefDef || frozenOffset <= 0) return false
        return markdown.length >= frozenOffset && markdown.startsWith(lastMarkdown)
    }

    fun update(markdown: String, isStreaming: Boolean): List<MdBlock> {
        if (isUpToDate(markdown, isStreaming)) {
            return cachedBlocks
        }
        if (markdown.isEmpty()) {
            reset()
            lastMarkdown = markdown
            wasStreaming = isStreaming
            return emptyList()
        }
        return appTrace(AppTrace.STREAMING_MARKDOWN_UPDATE) {
            if (isStreaming) {
                updateStreaming(markdown)
            } else {
                updateStatic(markdown)
            }
        }
    }

    private fun updateStatic(markdown: String): List<MdBlock> {
        // Static message or turn just finished:
        // 1. If the exact same text was already parsed authoritatively without an active open-fence
        //    fast path (including frozen prefix + verified tail), reuse cachedBlocks directly so
        //    InlineTextCache, CodeChipKey, and MarkdownTableColumnWidthCache keep 100% identity.
        // 2. If a streaming turn finishes with a trailing delta or an unclosed fast-path fence and
        //    no link reference definitions were seen, re-parse only the unfrozen tail so all
        //    frozenBlocks keep exact object identity (falling back to a full parse if the tail
        //    introduces a link reference definition).
        // 3. Otherwise, run a single authoritative full parse.
        if (markdown == lastMarkdown && activeOpenFence == null) {
            // Reuse cachedBlocks as-is.
        } else if (canReuseFrozenPrefix(markdown)) {
            val tail = markdown.substring(frozenOffset)
            val parsed = MarkdownParser.parseDocument(tail)
            cachedBlocks =
                if (parsed.hasLinkReferenceDefinition || parsed.hasFootnoteDefinition) {
                    MarkdownParser.parse(markdown)
                } else {
                    combineWithTail(parsed.blocks, fromIndex = 0)
                }
        } else {
            cachedBlocks = MarkdownParser.parse(markdown)
        }
        frozenOffset = 0
        frozenBlocks.clear()
        frozenSnapshot = null
        hasLinkRefDef = false
        activeOpenFence = null
        lastMarkdown = markdown
        wasStreaming = false
        return cachedBlocks
    }

    private fun updateStreaming(markdown: String): List<MdBlock> {
        if (!wasStreaming || !markdown.startsWith(lastMarkdown) || markdown.length < frozenOffset) {
            reset()
        }
        if (hasLinkRefDef) {
            return parseFullStreaming(markdown)
        }
        val fence = activeOpenFence
        if (fence != null) {
            val fastBlock =
                appTrace(AppTrace.STREAMING_MARKDOWN_OPEN_FENCE) {
                    fence.tryAppend(markdown)
                }
            if (fastBlock != null) {
                openFenceFastPathHits++
                cachedBlocks = combineWithSingle(fastBlock)
                lastMarkdown = markdown
                wasStreaming = true
                return cachedBlocks
            }
            // Candidate closing fence or edge case arrived: fall back to authoritative tail parse.
            activeOpenFence = null
        }

        val tail = if (frozenOffset == 0) markdown else markdown.substring(frozenOffset)
        val parsed = MarkdownParser.parseDocument(tail)
        val parsedBlocks = parsed.blocks
        if (parsed.hasLinkReferenceDefinition || parsed.hasFootnoteDefinition) {
            // A link reference or footnote definition can retroactively resolve references in
            // earlier blocks.
            if (frozenOffset > 0) {
                reset()
                hasLinkRefDef = true
                return parseFullStreaming(markdown)
            }
            hasLinkRefDef = true
            activeOpenFence = null
            cachedBlocks = extractBlocks(parsedBlocks, fromIndex = 0)
            lastMarkdown = markdown
            wasStreaming = true
            return cachedBlocks
        }

        val parsedTailBaseOffset = frozenOffset
        val freezeCount = findSafeFreezeCount(tail, parsedBlocks, parsed.pendingMathStartOffset)
        if (freezeCount > 0) {
            for (i in 0 until freezeCount) {
                frozenBlocks.add(parsedBlocks[i].block)
            }
            frozenSnapshot = null
            frozenOffset += parsedBlocks[freezeCount].startOffset
        }

        val tailBlockCount = parsedBlocks.size - freezeCount
        activeOpenFence =
            maybeCreateOpenFence(
                markdown = markdown,
                tailStartOffset = frozenOffset,
                tailBlockCount = tailBlockCount,
                parsedTailBaseOffset = parsedTailBaseOffset,
                openFenceInfo = parsed.trailingOpenFence,
            )
        cachedBlocks = combineWithTail(parsedBlocks, fromIndex = freezeCount)
        lastMarkdown = markdown
        wasStreaming = true
        return cachedBlocks
    }

    private fun parseFullStreaming(markdown: String): List<MdBlock> {
        activeOpenFence = null
        cachedBlocks = MarkdownParser.parse(markdown)
        lastMarkdown = markdown
        wasStreaming = true
        return cachedBlocks
    }

    private fun reset() {
        frozenOffset = 0
        frozenBlocks.clear()
        frozenSnapshot = null
        cachedBlocks = emptyList()
        hasLinkRefDef = false
        activeOpenFence = null
    }

    private fun combineWithSingle(tailBlock: MdBlock): List<MdBlock> {
        if (frozenBlocks.isEmpty()) return listOf(tailBlock)
        val combined = ArrayList<MdBlock>(frozenBlocks.size + 1)
        combined.addAll(frozenBlocks)
        combined.add(tailBlock)
        return combined
    }

    private fun combineWithTail(blocks: List<TopLevelBlock>, fromIndex: Int): List<MdBlock> {
        val tailCount = blocks.size - fromIndex
        if (frozenBlocks.isEmpty()) return extractBlocks(blocks, fromIndex)
        if (tailCount <= 0) {
            return frozenSnapshot ?: ArrayList(frozenBlocks).also { frozenSnapshot = it }
        }
        val combined = ArrayList<MdBlock>(frozenBlocks.size + tailCount)
        combined.addAll(frozenBlocks)
        for (i in fromIndex until blocks.size) {
            combined.add(blocks[i].block)
        }
        return combined
    }

    /**
     * Tracks an open top-level fenced code block and appends incoming lines in O(delta) time until
     * a candidate closing fence arrives.
     */
    private class ActiveOpenFence(
        private val fenceChar: Char,
        private val openingLength: Int,
        private val indent: Int,
        private val language: String,
        bodyStartOffset: Int,
        initialCapacity: Int,
    ) {
        private val codeBuilder = StringBuilder(initialCapacity)
        var lineStartOffset: Int = bodyStartOffset
            private set

        private var currentLineCodeStart: Int = 0

        /**
         * Scans newly arrived lines from [lineStartOffset] to `markdown.length`. Returns `true` if
         * all lines were accepted into [codeBuilder], or `false` if a candidate closing fence or
         * uncommon case requires falling back to commonmark-java.
         */
        fun scanAppend(markdown: String): Boolean {
            if (markdown.isNotEmpty() && markdown[markdown.length - 1] == '\r') {
                return false
            }
            codeBuilder.setLength(currentLineCodeStart)
            var pos = lineStartOffset
            val len = markdown.length
            while (pos < len) {
                val nlIdx = markdown.indexOf('\n', pos)
                val lineEnd = if (nlIdx == -1) len else nlIdx
                val hasNewline = nlIdx != -1
                val contentEnd =
                    if (lineEnd > pos && markdown[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
                if (!appendCodeLine(markdown, pos, contentEnd, hasNewline)) {
                    return false
                }
                if (hasNewline) {
                    pos = nlIdx + 1
                    lineStartOffset = pos
                    currentLineCodeStart = codeBuilder.length
                } else {
                    pos = len
                }
            }
            return true
        }

        /**
         * Scans newly arrived lines from [lineStartOffset] to `markdown.length`. Returns the
         * updated [MdBlock.CodeBlock], or `null` if a candidate closing fence or uncommon case
         * requires falling back to commonmark-java.
         */
        fun tryAppend(markdown: String): MdBlock.CodeBlock? {
            if (!scanAppend(markdown)) return null
            return MdBlock.CodeBlock(language = language, code = buildTrimmedCode())
        }

        private fun buildTrimmedCode(): String {
            var end = codeBuilder.length
            while (end > 0 && codeBuilder[end - 1] == '\n') end--
            return if (end == 0) "" else codeBuilder.substring(0, end)
        }

        private fun appendCodeLine(
            markdown: String,
            lineStart: Int,
            contentEnd: Int,
            hasNewline: Boolean,
        ): Boolean {
            if (containsSpecialChar(markdown, lineStart, contentEnd)) {
                return false
            }
            if (
                isCandidateClosingFence(markdown, lineStart, contentEnd, fenceChar, openingLength)
            ) {
                return false
            }
            var strippedStart = lineStart
            if (indent > 0) {
                var stripped = 0
                while (stripped < indent && strippedStart < contentEnd) {
                    val ch = markdown[strippedStart]
                    if (ch == ' ') {
                        stripped++
                        strippedStart++
                    } else if (ch == '\t') {
                        // CommonMark expands tabs to tab-stop 4 when stripping fence indent; let
                        // parser handle it.
                        return false
                    } else {
                        break
                    }
                }
            }
            codeBuilder.append(markdown, strippedStart, contentEnd)
            if (hasNewline) {
                codeBuilder.append('\n')
            }
            return true
        }
    }

    companion object {
        private const val MAX_CLOSING_FENCE_INDENT = 3
        private const val MIN_FENCE_BUILDER_CAPACITY = 64

        private fun extractBlocks(blocks: List<TopLevelBlock>, fromIndex: Int): List<MdBlock> {
            val count = blocks.size - fromIndex
            if (count <= 0) return emptyList()
            if (count == 1) return listOf(blocks[fromIndex].block)
            val result = ArrayList<MdBlock>(count)
            for (i in fromIndex until blocks.size) {
                result.add(blocks[i].block)
            }
            return result
        }

        /**
         * Returns how many leading blocks of [blocks] are permanently finalized and safe to freeze.
         *
         * Requiring a `\n` at or after the next block's start offset guarantees that the next
         * block's first line is complete and can never mutate into a list marker (`2.` / `• `), a
         * backtick-invalidated fence info string, or a non-interrupting thematic break that
         * retroactively merges back into the preceding block.
         */
        private fun findSafeFreezeCount(
            tail: String,
            blocks: List<TopLevelBlock>,
            pendingMathStartOffset: Int,
        ): Int {
            if (blocks.size < 2) return 0
            val maxFreezeOffset =
                if (pendingMathStartOffset >= 0) pendingMathStartOffset else Int.MAX_VALUE
            var candidate = blocks.lastIndex
            while (candidate > 0) {
                val start = blocks[candidate].startOffset
                if (start > 0 && start <= maxFreezeOffset && tail.indexOf('\n', start) != -1) {
                    return candidate
                }
                candidate--
            }
            return 0
        }

        private fun maybeCreateOpenFence(
            markdown: String,
            tailStartOffset: Int,
            tailBlockCount: Int,
            parsedTailBaseOffset: Int,
            openFenceInfo: OpenFenceInfo?,
        ): ActiveOpenFence? {
            if (openFenceInfo == null || tailBlockCount != 1) return null
            val relBodyStart = openFenceInfo.bodyStartOffset ?: return null
            val absBlockStart = parsedTailBaseOffset + openFenceInfo.blockStartOffset
            if (absBlockStart < tailStartOffset) return null
            val absBodyStart = parsedTailBaseOffset + relBodyStart
            val initialCapacity =
                (markdown.length - absBodyStart).coerceAtLeast(MIN_FENCE_BUILDER_CAPACITY)
            val fence =
                ActiveOpenFence(
                    fenceChar = openFenceInfo.fenceChar,
                    openingLength = openFenceInfo.openingLength,
                    indent = openFenceInfo.indent,
                    language = openFenceInfo.language,
                    bodyStartOffset = absBodyStart,
                    initialCapacity = initialCapacity,
                )
            return if (fence.scanAppend(markdown)) fence else null
        }

        private fun containsSpecialChar(text: String, start: Int, end: Int): Boolean {
            for (i in start until end) {
                val ch = text[i]
                if (ch == '\u0000' || ch == '\r') return true
            }
            return false
        }

        private fun isCandidateClosingFence(
            text: String,
            start: Int,
            end: Int,
            fenceChar: Char,
            openingLength: Int,
        ): Boolean {
            var i = start
            var spaces = 0
            while (i < end && text[i] == ' ') {
                spaces++
                i++
            }
            if (spaces > MAX_CLOSING_FENCE_INDENT || i >= end || text[i] != fenceChar) {
                return false
            }
            val fenceStart = i
            while (i < end && text[i] == fenceChar) i++
            if (i - fenceStart < openingLength) return false
            while (i < end) {
                if (text[i] != ' ' && text[i] != '\t') return false
                i++
            }
            return true
        }
    }
}
