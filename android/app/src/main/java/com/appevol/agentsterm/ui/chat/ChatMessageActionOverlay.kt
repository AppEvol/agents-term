package com.appevol.agentsterm.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.copyableText
import com.appevol.agentsterm.data.formatAttachmentCount
import com.appevol.agentsterm.data.isCommitted
import com.appevol.agentsterm.data.previewText
import com.appevol.agentsterm.ui.agentIcon
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.MarkdownText
import com.appevol.agentsterm.ui.theme.ThemedFloatingPanel
import com.appevol.agentsterm.ui.theme.themedCorner

/** How dark the overlay makes the chat behind it. */
private const val SCRIM_ALPHA = 0.76f

/** The overlay starts a little small and grows into place. */
private const val ENTER_START_SCALE = 0.94f
private const val ENTER_MILLIS = 160

/**
 * The preview shows the start of a long message, not all of it: it is there to say which message
 * the actions are for, and "Select text" opens the whole of it.
 */
private const val PREVIEW_MAX_CHARS = 2400

private val PreviewMaxHeight = 248.dp
private val PreviewFadeEdge = 28.dp
private val MenuWidth = 252.dp

/**
 * A full-screen dimmed overlay for a long-pressed message: the message itself, drawn the way the
 * chat draws it, above a menu of the actions it takes.
 */
@Composable
internal fun ChatMessageActionOverlay(
    message: ChatMessage,
    agent: AgentKind,
    agentLabel: String,
    isShellTab: Boolean,
    callbacks: MessageActionOverlayCallbacks,
) {
    val parentClipboard = LocalClipboard.current
    val parentTimeFormatter = LocalMessageTimeFormatter.current
    Dialog(
        onDismissRequest = callbacks.onDismiss,
        properties =
            DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = true,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        // The overlay paints its own scrim, so the dialog's window must not dim the chat as well.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(0f) }
        CompositionLocalProvider(
            LocalClipboard provides parentClipboard,
            LocalMessageTimeFormatter provides parentTimeFormatter,
        ) {
            ChatMessageActionOverlayContent(
                message = message,
                agent = agent,
                agentLabel = agentLabel,
                isShellTab = isShellTab,
                callbacks = callbacks,
            )
        }
    }
}

@Composable
internal fun ChatMessageActionOverlayContent(
    message: ChatMessage,
    agent: AgentKind,
    agentLabel: String,
    isShellTab: Boolean,
    callbacks: MessageActionOverlayCallbacks,
    modifier: Modifier = Modifier,
) {
    val isUser = message.role == MessageRole.USER
    val scrimInteraction = remember { MutableInteractionSource() }
    val menuDescription = stringResource(R.string.message_action_menu_description)
    val dismissDescription = stringResource(CoreUiR.string.action_close)
    val appear = remember { Animatable(0f) }
    LaunchedEffect(appear) {
        appear.animateTo(1f, tween(ENTER_MILLIS, easing = FastOutSlowInEasing))
    }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .semantics { contentDescription = menuDescription }
                .testTag("chat_message_action_overlay"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .drawBehind { drawRect(Color.Black, alpha = SCRIM_ALPHA * appear.value) }
                    .semantics { contentDescription = dismissDescription }
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        onClickLabel = dismissDescription,
                        onClick = callbacks.onDismiss,
                    ),
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 20.dp)
                    .graphicsLayer {
                        val progress = appear.value
                        val scale = ENTER_START_SCALE + (1f - ENTER_START_SCALE) * progress
                        alpha = progress
                        scaleX = scale
                        scaleY = scale
                        // Grow from the side of the screen the message is on.
                        transformOrigin = TransformOrigin(if (isUser) 1f else 0f, 0.5f)
                    },
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isUser) {
                UserMessagePreview(message = message, agentLabel = agentLabel)
            } else {
                AssistantMessagePreview(message = message, agent = agent, agentLabel = agentLabel)
            }
            MessageActionMenuCard(
                message = message,
                isShellTab = isShellTab,
                callbacks = callbacks,
            )
        }
    }
}

/** The start of [text] that the preview draws: whole lines, up to [PREVIEW_MAX_CHARS]. */
internal fun messagePreviewSource(text: String): String {
    if (text.length <= PREVIEW_MAX_CHARS) return text
    val lineEnd = text.lastIndexOf('\n', PREVIEW_MAX_CHARS)
    var cut = if (lineEnd >= PREVIEW_MAX_CHARS / 2) lineEnd else PREVIEW_MAX_CHARS
    if (Character.isHighSurrogate(text[cut - 1])) cut--
    return text.substring(0, cut).trimEnd() + "\n\n…"
}

/**
 * Fades out the top and bottom of a scrolling viewport while there is more content that way, so a
 * clipped message reads as "continues" and not as cut off.
 */
