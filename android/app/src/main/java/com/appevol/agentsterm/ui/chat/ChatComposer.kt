package com.appevol.agentsterm.ui.chat

import android.Manifest
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.formatAttachmentCount
import com.appevol.agentsterm.data.isPreviewableImage
import com.appevol.agentsterm.skills.ActiveSkillsRow
import com.appevol.agentsterm.skills.ComposerPlusButton
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.skills.QueuedSkillBadges
import com.appevol.agentsterm.skills.SlashSkillSuggestions
import com.appevol.agentsterm.skills.matchSlashSkills
import com.appevol.agentsterm.skills.slashSkillQuery
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class ShellComposerMode {
    QUEUE,
    STDIN,
}

/** Notes context option surfaced in the composer `+` menu on agent tabs. */
@Immutable
internal data class ComposerNotes(
    val attachedCount: Int,
    val onOpenNotesPicker: () -> Unit,
)

internal val LocalComposerNotes = staticCompositionLocalOf<ComposerNotes?> { null }

@Immutable
internal data class ChatComposerState(
    val tabId: String,
    val placeholder: String,
    val isWorking: Boolean,
    val isConnected: Boolean,
    val statusDetail: String?,
    val queuedMessages: List<QueuedMessage> = emptyList(),
    val pendingQueuedMessages: List<PendingOutgoingMessage> = emptyList(),
    val modelLabel: String? = null,
    val hasCustomModel: Boolean = false,
    val showShellStdinControls: Boolean = false,
    val shellComposerMode: ShellComposerMode = ShellComposerMode.QUEUE,
    val replyTarget: MessageReplyRef? = null,
    val replyAgentLabel: String = "",
)

@Immutable
internal data class ChatComposerActions(
    val onOpenModelPicker: (() -> Unit)? = null,
    val onSelectShellMode: (ShellComposerMode) -> Unit = {},
    val onSendEof: () -> Unit = {},
    val onSend: () -> Unit = {},
    val onForceInterrupt: (String?) -> Unit = {},
    val onRemoveQueuedMessage: (String) -> Unit = {},
    val onRetryPendingOutgoing: (String) -> Unit = {},
    val onDismissPendingOutgoing: (String) -> Unit = {},
    val onClearReplyTarget: () -> Unit = {},
)

/**
 * The composer's text field. It is built on the state-based text field because that is the one that
 * can receive images pasted from the clipboard or inserted by the keyboard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComposerTextField(
    draft: TextFieldState,
    keyboard: ComposerKeyboard,
    placeholder: String,
    onImages: ((List<Uri>) -> Unit)?,
    modifier: Modifier = Modifier,
    contentStartPadding: Dp = 6.dp,
) {
    // Key the text field on its TextFieldState and ComposerKeyboard so switching, creating, or
    // closing a tab disposes the old IME input session cleanly. Reusing a focused BasicTextField
    // across states while a bottom sheet or popup holds window focus leaves Compose 1.8's input
    // session bound to the previous tab's state, causing typed text on the new tab to disappear
    // into the old draft.
    key(draft, keyboard) {
        val interactionSource = remember { MutableInteractionSource() }
        val colors =
            TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            )
        val currentOnImages by rememberUpdatedState(onImages)
        val imageModifier =
            if (onImages != null) {
                Modifier.receiveImages { uris -> currentOnImages?.invoke(uris) }
            } else {
                Modifier
            }
        BasicTextField(
            state = draft,
            textStyle =
                keyboard.textStyle(
                    LocalTextStyle.current.merge(color = MaterialTheme.colorScheme.onSurface),
                ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = keyboard.keyboardOptions,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
            interactionSource = interactionSource,
            decorator = { innerTextField ->
                TextFieldDefaults.DecorationBox(
                    value = draft.text.toString(),
                    innerTextField = innerTextField,
                    enabled = true,
                    singleLine = false,
                    visualTransformation = VisualTransformation.None,
                    interactionSource = interactionSource,
                    placeholder = {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = colors,
                    contentPadding =
                        PaddingValues(
                            start = contentStartPadding,
                            top = 8.dp,
                            end = 6.dp,
                            bottom = 8.dp,
                        ),
                )
            },
            modifier =
                modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .then(imageModifier)
                    .testTag("composer_input"),
        )
    }
}

/** What the queue shows for a message: its text, with the number of attachments it carries. */
internal fun queuedMessageLabel(item: QueuedMessage): String {
    if (item.attachments.isEmpty()) return item.text
    val summary = formatAttachmentCount(item.attachments)
    return if (item.text.isBlank()) summary else "${item.text} ($summary)"
}

