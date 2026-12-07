package com.appevol.agentsterm.data

import com.squareup.moshi.JsonReader
import okio.Buffer

private val WHITESPACE_RE = Regex("\\s+")
private val CODE_FENCE_RE = Regex("```[^\\n]*\\n?(.*?)```", setOf(RegexOption.DOT_MATCHES_ALL))
private val MARKDOWN_LINK_RE = Regex("\\[([^\\]]+)]\\([^)]+\\)")
private val MARKDOWN_LINE_PREFIX_RE = Regex("^\\s*(?:#{1,6}\\s+|>\\s+|[-*+]\\s+)")
private val TASK_SUMMARY_WRAPPER_RE = Regex("</?tab_task_summary>", RegexOption.IGNORE_CASE)
private val LEADING_TASK_SUMMARY_TAG_RE =
    Regex(
        "^\\s*<tab_task_summary>.*?</tab_task_summary>\\s*",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
private val MODEL_SLASH_RE = Regex("^/model(?:\\s|$)", RegexOption.IGNORE_CASE)
private val LEADING_CD_RE =
    Regex(
        """^\s*cd(?:\s+(?:-[LP]|--))?\s+(?:"[^"]*"|'[^']*'|(?:\\.|[^\s;&|\n])+)\s*(?:&&|;|\r?\n)\s*""",
    )
private val SHELL_WRAPPER_RE =
    Regex(
        """^\s*(?:/(?:usr/)?bin/)?(?:ba|z)?sh\s+-[a-z]*c\s+(["'])(.*)\1\s*$""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

private val DESCRIPTION_KEYS = listOf("description", "toolSummary", "summary", "title")
private val COMMAND_KEYS = listOf("command", "CommandLine")
private val DETAIL_KEYS = listOf("file_path", "path", "Path", "pattern", "query", "url")

sealed class AssistantDisplayBlock {
    data class TextBlock(val text: String) : AssistantDisplayBlock()

    data class ToolRunBlock(val toolCalls: List<ToolCallItem>) : AssistantDisplayBlock()
}

private fun truncateSingleLine(raw: String, maxLen: Int = 120): String {
    val single = WHITESPACE_RE.replace(raw, " ").trim()
    return if (single.length > maxLen) single.take(maxLen - 1) + "…" else single
}

fun summarizeCommandForDisplay(command: String): String {
    var current = command.trim()
    if (current.isEmpty()) return ""
    val wrapped = SHELL_WRAPPER_RE.matchEntire(current)
    if (wrapped != null) {
        val quote = wrapped.groupValues[1]
        val inner = wrapped.groupValues[2].trim()
        if (inner.isNotEmpty() && !inner.contains(quote)) {
            current = inner
        }
    }
    while (true) {
        val match = LEADING_CD_RE.find(current) ?: break
        val rest = current.substring(match.range.last + 1).trim()
        if (rest.isEmpty()) break
        current = rest
    }
    return truncateSingleLine(current, 120)
}

private enum class SummaryFieldKind {
    DESCRIPTION,
    COMMAND,
    DETAIL,
}

private class SummaryFieldMatch(val kind: SummaryFieldKind, val rank: Int)

private class ToolSummaryAccumulator(private val needDetail: Boolean) {
    var description: String? = null
        private set

    private var descriptionRank = Int.MAX_VALUE
    var command: String? = null
        private set

    private var commandRank = Int.MAX_VALUE
    var detail: String? = null
        private set

    private var detailRank = Int.MAX_VALUE

    val isBestPossible: Boolean
        get() = descriptionRank == 0

    fun matchKey(key: String): SummaryFieldMatch? {
        val descRank = DESCRIPTION_KEYS.indexOf(key)
        if (descRank in 0 until descriptionRank) {
            return SummaryFieldMatch(SummaryFieldKind.DESCRIPTION, descRank)
        }
        if (description != null) return null
        val cmdRank = COMMAND_KEYS.indexOf(key)
        if (cmdRank in 0 until commandRank) {
            return SummaryFieldMatch(SummaryFieldKind.COMMAND, cmdRank)
        }
        if (command != null || !needDetail) return null
        val detRank = DETAIL_KEYS.indexOf(key)
        if (detRank in 0 until detailRank) {
            return SummaryFieldMatch(SummaryFieldKind.DETAIL, detRank)
        }
        return null
    }

    fun record(match: SummaryFieldMatch, value: String) {
        when (match.kind) {
            SummaryFieldKind.DESCRIPTION -> {
                description = value
                descriptionRank = match.rank
            }

            SummaryFieldKind.COMMAND -> {
                command = value
                commandRank = match.rank
            }

            SummaryFieldKind.DETAIL -> {
                detail = value
                detailRank = match.rank
            }
        }
    }

    fun toSummary(): String? =
        description?.let { truncateSingleLine(it, 120) }
            ?: command?.let(::summarizeCommandForDisplay)
            ?: detail?.takeIf { needDetail }?.let { truncateSingleLine(it, 120) }
}

/**
 * Streams top-level string fields from [rawJson] using [JsonReader] and skips large non-summary
 * payloads (such as file contents or nested arrays) without materializing a full JSON object graph.
 */
private fun extractToolJsonSummary(rawJson: String, needDetail: Boolean): String? {
    val reader = JsonReader.of(Buffer().writeUtf8(rawJson))
    reader.isLenient = true
    if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return null
    reader.beginObject()
    val acc = ToolSummaryAccumulator(needDetail = needDetail)
    while (reader.hasNext()) {
        val match = acc.matchKey(reader.nextName())
        if (match == null || reader.peek() != JsonReader.Token.STRING) {
            reader.skipValue()
            continue
        }
        val value = reader.nextString().trim()
        if (value.isNotEmpty()) {
            acc.record(match, value)
            if (acc.isBestPossible) break
        }
    }
    return acc.toSummary()
}

fun formatToolCallSummary(toolCall: ToolCallItem): String {
    val rawJson = toolCall.inputJson?.trim()
    if (!rawJson.isNullOrEmpty() && rawJson.startsWith("{")) {
        val summary = runCatching {
            extractToolJsonSummary(rawJson, needDetail = toolCall.inputSummary.isBlank())
        }
            .getOrNull()
        if (summary != null) return summary
    }
    if (toolCall.inputSummary.isBlank()) return ""
    return summarizeCommandForDisplay(toolCall.inputSummary)
}

fun formatToolRunSummary(toolCalls: List<ToolCallItem>): String {
    val countLabel = if (toolCalls.size == 1) "1 tool call" else "${toolCalls.size} tool calls"
    val parts = mutableListOf(countLabel)
    val done = toolCalls.count { it.status == ToolCallStatus.DONE }
    val running = toolCalls.count { it.status == ToolCallStatus.RUNNING }
    val failed = toolCalls.count { it.status == ToolCallStatus.ERROR }
    val blocked = toolCalls.count { it.status == ToolCallStatus.DENIED }
    if (done > 0) parts.add("$done done")
    if (running > 0) parts.add("$running running")
    if (failed > 0) parts.add("$failed failed")
    if (blocked > 0) parts.add("$blocked blocked")
    return parts.joinToString(" · ")
}

/**
 * Removes a task summary tag that opens assistant text. The daemon strips it while streaming, but
 * messages saved by daemons that only did so on a tab's first turn still carry it.
 */
fun stripLeadingTaskSummaryTag(text: String): String {
    var idx = 0
    val len = text.length
    while (idx < len && text[idx].isWhitespace()) {
        idx++
    }
    if (idx >= len || text[idx] != '<') return text
    return LEADING_TASK_SUMMARY_TAG_RE.replaceFirst(text, "")
}

private fun cleanAssistantText(text: String): String =
    stripLeadingTaskSummaryTag(stripWorkDoneToken(text))

private fun buildLegacyAssistantDisplayBlocks(message: ChatMessage): List<AssistantDisplayBlock> {
    val blocks = mutableListOf<AssistantDisplayBlock>()
    if (message.toolCalls.isNotEmpty()) {
        blocks.add(AssistantDisplayBlock.ToolRunBlock(message.toolCalls))
    }
    val cleanMessageText = cleanAssistantText(message.text)
    if (cleanMessageText.isNotBlank()) {
        blocks.add(AssistantDisplayBlock.TextBlock(cleanMessageText))
    }
    return blocks
}

private fun appendDisplayTextBlock(blocks: MutableList<AssistantDisplayBlock>, raw: String) {
    val prev = blocks.lastOrNull() as? AssistantDisplayBlock.TextBlock
    if (prev != null) {
        val sep =
            when {
                prev.text.endsWith("\n\n") -> ""
                prev.text.endsWith("\n") -> "\n"
                else -> "\n\n"
            }
        blocks[blocks.lastIndex] = AssistantDisplayBlock.TextBlock(prev.text + sep + raw)
    } else {
        blocks.add(AssistantDisplayBlock.TextBlock(raw))
    }
}

private fun singlePlainTextBlockOrNull(message: ChatMessage): List<AssistantDisplayBlock>? {
    if (message.toolCalls.isNotEmpty() || message.segments.size != 1) return null
    val segment = message.segments[0]
    if (segment.type != MessageSegmentType.TEXT) return null
    val singleText = cleanAssistantText(segment.text.orEmpty())
    return if (singleText.isNotBlank()) listOf(AssistantDisplayBlock.TextBlock(singleText))
    else null
}

private fun flushPendingTools(
    pendingTools: MutableList<ToolCallItem>,
    blocks: MutableList<AssistantDisplayBlock>,
) {
    if (pendingTools.isNotEmpty()) {
        blocks.add(AssistantDisplayBlock.ToolRunBlock(pendingTools.toList()))
        pendingTools.clear()
    }
}

private fun appendUnseenTools(
    toolCalls: List<ToolCallItem>,
    seenToolIds: MutableSet<String>,
    pendingTools: MutableList<ToolCallItem>,
) {
    for (tc in toolCalls) {
        if (seenToolIds.add(tc.id)) {
            pendingTools.add(tc)
        }
    }
}

fun buildAssistantDisplayBlocks(message: ChatMessage): List<AssistantDisplayBlock> {
    if (message.segments.isEmpty()) {
        return buildLegacyAssistantDisplayBlocks(message)
    }
    singlePlainTextBlockOrNull(message)?.let {
        return it
    }

    val toolById =
        if (message.toolCalls.isEmpty()) emptyMap() else message.toolCalls.associateBy { it.id }
    val seenToolIds = LinkedHashSet<String>()
    val blocks = mutableListOf<AssistantDisplayBlock>()
    val pendingTools = mutableListOf<ToolCallItem>()

    for (seg in message.segments) {
        when (seg.type) {
            MessageSegmentType.TOOL -> {
                val tc = seg.toolCallId?.let { toolById[it] }
                if (tc != null && seenToolIds.add(tc.id)) {
                    pendingTools.add(tc)
                }
            }

            MessageSegmentType.TEXT -> {
                val text = cleanAssistantText(seg.text.orEmpty())
                if (text.isNotBlank()) {
                    flushPendingTools(pendingTools, blocks)
                    appendDisplayTextBlock(blocks, text)
                }
            }
        }
    }

    appendUnseenTools(message.toolCalls, seenToolIds, pendingTools)
    flushPendingTools(pendingTools, blocks)

    if (blocks.none { it is AssistantDisplayBlock.TextBlock }) {
        val cleanMessageText = cleanAssistantText(message.text)
        if (cleanMessageText.isNotBlank()) {
            appendDisplayTextBlock(blocks, cleanMessageText)
        }
    }
    return blocks
}

/**
 * Applies streaming text and/or thinking deltas to [msg] while minimizing allocations:
 * - Builds [ChatMessage.text] directly from `msg.text` + [textDelta] into a single pre-sized
 *   [StringBuilder].
 * - Reuses the exact `nextText` [String] reference inside a single `"text"` segment for pure-text
 *   messages so streaming does not allocate a duplicate full-response string copy.
 * - Replaces only the tail element via a single [ArrayList] copy for multi-segment messages.
 */
fun applyDeltaToMessage(
    msg: ChatMessage,
    textDelta: CharSequence?,
    thinkingDelta: CharSequence?,
): ChatMessage {
    val hasTextDelta = textDelta != null && textDelta.isNotEmpty()
    val hasThinkingDelta = thinkingDelta != null
    if (!hasTextDelta && !hasThinkingDelta) return msg

    val nextText =
        if (hasTextDelta) {
            if (msg.text.isEmpty()) {
                textDelta.toString()
            } else {
                StringBuilder(msg.text.length + textDelta.length)
                    .append(msg.text)
                    .append(textDelta)
                    .toString()
            }
        } else {
            msg.text
        }

    val nextThinking =
        when {
            !hasThinkingDelta -> msg.thinking
            msg.thinking.isNullOrEmpty() -> thinkingDelta.toString()
            thinkingDelta.isEmpty() -> msg.thinking
            else ->
                StringBuilder(msg.thinking.length + thinkingDelta.length)
                    .append(msg.thinking)
                    .append(thinkingDelta)
                    .toString()
        }

    val nextSegments =
        if (hasTextDelta) {
            appendTextDeltaToSegmentsInternal(
                segments = msg.segments,
                textDelta = textDelta,
                previousMessageText = msg.text,
                nextMessageText = nextText,
            )
        } else {
            msg.segments
        }

    return msg.copy(
        text = nextText,
        thinking = nextThinking,
        segments = nextSegments,
    )
}

private fun matchesFullMessageText(prevSegText: String?, previousMessageText: String?): Boolean {
    if (previousMessageText == null) return false
    if (prevSegText === previousMessageText) return true
    if (prevSegText == null) return previousMessageText.isEmpty()
    return prevSegText == previousMessageText
}

private fun appendToLastTextSegment(
    segments: List<MessageSegment>,
    last: MessageSegment,
    textDelta: CharSequence,
    previousMessageText: String?,
    nextMessageText: String?,
): List<MessageSegment> {
    if (
        segments.size == 1 &&
            nextMessageText != null &&
            matchesFullMessageText(last.text, previousMessageText)
    ) {
        return listOf(MessageSegment(type = MessageSegmentType.TEXT, text = nextMessageText))
    }
    val prevSegText = last.text
    val combined =
        if (prevSegText.isNullOrEmpty()) {
            textDelta.toString()
        } else {
            StringBuilder(prevSegText.length + textDelta.length)
                .append(prevSegText)
                .append(textDelta)
                .toString()
        }
    if (segments.size == 1) {
        return listOf(last.copy(text = combined))
    }
    val copy = ArrayList<MessageSegment>(segments)
    copy[copy.lastIndex] = last.copy(text = combined)
    return copy
}

private fun appendTextSegmentAfterNonText(
    segments: List<MessageSegment>,
    textDelta: CharSequence,
): List<MessageSegment> {
    var start = 0
    val len = textDelta.length
    while (start < len && (textDelta[start] == '\r' || textDelta[start] == '\n')) {
        start++
    }
    if (start >= len) return segments
    val chunk =
        if (start == 0) textDelta.toString() else textDelta.subSequence(start, len).toString()
    val copy = ArrayList<MessageSegment>(segments.size + 1)
    copy.addAll(segments)
    copy.add(MessageSegment(type = MessageSegmentType.TEXT, text = chunk))
    return copy
}

private fun appendTextDeltaToSegmentsInternal(
    segments: List<MessageSegment>,
    textDelta: CharSequence,
    previousMessageText: String?,
    nextMessageText: String?,
): List<MessageSegment> {
    if (textDelta.isEmpty()) return segments
    if (segments.isEmpty()) {
        val text = nextMessageText ?: textDelta.toString()
        return listOf(MessageSegment(type = MessageSegmentType.TEXT, text = text))
    }
    val last = segments[segments.lastIndex]
    return if (last.type == MessageSegmentType.TEXT) {
        appendToLastTextSegment(segments, last, textDelta, previousMessageText, nextMessageText)
    } else {
        appendTextSegmentAfterNonText(segments, textDelta)
    }
}

fun appendTextDeltaToSegments(
    segments: List<MessageSegment>,
    textDelta: String,
): List<MessageSegment> =
    appendTextDeltaToSegmentsInternal(
        segments = segments,
        textDelta = textDelta,
        previousMessageText = null,
        nextMessageText = null,
    )

fun appendToolToSegments(segments: List<MessageSegment>, toolCallId: String): List<MessageSegment> {
    if (segments.any { it.type == MessageSegmentType.TOOL && it.toolCallId == toolCallId }) {
        return segments
    }
    return segments + MessageSegment(type = MessageSegmentType.TOOL, toolCallId = toolCallId)
}

fun reconcileUpdatedMessageSegments(existing: ChatMessage?, incoming: ChatMessage): ChatMessage {
    if (incoming.segments.isNotEmpty() || existing == null || existing.segments.isEmpty()) {
        return incoming
    }
    val existingToolIds =
        existing.segments
            .filter { it.type == MessageSegmentType.TOOL }
            .mapNotNull { it.toolCallId }
            .toSet()
    val incomingToolIds = incoming.toolCalls.map { it.id }.toSet()
    if (existingToolIds != incomingToolIds) {
        return incoming
    }
    val existingText =
        existing.segments
            .filter { it.type == MessageSegmentType.TEXT }
            .joinToString("") { it.text.orEmpty() }
            .replace(WHITESPACE_RE, "")
    val incomingText = incoming.text.replace(WHITESPACE_RE, "")
    return if (existingText == incomingText) {
        incoming.copy(segments = existing.segments)
    } else {
        incoming
    }
}

fun summarizeTaskPromptForDisplay(raw: String, maxLen: Int = 160): String? {
    val cleaned = TASK_SUMMARY_WRAPPER_RE.replace(raw, "").trim()
    if (cleaned.isEmpty()) return null
    val withoutFences = CODE_FENCE_RE.replace(cleaned, " ").trim()
    val source = withoutFences.ifEmpty { CODE_FENCE_RE.replace(cleaned) { it.groupValues[1] } }
    val stripped = MARKDOWN_LINK_RE.replace(source, "$1").replace("`", "")
    val joined =
        stripped
            .lines()
            .map { MARKDOWN_LINE_PREFIX_RE.replace(it, "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    val single = WHITESPACE_RE.replace(joined, " ").trim()
    if (single.isEmpty()) return null
    if (single.length <= maxLen) return single
    var cut = single.take(maxLen - 1).trimEnd()
    val spaceIdx = cut.lastIndexOf(' ')
    if (spaceIdx >= ((maxLen - 1) * 0.65).toInt()) {
        cut = cut.substring(0, spaceIdx).trimEnd(' ', ',', ';', ':', '-')
    }
    return "$cut…"
}

fun resolveTabTaskSummary(tab: TabRecord, messages: List<ChatMessage>): String? {
    tab.taskSummary
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let {
            return it
        }
    for (msg in messages) {
        if (msg.role != MessageRole.USER) continue
        val trimmed = msg.text.trim()
        if (trimmed.isEmpty() || MODEL_SLASH_RE.containsMatchIn(trimmed)) continue
        summarizeTaskPromptForDisplay(trimmed)?.let {
            return it
        }
    }
    return tab.lastMessagePreview?.let(::stripWorkDoneToken)?.trim()?.takeIf { it.isNotEmpty() }
}

fun resolveTabLatestDetail(tab: TabRecord, taskSummary: String?): String? {
    val normalizedSummary = taskSummary?.trim().orEmpty()
    return when (tab.status) {
        TabStatus.WORKING -> tab.statusDetail?.trim()?.takeIf { it.isNotEmpty() }

        TabStatus.BLOCKED ->
            tab.statusDetail?.trim()?.takeIf { it.isNotEmpty() } ?: "Waiting for approval"

        TabStatus.ERROR ->
            tab.statusDetail?.trim()?.takeIf { it.isNotEmpty() } ?: "Last turn failed"

        TabStatus.IDLE,
        TabStatus.DONE ->
            tab.lastMessagePreview?.let(::stripWorkDoneToken)?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(normalizedSummary, ignoreCase = true)
            }
    }
}
