package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.copyableText
import com.appevol.agentsterm.data.formatAttachmentCount
import com.appevol.agentsterm.data.isCommitted
import com.appevol.agentsterm.data.previewText
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.themedCorner

/**
 * Signal-style full-screen dimmed overlay presenting an elevated preview of the long-pressed
 * message above a floating action menu card.
 */
@Composable
internal fun ChatMessageActionOverlay(
    message: ChatMessage,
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
        CompositionLocalProvider(
            LocalClipboard provides parentClipboard,
            LocalMessageTimeFormatter provides parentTimeFormatter,
        ) {
            ChatMessageActionOverlayContent(
                message = message,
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
    agentLabel: String,
    isShellTab: Boolean,
    callbacks: MessageActionOverlayCallbacks,
    modifier: Modifier = Modifier,
) {
    val isUser = message.role == MessageRole.USER
    val horizontalAlign = if (isUser) Alignment.End else Alignment.Start
    val scrimInteraction = remember { MutableInteractionSource() }
    val menuDescription = stringResource(R.string.message_action_menu_description)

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
                    .background(Color.Black.copy(alpha = 0.56f))
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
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
                    .padding(horizontal = 16.dp, vertical = 20.dp),
            horizontalAlignment = horizontalAlign,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MessageActionPreviewCard(
                message = message,
                agentLabel = agentLabel,
                isUser = isUser,
            )
            MessageActionMenuCard(
                message = message,
                isShellTab = isShellTab,
                callbacks = callbacks,
            )
        }
    }
}

@Composable
private fun MessageActionPreviewCard(
    message: ChatMessage,
    agentLabel: String,
    isUser: Boolean,
) {
    val containerColor =
        if (isUser) MaterialTheme.colorScheme.primaryContainer
        else AppTheme.surfaces.floatingContainer
    val contentColor =
        if (isUser) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurface
    val secondaryColor = contentColor.copy(alpha = 0.72f)
    val senderName = if (isUser) stringResource(R.string.reply_sender_you) else agentLabel
    val bodyText = message.copyableText().ifBlank { message.previewText() }
    val timeFormatter = LocalMessageTimeFormatter.current ?: rememberMessageTimeFormatter()
    val timestampMs =
        if (isUser) resolveUserMessageTimestampMs(message)
        else resolveAssistantMessageTimestampMs(message)
    val timeLabel = remember(timestampMs, timeFormatter) { timeFormatter.format(timestampMs) }

    Surface(
        shape = themedCorner(20.dp),
        color = containerColor,
        contentColor = contentColor,
        shadowElevation = 10.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        modifier =
            Modifier.widthIn(min = 200.dp, max = 360.dp)
                .heightIn(max = 260.dp)
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("message_action_preview_card"),
    ) {
        Column(
            modifier =
                Modifier.verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = senderName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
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
            message.replyTo?.let { reply ->
                val replySender =
                    if (reply.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
                    else agentLabel
                Surface(
                    shape = themedCorner(10.dp),
                    color = contentColor.copy(alpha = 0.08f),
                ) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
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
                        Column(modifier = Modifier.weight(1f)) {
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
            if (bodyText.isNotEmpty()) {
                Text(
                    text = bodyText,
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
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
            if (timeLabel != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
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

@Composable
private fun MessageActionMenuCard(
    message: ChatMessage,
    isShellTab: Boolean,
    callbacks: MessageActionOverlayCallbacks,
) {
    val canReply = !isShellTab && message.isCommitted
    val canCopyOrForward = message.copyableText().isNotBlank()
    val canSelectText = hasSelectableText(message)
    val canMultiSelect = message.isCommitted || canCopyOrForward
    val canPin = message.isCommitted

    Surface(
        shape = themedCorner(18.dp),
        color = AppTheme.surfaces.floatingContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 12.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            Modifier.widthIn(min = 216.dp, max = 264.dp)
                .pointerInput(Unit) { detectTapGestures {} }
                .testTag("message_action_menu"),
    ) {
        Column(modifier = Modifier.padding(vertical = 6.dp)) {
            if (canReply) {
                MessageActionMenuItem(
                    icon = AppIcons.Reply,
                    label = stringResource(R.string.message_action_reply),
                    testTag = "message_action_reply",
                    onClick = { callbacks.onReply(message) },
                )
            }
            if (canCopyOrForward) {
                MessageActionMenuItem(
                    icon = AppIcons.Forward,
                    label = stringResource(R.string.message_action_forward),
                    testTag = "message_action_forward",
                    onClick = { callbacks.onForward(message) },
                )
                MessageActionMenuItem(
                    icon = AppIcons.ContentCopy,
                    label = stringResource(R.string.message_action_copy),
                    testTag = "message_action_copy",
                    onClick = { callbacks.onCopy(message) },
                )
            }
            if (canSelectText) {
                MessageActionMenuItem(
                    icon = AppIcons.SelectAll,
                    label = stringResource(R.string.message_action_select_text),
                    testTag = "message_action_select_text",
                    onClick = { callbacks.onSelectText(message) },
                )
            }
            if (canMultiSelect) {
                MessageActionMenuItem(
                    icon = AppIcons.CheckCircleOutline,
                    label = stringResource(R.string.message_action_select),
                    testTag = "message_action_select",
                    onClick = { callbacks.onEnterMultiSelect(message) },
                )
            }
            MessageActionMenuItem(
                icon = AppIcons.InfoOutline,
                label = stringResource(R.string.message_action_info),
                testTag = "message_action_info",
                onClick = { callbacks.onInfo(message) },
            )
            if (canPin) {
                MessageActionMenuItem(
                    icon = if (message.pinned) AppIcons.PushPin else AppIcons.PushPinOutlined,
                    label =
                        stringResource(
                            if (message.pinned) R.string.message_action_unpin
                            else R.string.message_action_pin,
                        ),
                    testTag = "message_action_pin",
                    onClick = { callbacks.onTogglePin(message) },
                )
            }
        }
    }
}

@Composable
private fun MessageActionMenuItem(
    icon: ImageVector,
    label: String,
    testTag: String,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .defaultMinSize(minHeight = 46.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = 18.dp, vertical = 10.dp)
                .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