private const val QUEUED_TRAY_COLLAPSED_LIMIT = 3
private val QueuedTrayCollapsedMaxHeight = 160.dp
private val QueuedTrayExpandedMaxHeight = 260.dp
private val QueuedTrayScrollFadeHeight = 16.dp
private val QueuedTrayScrollbarWidth = 3.dp

@Composable
private fun QueuedMessagesTray(
    tabId: String,
    queuedMessages: List<QueuedMessage>,
    pendingQueuedMessages: List<PendingOutgoingMessage>,
    isWorking: Boolean,
    onRemove: (String) -> Unit,
    onRetryPending: (String) -> Unit,
    onDismissPending: (String) -> Unit,
) {
    val totalCount = queuedMessages.size + pendingQueuedMessages.size
    val canCollapse = totalCount > QUEUED_TRAY_COLLAPSED_LIMIT
    var expanded by remember(tabId) { mutableStateOf(false) }
    LaunchedEffect(canCollapse) {
        if (!canCollapse) {
            expanded = false
        }
    }
    val showAll = expanded || !canCollapse
    val visibleQueued =
        if (showAll) queuedMessages else queuedMessages.take(QUEUED_TRAY_COLLAPSED_LIMIT)
    val remainingSlots = (QUEUED_TRAY_COLLAPSED_LIMIT - visibleQueued.size).coerceAtLeast(0)
    val visiblePendingWithIndex = pendingQueuedMessages.mapIndexedNotNull { pIdx, pending ->
        val displayIndex = queuedMessages.size + pIdx + 1
        val include =
            showAll ||
                pIdx < remainingSlots ||
                pending.deliveryState == OutgoingDeliveryState.FAILED
        if (include) displayIndex to pending else null
    }
    val hiddenCount = totalCount - (visibleQueued.size + visiblePendingWithIndex.size)
    val scrollState = rememberScrollState()
    LaunchedEffect(tabId, expanded) {
        if (!expanded) {
            scrollState.scrollTo(0)
        }
    }
    val hasScrollOverflow by remember(scrollState) { derivedStateOf { scrollState.maxValue > 0 } }
    val canScrollBackward by
        remember(scrollState) { derivedStateOf { scrollState.canScrollBackward } }
    val canScrollForward by
        remember(scrollState) { derivedStateOf { scrollState.canScrollForward } }
    val trayColor = MaterialTheme.colorScheme.surfaceContainer
    val scrollbarColor = AppTheme.colors.info.copy(alpha = 0.45f)
    val scrollbarTrackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)

    Surface(
        shape = themedCorner(14.dp),
        color = trayColor,
        border = BorderStroke(1.dp, AppTheme.colors.info.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth().testTag("queued_messages_tray"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Schedule,
                    contentDescription = null,
                    tint = AppTheme.colors.info,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = stringResource(R.string.queue_header_count, totalCount),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = AppTheme.colors.info,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text =
                        if (isWorking) {
                            stringResource(R.string.queue_hint_hold_to_run)
                        } else {
                            stringResource(R.string.queue_hint_tap_to_run)
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(
                            max =
                                if (expanded) QueuedTrayExpandedMaxHeight
                                else QueuedTrayCollapsedMaxHeight,
                        )
                        .drawWithContent {
                            drawContent()
                            val maxScroll = scrollState.maxValue
                            if (maxScroll > 0 && size.height > 0f) {
                                val totalContentHeight = size.height + maxScroll
                                val minThumbHeight = 16.dp.toPx().coerceAtMost(size.height)
                                val thumbHeight =
                                    (size.height * (size.height / totalContentHeight)).coerceIn(
                                        minThumbHeight,
                                        size.height,
                                    )
                                val scrollFraction =
                                    scrollState.value.toFloat() / maxScroll.toFloat()
                                val thumbOffsetY = (size.height - thumbHeight) * scrollFraction
                                val barWidth = QueuedTrayScrollbarWidth.toPx()
                                val barX = size.width - barWidth
                                val cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                                drawRoundRect(
                                    color = scrollbarTrackColor,
                                    topLeft = Offset(barX, 0f),
                                    size = Size(barWidth, size.height),
                                    cornerRadius = cornerRadius,
                                )
                                drawRoundRect(
                                    color = scrollbarColor,
                                    topLeft = Offset(barX, thumbOffsetY),
                                    size = Size(barWidth, thumbHeight),
                                    cornerRadius = cornerRadius,
                                )
                            }
                        },
            ) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(end = if (hasScrollOverflow) 6.dp else 0.dp)
                            .testTag("queued_messages_list"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    visibleQueued.forEachIndexed { idx, item ->
                        Row(
                            modifier =
                                Modifier.fillMaxWidth().testTag("queued_message_item_${item.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "${idx + 1}.",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (item.attachments.isNotEmpty()) {
                                Icon(
                                    imageVector =
                                        if (item.attachments.all { it.isPreviewableImage }) {
                                            AppIcons.Image
                                        } else {
                                            AppIcons.Description
                                        },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                item.replyTo?.let { reply ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Reply,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text(
                                            text = reply.preview.ifBlank { reply.messageId },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Text(
                                    text = queuedMessageLabel(item),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.skills.isNotEmpty()) {
                                    QueuedSkillBadges(
                                        queuedId = item.id,
                                        skills = item.skills,
                                    )
                                }
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier =
                                    Modifier.size(28.dp)
                                        .clip(CircleShape)
                                        .clickable { onRemove(item.id) }
                                        .testTag("remove_queued_${item.id}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription =
                                        stringResource(R.string.action_remove_queued),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                    visiblePendingWithIndex.forEach { (displayIndex, pending) ->
                        PendingQueuedMessageRow(
                            index = displayIndex,
                            pending = pending,
                            onRetry = onRetryPending,
                            onDismiss = onDismissPending,
                        )
                    }
                }
                if (canScrollBackward) {
                    Box(
                        modifier =
                            Modifier.align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .height(QueuedTrayScrollFadeHeight)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(trayColor, Color.Transparent),
                                    ),
                                )
                                .testTag("queued_tray_scroll_fade_top"),
                    )
                }
                if (canScrollForward) {
                    Box(
                        modifier =
                            Modifier.align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(QueuedTrayScrollFadeHeight)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, trayColor),
                                    ),
                                )
                                .testTag("queued_tray_scroll_fade_bottom"),
                    )
                }
            }
            if (expanded || hiddenCount > 0) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(themedCorner(8.dp))
                            .clickable(role = Role.Button) { expanded = !expanded }
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .testTag("queued_tray_expand_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text =
                            if (expanded) {
                                stringResource(R.string.task_summary_show_less)
                            } else {
                                "+$hiddenCount more queued"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppTheme.colors.info,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                        contentDescription = null,
                        tint = AppTheme.colors.info,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingQueuedMessageRow(
    index: Int,
    pending: PendingOutgoingMessage,
    onRetry: (String) -> Unit,
    onDismiss: (String) -> Unit,
) {
    val mutId = pending.clientMutationId
    val isFailed = pending.deliveryState == OutgoingDeliveryState.FAILED
    val isSending = pending.deliveryState == OutgoingDeliveryState.SENDING
    val previewItem = pending.toOptimisticQueuedMessage()
    Row(
        modifier = Modifier.fillMaxWidth().testTag("pending_queued_item_$mutId"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "$index.",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = MonoFontFamily,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (pending.attachments.isNotEmpty()) {
            Icon(
                imageVector =
                    if (pending.attachments.all { it.isPreviewableImage }) {
                        AppIcons.Image
                    } else {
                        AppIcons.Description
                    },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = queuedMessageLabel(previewItem),
                style = MaterialTheme.typography.bodySmall,
                color =
                    MaterialTheme.colorScheme.onSurface.copy(
                        alpha = if (isSending) 0.72f else 1f,
                    ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (isSending) {
                Text(
                    text = stringResource(R.string.outgoing_sending),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("pending_queued_sending_$mutId"),
                )
            } else if (isFailed) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text =
                            pending.errorMessage?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.outgoing_failed),
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.danger,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier.weight(1f, fill = false)
                                .testTag("pending_queued_failed_$mutId"),
                    )
                    if (pending.isRetryable) {
                        Text(
                            text = stringResource(CoreUiR.string.action_retry),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier =
                                Modifier.clickable { onRetry(mutId) }
                                    .testTag("retry_pending_queued_$mutId"),
                        )
                    }
                }
            }
        }
        if (isFailed) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(28.dp)
                        .clip(CircleShape)
                        .clickable { onDismiss(mutId) }
                        .testTag("dismiss_pending_queued_$mutId"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_dismiss),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun ShellRunningControlRow(
    mode: ShellComposerMode,
    isConnected: Boolean,
    onSelectMode: (ShellComposerMode) -> Unit,
    onSendEof: () -> Unit,
) {
    val eofDescription = stringResource(R.string.action_send_stdin_eof)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp)
                .selectableGroup()
                .testTag("shell_running_controls"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ThemedFilterChip(
            selected = mode == ShellComposerMode.QUEUE,
            onClick = { onSelectMode(ShellComposerMode.QUEUE) },
            label = {
                Text(
                    text = stringResource(R.string.shell_mode_queue),
                    style = MaterialTheme.typography.labelMedium,
                )
            },
            modifier = Modifier.testTag("shell_composer_mode_queue"),
        )
        ThemedFilterChip(
            selected = mode == ShellComposerMode.STDIN,
            onClick = { onSelectMode(ShellComposerMode.STDIN) },
            label = {
                Text(
                    text = stringResource(R.string.shell_mode_stdin),
                    style = MaterialTheme.typography.labelMedium,
                )
            },
            modifier = Modifier.testTag("shell_composer_mode_stdin"),
        )
        if (mode == ShellComposerMode.STDIN) {
            Spacer(Modifier.weight(1f))
            AssistChip(
                onClick = onSendEof,
                enabled = isConnected,
                label = {
                    Text(
                        text = stringResource(R.string.shell_stdin_eof),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                modifier =
                    Modifier.semantics { contentDescription = eofDescription }
                        .testTag("shell_stdin_eof_button"),
            )
        }
    }
}

private fun isOutsideTouchBounds(pos: Offset, width: Int, height: Int, slop: Float): Boolean {
    val outsideX = pos.x < -slop || pos.x > width + slop
    val outsideY = pos.y < -slop || pos.y > height + slop
    return outsideX || outsideY
}

@Composable
internal fun ChatComposer(
    state: ChatComposerState,
    draft: TextFieldState,
    keyboard: ComposerKeyboard,
    actions: ChatComposerActions,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val viewConfiguration = LocalViewConfiguration.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val voiceRecognizerFactory = LocalVoiceRecognizerFactory.current
    val hasRecordAudioPermission = LocalHasRecordAudioPermission.current
    var isHolding by remember { mutableStateOf(false) }
    val holdProgress = remember { Animatable(0f) }
    var holdHintCounter by remember { mutableIntStateOf(0) }
    var showHoldHint by remember { mutableStateOf(false) }

    LaunchedEffect(holdHintCounter) {
        if (holdHintCounter > 0) {
            showHoldHint = true
            delay(2_400L)
            showHoldHint = false
        }
    }

    LaunchedEffect(state.isWorking) {
        if (!state.isWorking) {
            isHolding = false
            showHoldHint = false
            holdProgress.snapTo(0f)
        }
    }

    val currentDraft by rememberUpdatedState(draft)
    val currentAttachments by rememberUpdatedState(attachments)
    val currentIsConnected by rememberUpdatedState(state.isConnected)
    val isShellStdinActive =
        state.showShellStdinControls && state.shellComposerMode == ShellComposerMode.STDIN
    // There is something to send once there is text or an uploaded image. Sending waits for
    // images that are still uploading, so a message never leaves without one of its images.
    val hasContent =
        (draft.text.isNotBlank() || attachments?.hasReady == true) &&
            attachments?.isUploading != true
    val canSendWhileWorking = hasContent || isShellStdinActive
    val currentIsWorking by rememberUpdatedState(state.isWorking)
    val currentIsShellStdinActive by rememberUpdatedState(isShellStdinActive)
    val currentHasQueued by rememberUpdatedState(state.queuedMessages.isNotEmpty())
    val currentOnSend by rememberUpdatedState(actions.onSend)
    val currentOnForceInterrupt by rememberUpdatedState(actions.onForceInterrupt)
    val currentOnShowHoldHint by rememberUpdatedState({ holdHintCounter++ })

    val voiceController =
        remember(voiceRecognizerFactory) {
            VoiceInputController(
                engine = voiceRecognizerFactory(context),
                scope = scope,
                onTranscriptReady = { transcript, action ->
                    val merged = mergeVoiceTranscript(currentDraft.text.toString(), transcript)
                    currentDraft.setTextAndPlaceCursorAtEnd(merged)
                    val canSendNow = currentIsConnected && currentAttachments?.isUploading != true
                    if (action == VoiceFinishAction.SEND_IMMEDIATELY && canSendNow) {
                        currentOnSend()
                    }
                },
            )
        }
    val voiceState by voiceController.uiState.collectAsState()

    DisposableEffect(voiceController) { onDispose { voiceController.destroy() } }
    DisposableEffect(state.tabId, voiceController) { onDispose { voiceController.cancel() } }
    BackHandler(enabled = voiceState.isActive) { voiceController.cancel() }
    DisposableEffect(lifecycleOwner, voiceController) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                voiceController.cancel()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(voiceState.error) {
        if (voiceState.error != null) {
            delay(3_500L)
            voiceController.clearError()
        }
    }

    val micPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                keyboardController?.hide()
                voiceController.startRecording()
            } else {
                voiceController.showError(VoiceInputError.PERMISSION_DENIED)
            }
        }

    fun handleStartVoiceInput() {
        voiceController.clearError()
        if (hasRecordAudioPermission(context)) {
            keyboardController?.hide()
            voiceController.startRecording()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun liveHasContent(): Boolean {
        val current = currentAttachments
        return (currentDraft.text.isNotBlank() || current?.hasReady == true) &&
            current?.isUploading != true
    }

    fun liveCanSendWhileWorking(): Boolean = liveHasContent() || currentIsShellStdinActive

    fun handlePrimaryTap(): Boolean =
        when {
            !currentIsWorking -> {
                if (liveHasContent()) {
                    currentOnSend()
                    true
                } else if (currentHasQueued) {
                    currentOnForceInterrupt(null)
                    true
                } else {
                    false
                }
            }

            liveCanSendWhileWorking() -> {
                currentOnSend()
                true
            }

            else -> {
                currentOnShowHoldHint()
                true
            }
        }

    fun handleForceInterrupt() {
        val textToInclude =
            if (currentIsShellStdinActive) {
                null
            } else {
                currentDraft.text.toString().trim().takeIf { it.isNotEmpty() }
            }
        currentOnForceInterrupt(textToInclude)
    }

    val clipboard = LocalClipboardManager.current
    var tabIdCopied by remember(state.tabId) { mutableStateOf(false) }

    if (tabIdCopied) {
        LaunchedEffect(Unit) {
            delay(1800)
            tabIdCopied = false
        }
    }

    val copyTabId = {
        clipboard.setText(AnnotatedString(state.tabId))
        tabIdCopied = true
    }

    val composer = AppTheme.composer
    Surface(
        color = composer.dockColor,
        tonalElevation = composer.dockTonalElevation,
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().testTag("chat_composer"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(start = 10.dp, top = 4.dp, end = 10.dp, bottom = 0.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (state.queuedMessages.isNotEmpty() || state.pendingQueuedMessages.isNotEmpty()) {
                    QueuedMessagesTray(
                        tabId = state.tabId,
                        queuedMessages = state.queuedMessages,
                        pendingQueuedMessages = state.pendingQueuedMessages,
                        isWorking = state.isWorking,
                        onRemove = actions.onRemoveQueuedMessage,
                        onRetryPending = actions.onRetryPendingOutgoing,
                        onDismissPending = actions.onDismissPendingOutgoing,
                    )
                }

                val showModelChip =
                    actions.onOpenModelPicker != null && !state.modelLabel.isNullOrBlank()
                val hasHoldBanner = isHolding || showHoldHint
                val voiceError = voiceState.error
                val showMetaRow =
                    showModelChip ||
                        !state.statusDetail.isNullOrBlank() ||
                        hasHoldBanner ||
                        voiceError != null
                if (showMetaRow) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (showModelChip) {
                            val openPicker = requireNotNull(actions.onOpenModelPicker)
                            val label = requireNotNull(state.modelLabel)
                            Surface(
                                shape = themedCorner(16.dp),
                                color =
                                    if (state.hasCustomModel) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(
                                            alpha = 0.72f,
                                        )
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                border =
                                    BorderStroke(
                                        1.dp,
                                        if (state.hasCustomModel) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                    ),
                                modifier =
                                    Modifier.clip(themedCorner(16.dp))
                                        .clickable(onClick = openPicker)
                                        .testTag("model_picker_chip"),
                            ) {
                                Row(
                                    modifier =
                                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = AppIcons.AutoAwesome,
                                        contentDescription = null,
                                        tint =
                                            if (state.hasCustomModel) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight =
                                            if (state.hasCustomModel) FontWeight.SemiBold
                                            else FontWeight.Medium,
                                        color =
                                            if (state.hasCustomModel) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp),
                                    )
                                    Icon(
                                        imageVector = AppIcons.ExpandMore,
                                        contentDescription =
                                            stringResource(R.string.action_change_model),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }

                        if (isHolding) {
                            val hasPendingToRun = hasContent || state.queuedMessages.isNotEmpty()
                            Text(
                                text =
                                    if (hasPendingToRun) {
                                        stringResource(R.string.holding_interrupt_run_status)
                                    } else {
                                        stringResource(R.string.holding_interrupt_status)
                                    },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = AppTheme.colors.danger,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        } else if (showHoldHint) {
                            Text(
                                text =
                                    if (state.queuedMessages.isNotEmpty()) {
                                        stringResource(R.string.hold_hint_interrupt_run)
                                    } else {
                                        stringResource(R.string.hold_hint_stop)
                                    },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = AppTheme.colors.warning,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).testTag("hold_to_interrupt_hint"),
                            )
                        } else if (voiceError != null) {
                            Text(
                                text = voiceErrorMessage(voiceError),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = AppTheme.colors.warning,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).testTag("voice_status_banner"),
                            )
                        } else if (!state.statusDetail.isNullOrBlank()) {
                            Text(
                                text = state.statusDetail,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).testTag("composer_status_detail"),
                            )
                        }
                    }
                }

                state.replyTarget?.let { reply ->
                    ComposerReplyBanner(
                        replyTarget = reply,
                        agentLabel = state.replyAgentLabel,
                        onClear = actions.onClearReplyTarget,
                    )
                }

                if (attachments != null && attachments.pending.isNotEmpty()) {
                    PendingAttachmentsRow(
                        pending = attachments.pending,
                        onRemove = attachments.onRemove,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                if (skills != null && skills.active.isNotEmpty()) {
                    ActiveSkillsRow(
                        active = skills.active,
                        onRemove = skills.onRemove,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                // Typing `/` and part of a skill's name lists the matching skills above the box.
                val slashQuery =
                    if (skills != null && !voiceState.isActive) slashSkillQuery(draft.text)
                    else null
                val slashMatches =
                    remember(slashQuery, skills?.allSkills) {
                        if (slashQuery == null || skills == null) emptyList()
                        else matchSlashSkills(slashQuery, skills.allSkills)
                    }
                if (skills != null && slashMatches.isNotEmpty()) {
                    SlashSkillSuggestions(
                        matches = slashMatches,
                        skills = skills,
                        onSelect = { skill ->
                            // The typed `/query` was only a way to pick; the skill rides on the
                            // message as a chip, so the text goes.
                            draft.clearText()
                            if (!skills.isSelected(skill.id)) skills.onToggle(skill.id)
                        },
                    )
                }

                if (state.showShellStdinControls) {
                    ShellRunningControlRow(
                        mode = state.shellComposerMode,
                        isConnected = state.isConnected,
                        onSelectMode = actions.onSelectShellMode,
                        onSendEof = actions.onSendEof,
                    )
                }

                Surface(
                    shape = themedCorner(22.dp),
                    color = composer.inputColor,
                    border =
                        composer.inputBorder(
                            isAlert = state.isWorking && isHolding,
                            alertColor = AppTheme.colors.danger.copy(alpha = 0.85f),
                        ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (voiceState.isActive) {
                        VoiceRecordingBar(
                            uiState = voiceState,
                            canSend = state.isConnected && attachments?.isUploading != true,
                            onCancel = voiceController::cancel,
                            onStopToDraft = {
                                voiceController.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)
                            },
                            onStopAndSend = {
                                voiceController.stopRecording(VoiceFinishAction.SEND_IMMEDIATELY)
                            },
                        )
                    } else {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            val composerNotes = LocalComposerNotes.current
                            val showPlusButton =
                                attachments != null || skills != null || composerNotes != null
                            if (showPlusButton) {
                                ComposerPlusButton(
                                    attachments = attachments,
                                    skills = skills,
                                    notes = composerNotes,
                                    enabled = state.isConnected,
                                )
                            }

                            ComposerTextField(
                                draft = draft,
                                keyboard = keyboard,
                                placeholder =
                                    if (state.isConnected) {
                                        state.placeholder
                                    } else {
                                        stringResource(R.string.composer_reconnecting)
                                    },
                                onImages = attachments?.onAttach,
                                contentStartPadding = if (showPlusButton) 6.dp else 12.dp,
                                modifier = Modifier.weight(1f),
                            )

                            Spacer(Modifier.width(2.dp))

                            val hasDraft = hasContent
                            val hasQueued = state.queuedMessages.isNotEmpty()
                            val hasPendingAttachment = attachments?.pending?.isNotEmpty() == true
                            val showPrimaryButton =
                                state.isWorking ||
                                    draft.text.isNotBlank() ||
                                    hasPendingAttachment ||
                                    hasQueued ||
                                    isShellStdinActive

                            ComposerMicButton(
                                onClick = ::handleStartVoiceInput,
                                compact = showPrimaryButton,
                            )

                            if (showPrimaryButton) {
                                Spacer(Modifier.width(2.dp))
                                val canSendIdle =
                                    !state.isWorking && (hasDraft || hasQueued) && state.isConnected
                                val showStopIcon =
                                    state.isWorking && !canSendWhileWorking && !hasQueued
                                val buttonBg =
                                    when {
                                        !state.isConnected ->
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        state.isWorking && isHolding ->
                                            AppTheme.colors.danger.copy(
                                                alpha = 0.22f + 0.78f * holdProgress.value,
                                            )
                                        state.isWorking && canSendWhileWorking ->
                                            MaterialTheme.colorScheme.primary
                                        state.isWorking && hasQueued ->
                                            MaterialTheme.colorScheme.primaryContainer
                                        state.isWorking ->
                                            AppTheme.colors.danger.copy(alpha = 0.14f)
                                        canSendIdle -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                                    }
                                val buttonBorder =
                                    when {
                                        !state.isConnected -> null

                                        state.isWorking &&
                                            !isHolding &&
                                            !canSendWhileWorking &&
                                            hasQueued ->
                                            BorderStroke(
                                                1.dp,
                                                MaterialTheme.colorScheme.primary.copy(
                                                    alpha = 0.45f,
                                                ),
                                            )

                                        state.isWorking &&
                                            !isHolding &&
                                            !canSendWhileWorking &&
                                            !hasQueued ->
                                            BorderStroke(
                                                1.dp,
                                                AppTheme.colors.danger.copy(alpha = 0.45f),
                                            )

                                        else -> composer.actionButtonBorder
                                    }
                                val iconTint =
                                    when {
                                        !state.isConnected ->
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        state.isWorking && isHolding ->
                                            if (holdProgress.value > 0.35f) Color.White
                                            else AppTheme.colors.danger
                                        state.isWorking && canSendWhileWorking ->
                                            MaterialTheme.colorScheme.onPrimary
                                        state.isWorking && hasQueued ->
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        state.isWorking -> AppTheme.colors.danger
                                        canSendIdle -> MaterialTheme.colorScheme.onPrimary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                val buttonDescription =
                                    when {
                                        isShellStdinActive ->
                                            stringResource(R.string.action_send_stdin)
                                        state.isWorking && hasDraft ->
                                            stringResource(R.string.action_queue_message)
                                        state.isWorking && hasQueued ->
                                            stringResource(R.string.action_hold_interrupt_queue)
                                        state.isWorking ->
                                            stringResource(R.string.action_stop_agent)
                                        else -> stringResource(R.string.action_send)
                                    }
                                val holdActionLabel =
                                    stringResource(R.string.action_hold_interrupt_queue)
                                val sendButtonShape = composer.actionButtonShape

                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier =
                                        Modifier.size(40.dp)
                                            .clip(sendButtonShape)
                                            .semantics {
                                                contentDescription = buttonDescription
                                                if (state.isConnected) {
                                                    onClick(label = buttonDescription) {
                                                        handlePrimaryTap()
                                                    }
                                                    if (state.isWorking) {
                                                        onLongClick(label = holdActionLabel) {
                                                            handleForceInterrupt()
                                                            true
                                                        }
                                                    }
                                                }
                                            }
                                            .pointerInput(state.isWorking, state.isConnected) {
                                                if (!state.isConnected) return@pointerInput
                                                awaitEachGesture {
                                                    val down =
                                                        awaitFirstDown(requireUnconsumed = false)
                                                    if (!state.isWorking) {
                                                        val up = waitForUpOrCancellation()
                                                        if (up != null) {
                                                            handlePrimaryTap()
                                                        }
                                                        return@awaitEachGesture
                                                    }

                                                    val holdMs =
                                                        viewConfiguration.longPressTimeoutMillis
                                                            .coerceAtLeast(400L)
                                                    isHolding = true
                                                    val progressJob = scope.launch {
                                                        holdProgress.snapTo(0f)
                                                        holdProgress.animateTo(
                                                            targetValue = 1f,
                                                            animationSpec =
                                                                tween(
                                                                    durationMillis = holdMs.toInt(),
                                                                    easing = LinearEasing,
                                                                ),
                                                        )
                                                    }
                                                    val slop = viewConfiguration.touchSlop
                                                    val releasedBeforeTimeout =
                                                        withTimeoutOrNull(holdMs) {
                                                            while (true) {
                                                                val event = awaitPointerEvent()
                                                                val change =
                                                                    event.changes.firstOrNull {
                                                                        it.id == down.id
                                                                    }
                                                                if (
                                                                    change == null ||
                                                                        !change.pressed
                                                                ) {
                                                                    return@withTimeoutOrNull true
                                                                }
                                                                if (
                                                                    isOutsideTouchBounds(
                                                                        change.position,
                                                                        size.width,
                                                                        size.height,
                                                                        slop,
                                                                    )
                                                                ) {
                                                                    return@withTimeoutOrNull false
                                                                }
                                                            }
                                                        }
                                                    progressJob.cancel()
                                                    isHolding = false
                                                    scope.launch { holdProgress.snapTo(0f) }

                                                    when (releasedBeforeTimeout) {
                                                        null -> {
                                                            haptic.performHapticFeedback(
                                                                HapticFeedbackType.LongPress,
                                                            )
                                                            handleForceInterrupt()
                                                            waitForUpOrCancellation()
                                                        }

                                                        true -> handlePrimaryTap()

                                                        false -> Unit
                                                    }
                                                }
                                            }
                                            .testTag("send_button"),
                                ) {
                                    Surface(
                                        shape = sendButtonShape,
                                        color = buttonBg,
                                        border = buttonBorder,
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector =
                                                    if (showStopIcon) AppIcons.Stop
                                                    else AppIcons.ArrowUpward,
                                                contentDescription = null,
                                                tint = iconTint,
                                                modifier = Modifier.size(19.dp),
                                            )
                                        }
                                    }
                                    if (state.isWorking && holdProgress.value > 0f) {
                                        CircularProgressIndicator(
                                            progress = { holdProgress.value },
                                            color = AppTheme.colors.danger,
                                            trackColor = AppTheme.colors.danger.copy(alpha = 0.22f),
                                            strokeWidth = 2.5.dp,
                                            modifier = Modifier.size(34.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Text(
                text = if (tabIdCopied) stringResource(R.string.tab_id_copied) else state.tabId,
                modifier =
                    Modifier.align(Alignment.CenterHorizontally)
                        .combinedClickable(
                            onClick = copyTabId,
                            onLongClick = copyTabId,
                            onLongClickLabel = stringResource(R.string.action_copy_tab_id),
                        )
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .testTag("chat_tab_id"),
                style =
                    MaterialTheme.typography.labelSmall.copy(
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                    ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ComposerReplyBanner(
    replyTarget: MessageReplyRef,
    agentLabel: String,
    onClear: () -> Unit,
) {
    val senderName =
        if (replyTarget.role == MessageRole.USER) {
            stringResource(R.string.reply_sender_you)
        } else {
            agentLabel.ifBlank { "Assistant" }
        }
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("composer_reply_banner"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 10.dp, top = 7.dp, end = 6.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier.width(3.dp)
                        .height(30.dp)
                        .clip(themedCorner(2.dp))
                        .background(MaterialTheme.colorScheme.primary),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Reply,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = stringResource(R.string.reply_banner_title, senderName),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (replyTarget.preview.isNotBlank()) {
                    Text(
                        text = replyTarget.preview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClear)
                        .testTag("composer_reply_clear_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.reply_clear_description),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
