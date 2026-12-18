package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.MarkdownBlocks
import com.appevol.agentsterm.ui.markdown.MarkdownSelectionContainer
import com.appevol.agentsterm.ui.markdown.MarkdownStyle
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.rememberParsedMarkdownBlocks
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One selectable text segment inside [ChatMessageSelectionTarget]. */
@Immutable
internal data class ChatMessageSelectionSegment(
    val markdown: String,
    val cachedBlocks: List<MdBlock>? = null,
)

/** Frozen snapshot of a message opened in [ChatMessageSelectionSheet]. */
@Immutable
internal data class ChatMessageSelectionTarget(
    val message: ChatMessage,
    val segments: List<ChatMessageSelectionSegment>,
) {
    val copyAllText: String
        get() =
            message.text.takeIf { it.isNotBlank() } ?: segments.joinToString("\n\n") { it.markdown }
}

internal fun hasSelectableText(message: ChatMessage): Boolean {
    if (message.text.isNotBlank()) return true
    if (message.role == MessageRole.ASSISTANT) {
        return buildAssistantDisplayBlocks(message).any {
            it is AssistantDisplayBlock.TextBlock && it.text.isNotBlank()
        }
    }
    return false
}

internal fun buildSelectionSheetTarget(
    message: ChatMessage,
    blocksLookup: ChatSelectionBlocksLookup? = null,
): ChatMessageSelectionTarget {
    if (message.role == MessageRole.USER) {
        val segments =
            if (message.text.isNotBlank()) {
                listOf(ChatMessageSelectionSegment(markdown = message.text))
            } else {
                emptyList()
            }
        return ChatMessageSelectionTarget(message = message, segments = segments)
    }
    val displayBlocks =
        blocksLookup?.peekDisplayBlocks(message) ?: buildAssistantDisplayBlocks(message)
    val segments = ArrayList<ChatMessageSelectionSegment>(displayBlocks.size)
    displayBlocks.forEachIndexed { blockIndex, block ->
        if (block is AssistantDisplayBlock.TextBlock && block.text.isNotBlank()) {
            val cached = blocksLookup?.peekCommittedTextBlocks(message, blockIndex, block.text)
            segments.add(
                ChatMessageSelectionSegment(
                    markdown = block.text,
                    cachedBlocks = cached,
                ),
            )
        }
    }
    return ChatMessageSelectionTarget(message = message, segments = segments)
}

/**
 * Resolves the visible [ChatFeedItem] under [localY] (in the `LazyColumn`'s local coordinates),
 * accounting for `viewportStartOffset` (`-beforeContentPadding`) and leading header items.
 */
internal fun findFeedItemAtY(
    layoutInfo: LazyListLayoutInfo,
    localY: Float,
    headerItemCount: Int,
    feedItems: List<ChatFeedItem>,
): ChatFeedItem? {
    val contentY = localY + layoutInfo.viewportStartOffset
    val visibleItems = layoutInfo.visibleItemsInfo
    for (i in visibleItems.indices) {
        val info = visibleItems[i]
        val start = info.offset.toFloat()
        val end = (info.offset + info.size).toFloat()
        if (contentY >= start && contentY < end) {
            val feedIndex = info.index - headerItemCount
            val byIndex = feedItems.getOrNull(feedIndex)
            if (byIndex != null && byIndex.key == info.key) {
                return byIndex
            }
            return feedItems.firstOrNull { it.key == info.key }
        }
    }
    return null
}

internal fun resolveSelectableMessage(
    hitItem: ChatFeedItem,
    feedSnapshot: ChatFeedSnapshot,
): ChatMessage? {
    val messageId = hitItem.selectableMessageId ?: return null
    return resolveMessageById(hitItem, messageId, feedSnapshot)
}

internal fun resolveActionMessage(
    hitItem: ChatFeedItem,
    feedSnapshot: ChatFeedSnapshot,
): ChatMessage? {
    val messageId = hitItem.actionMessageId ?: return null
    return resolveMessageById(hitItem, messageId, feedSnapshot)
}

private fun resolveMessageById(
    hitItem: ChatFeedItem,
    messageId: String,
    feedSnapshot: ChatFeedSnapshot,
): ChatMessage? {
    val latest = feedSnapshot.messages.lastOrNull { it.id == messageId }
    if (latest != null) return latest
    if (hitItem is ChatFeedItem.UserMessage) {
        val mutId = hitItem.clientMutationId?.takeIf { it.isNotBlank() }
        if (mutId != null) {
            feedSnapshot.messages
                .lastOrNull {
                    it.clientMutationId == mutId || mutId in it.mergedClientMutationIds
                }
                ?.let {
                    return it
                }
            feedSnapshot.pendingOutgoing
                .lastOrNull { it.clientMutationId == mutId }
                ?.let {
                    return it.toOptimisticChatMessage()
                }
        }
        return hitItem.message
    }
    return null
}

/**
 * Single `LazyColumn`-level long-press detector that opens the message action overlay for the hit
 * message without installing per-item pointer modifiers or registering selection controllers during
 * scrolling.
 *
 * Keyed solely on [listState] so streaming updates and recompositions never cancel or restart the
 * active gesture detector; dynamic feed/message state is read atomically via
 * [feedSnapshotProvider].
 */