private fun Modifier.fadingScrollEdges(state: ScrollState, edge: Dp): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}
    .drawWithContent {
        drawContent()
        val edgePx = edge.toPx().coerceAtMost(size.height / 2)
        if (state.canScrollBackward) {
            drawRect(
                brush =
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black),
                        startY = 0f,
                        endY = edgePx,
                    ),
                blendMode = BlendMode.DstIn,
            )
        }
        if (state.canScrollForward) {
            drawRect(
                brush =
                    Brush.verticalGradient(
                        colors = listOf(Color.Black, Color.Transparent),
                        startY = size.height - edgePx,
                        endY = size.height,
                    ),
                blendMode = BlendMode.DstIn,
            )
        }
    }

@Composable
private fun messagePreviewTimeLabel(message: ChatMessage, isUser: Boolean): String? {
    val timeFormatter = LocalMessageTimeFormatter.current ?: rememberMessageTimeFormatter()
    val timestampMs =
        if (isUser) resolveUserMessageTimestampMs(message)
        else resolveAssistantMessageTimestampMs(message)
    return remember(timestampMs, timeFormatter) { timeFormatter.format(timestampMs) }
}

/** An assistant message as a card: who and when on top, the rendered Markdown under it. */
@Composable
private fun AssistantMessagePreview(
    message: ChatMessage,
    agent: AgentKind,
    agentLabel: String,
) {
    val timeLabel = messagePreviewTimeLabel(message, isUser = false)
    val markdown = remember(message.text) { messagePreviewSource(message.text) }
    val fallbackText =
        if (markdown.isBlank()) message.copyableText().ifBlank { message.previewText() } else ""
    val scroll = rememberScrollState()

    ThemedFloatingPanel(
        modifier =
            Modifier.fillMaxWidth()
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("message_action_preview_card"),
    ) {
        Column {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.size(26.dp),
                ) {
                    Icon(
                        imageVector = agentIcon(agent),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(5.dp),
                    )
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = agentLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (message.pinned) {
                        Icon(
                            imageVector = AppIcons.PushPin,
                            contentDescription = stringResource(R.string.pinned_indicator),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
                if (timeLabel != null) {
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(max = PreviewMaxHeight)
                        .fadingScrollEdges(scroll, PreviewFadeEdge)
                        .verticalScroll(scroll)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                if (markdown.isNotBlank()) {
                    MarkdownText(markdown = markdown)
                } else {
                    Text(
                        text = fallbackText,
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** One of the user's own messages, as the bubble the chat draws it in. */
@Composable
private fun UserMessagePreview(message: ChatMessage, agentLabel: String) {
    val contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    val secondaryColor = contentColor.copy(alpha = 0.72f)
    val timeLabel = messagePreviewTimeLabel(message, isUser = true)
    val bodyText =
        remember(message) {
            messagePreviewSource(message.copyableText().ifBlank { message.previewText() })
        }
    val scroll = rememberScrollState()

    Surface(
        shape = themedCorner(20.dp, 20.dp, 6.dp, 20.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = contentColor,
        shadowElevation = 8.dp,
        modifier =
            Modifier.widthIn(min = 96.dp, max = 320.dp)
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("message_action_preview_card"),
    ) {
        Column(
            modifier =
                Modifier.heightIn(max = PreviewMaxHeight)
                    .fadingScrollEdges(scroll, PreviewFadeEdge)
                    .verticalScroll(scroll)
                    .padding(start = 15.dp, end = 15.dp, top = 10.dp, bottom = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            message.replyTo?.let { reply ->
                MessagePreviewReplyQuote(
                    reply = reply,
                    agentLabel = agentLabel,
                    contentColor = contentColor,
                )
            }
            if (bodyText.isNotEmpty()) {
                Text(
                    text = bodyText,
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                    color = contentColor,
                )
            }
            if (message.attachments.isNotEmpty() && message.text.isNotBlank()) {
                Text(
                    text = formatAttachmentCount(message.attachments.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryColor,
                )
            }
            if (message.pinned || timeLabel != null) {
                Row(
                    modifier = Modifier.align(Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (message.pinned) {
                        Icon(
                            imageVector = AppIcons.PushPin,
                            contentDescription = stringResource(R.string.pinned_indicator),
                            tint = secondaryColor,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                    if (timeLabel != null) {
                        Text(
                            text = timeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryColor,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MessagePreviewReplyQuote(
    reply: MessageReplyRef,
    agentLabel: String,
    contentColor: Color,
) {
    val secondaryColor = contentColor.copy(alpha = 0.72f)
    val replySender =
        if (reply.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    Surface(
        shape = themedCorner(10.dp),
        color = contentColor.copy(alpha = 0.08f),
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier.width(2.5.dp)
                        .height(24.dp)
                        .clip(themedCorner(2.dp))
                        .background(MaterialTheme.colorScheme.primary),
            )
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = replySender,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = reply.preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** One action of the menu: what it shows and what it does. */
private class MessageAction(
    val icon: ImageVector,
    val label: String,
    val testTag: String,
    val onClick: () -> Unit,
)

/**
 * The actions for [message]. The ones used most (reply, copy, forward, pin) are a row of buttons
 * across the top, and the rest are a list under them.
 */
@Composable
private fun MessageActionMenuCard(
    message: ChatMessage,
    isShellTab: Boolean,
    callbacks: MessageActionOverlayCallbacks,
) {
    val canReply = !isShellTab && message.isCommitted
    val canEdit =
        !isShellTab &&
            message.role == MessageRole.USER &&
            message.isCommitted &&
            callbacks.onEdit != null
    val canCopyOrForward = message.copyableText().isNotBlank()
    val canSelectText = hasSelectableText(message)
    val canMultiSelect = message.isCommitted || canCopyOrForward
    val canPin = message.isCommitted

    val quickActions =
        listOfNotNull(
            if (canReply) {
                MessageAction(
                    icon = AppIcons.Reply,
                    label = stringResource(R.string.message_action_reply),
                    testTag = "message_action_reply",
                    onClick = { callbacks.onReply(message) },
                )
            } else {
                null
            },
            if (canCopyOrForward) {
                MessageAction(
                    icon = AppIcons.ContentCopy,
                    label = stringResource(R.string.message_action_copy),
                    testTag = "message_action_copy",
                    onClick = { callbacks.onCopy(message) },
                )
            } else {
                null
            },
            if (canCopyOrForward) {
                MessageAction(
                    icon = AppIcons.Forward,
                    label = stringResource(R.string.message_action_forward),
                    testTag = "message_action_forward",
                    onClick = { callbacks.onForward(message) },
                )
            } else {
                null
            },
            if (canPin) {
                MessageAction(
                    icon = if (message.pinned) AppIcons.PushPin else AppIcons.PushPinOutlined,
                    label =
                        stringResource(
                            if (message.pinned) R.string.message_action_unpin
                            else R.string.message_action_pin,
                        ),
                    testTag = "message_action_pin",
                    onClick = { callbacks.onTogglePin(message) },
                )
            } else {
                null
            },
        )
    val listActions =
        listOfNotNull(
            if (canEdit) {
                val onEdit = requireNotNull(callbacks.onEdit)
                MessageAction(
                    icon = Icons.Rounded.Edit,
                    label = stringResource(R.string.message_action_edit),
                    testTag = "message_action_edit",
                    onClick = { onEdit(message) },
                )
            } else {
                null
            },
            if (canSelectText) {
                MessageAction(
                    icon = AppIcons.SelectAll,
                    label = stringResource(R.string.message_action_select_text),
                    testTag = "message_action_select_text",
                    onClick = { callbacks.onSelectText(message) },
                )
            } else {
                null
            },
            if (canMultiSelect) {
                MessageAction(
                    icon = AppIcons.CheckCircleOutline,
                    label = stringResource(R.string.message_action_select),
                    testTag = "message_action_select",
                    onClick = { callbacks.onEnterMultiSelect(message) },
                )
            } else {
                null
            },
            MessageAction(
                icon = AppIcons.InfoOutline,
                label = stringResource(R.string.message_action_info),
                testTag = "message_action_info",
                onClick = { callbacks.onInfo(message) },
            ),
        )
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)

    ThemedFloatingPanel(
        modifier =
            Modifier.width(MenuWidth)
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("message_action_menu"),
    ) {
        Column {
            if (quickActions.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    quickActions.forEachIndexed { index, action ->
                        if (index > 0) VerticalDivider(color = dividerColor)
                        MessageQuickAction(action = action, modifier = Modifier.weight(1f))
                    }
                }
                HorizontalDivider(color = dividerColor)
            }
            listActions.forEachIndexed { index, action ->
                if (index > 0) {
                    HorizontalDivider(
                        color = dividerColor,
                        modifier = Modifier.padding(start = 50.dp),
                    )
                }
                MessageActionMenuItem(action = action)
            }
        }
    }
}

/** A button of the menu's top row: an icon over a short label. */
@Composable
private fun MessageQuickAction(action: MessageAction, modifier: Modifier = Modifier) {
    Column(
        modifier =
            modifier
                .fillMaxHeight()
                .clickable(role = Role.Button, onClick = action.onClick)
                .padding(horizontal = 4.dp, vertical = 11.dp)
                .testTag(action.testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
    ) {
        Icon(
            imageVector = action.icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = action.label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MessageActionMenuItem(action: MessageAction) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .defaultMinSize(minHeight = 46.dp)
                .clickable(role = Role.Button, onClick = action.onClick)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag(action.testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = action.icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = action.label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