internal fun Modifier.chatFeedLongPressToSelect(
    listState: LazyListState,
    headerItemCountProvider: () -> Int,
    feedSnapshotProvider: () -> ChatFeedSnapshot,
    onLongPressMessage: (ChatMessage) -> Unit,
    isEnabledProvider: () -> Boolean = { true },
): Modifier =
    pointerInput(listState) {
        detectChatFeedLongPress(
            isEnabled = isEnabledProvider,
            isScrollInProgress = { listState.isScrollInProgress },
            resolveHitItem = { offset ->
                findFeedItemAtY(
                    layoutInfo = listState.layoutInfo,
                    localY = offset.y,
                    headerItemCount = headerItemCountProvider(),
                    feedItems = feedSnapshotProvider().items,
                )
            },
            onLongPress = { hitItem ->
                val message = resolveActionMessage(hitItem, feedSnapshotProvider())
                if (message != null) {
                    onLongPressMessage(message)
                    true
                } else {
                    false
                }
            },
        )
    }

private suspend fun PointerInputScope.detectChatFeedLongPress(
    isEnabled: () -> Boolean,
    isScrollInProgress: () -> Boolean,
    resolveHitItem: (Offset) -> ChatFeedItem?,
    onLongPress: (ChatFeedItem) -> Boolean,
) {
    awaitEachGesture {
        // Use requireUnconsumed = false so a long-press starting on a Markdown LinkAnnotation
        // (whose clickable consumes Down in Main pass) still opens message actions, while ignoring
        // touches that brake an active fling.
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
        if (!isEnabled() || isScrollInProgress()) return@awaitEachGesture
        val hitItem = resolveHitItem(down.position) ?: return@awaitEachGesture
        if (hitItem.actionMessageId == null) return@awaitEachGesture

        val cancelled = awaitLongPressCancellation(down)
        if (!cancelled && isEnabled() && onLongPress(hitItem)) {
            consumeUntilAllPointersUp()
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitLongPressCancellation(
    down: PointerInputChange,
): Boolean {
    val slop = viewConfiguration.touchSlop
    val slopSquared = slop * slop
    val result =
        withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.changes.size > 1) return@withTimeoutOrNull true
                val change =
                    event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                if (!change.pressed || change.isConsumed) {
                    return@withTimeoutOrNull true
                }
                if ((change.position - down.position).getDistanceSquared() > slopSquared) {
                    return@withTimeoutOrNull true
                }
            }
        }
    return result == true
}

private suspend fun AwaitPointerEventScope.consumeUntilAllPointersUp() {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        for (change in event.changes) {
            change.consume()
        }
        if (event.changes.none { it.pressed }) break
    }
}

/**
 * On-demand modal bottom sheet providing full [MarkdownSelectionContainer] text selection for a
 * single chat message, keeping the scrolling chat `LazyColumn` completely free of selection
 * registration overhead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatMessageSelectionSheet(
    target: ChatMessageSelectionTarget,
    markdownStyle: MarkdownStyle,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // ModalBottomSheet creates a separate Dialog ComposeView whose ProvideAndroidCompositionLocals
    // overrides LocalClipboard; forward the caller's clipboard so custom/wrapped clipboards work.
    val parentClipboard = LocalClipboard.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        CompositionLocalProvider(LocalClipboard provides parentClipboard) {
            ChatMessageSelectionSheetContent(
                target = target,
                markdownStyle = markdownStyle,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
internal fun ChatMessageSelectionSheetContent(
    target: ChatMessageSelectionTarget,
    markdownStyle: MarkdownStyle,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyLabel = stringResource(R.string.select_text_sheet_title)
    var copiedAll by remember(target.message.id) { mutableStateOf(false) }

    if (copiedAll) {
        LaunchedEffect(copiedAll) {
            delay(1800)
            copiedAll = false
        }
    }

    Column(
        modifier =
            Modifier.fillMaxWidth().navigationBarsPadding().testTag("chat_message_selection_sheet"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.select_text_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            ThemedOutlinedButton(
                onClick = {
                    val textToCopy = target.copyAllText
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText(copyLabel, textToCopy)),
                        )
                    }
                    copiedAll = true
                },
                shape = themedCorner(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.height(34.dp).testTag("select_text_copy_all_button"),
            ) {
                Icon(
                    imageVector = if (copiedAll) Icons.Rounded.Check else AppIcons.ContentCopy,
                    contentDescription = null,
                    tint = if (copiedAll) AppTheme.colors.success else LocalContentColor.current,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.size(5.dp))
                Text(
                    text =
                        stringResource(
                            if (copiedAll) R.string.select_text_copied
                            else R.string.action_copy_all,
                        ),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("select_text_done_button"),
            ) {
                Text(
                    text = stringResource(R.string.action_done),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(top = 12.dp),
        )

        val bodyScrollState = rememberScrollState()
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalFadingEdges(bodyScrollState)
                    .verticalScroll(bodyScrollState)
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .testTag("select_text_sheet_body"),
        ) {
            MarkdownSelectionContainer {
                if (target.message.role == MessageRole.USER) {
                    Text(
                        text = target.copyAllText,
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        target.segments.forEachIndexed { index, segment ->
                            key(index) {
                                SelectableMarkdownSegment(
                                    segment = segment,
                                    markdownStyle = markdownStyle,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectableMarkdownSegment(
    segment: ChatMessageSelectionSegment,
    markdownStyle: MarkdownStyle,
) {
    val blocks =
        segment.cachedBlocks
            ?: rememberParsedMarkdownBlocks(
                markdown = segment.markdown,
                isStreaming = false,
            )
    if (blocks.isEmpty()) {
        Text(
            text = segment.markdown,
            style = markdownStyle.body,
            color = markdownStyle.textColor,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        MarkdownBlocks(
            blocks = blocks,
            style = markdownStyle,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
