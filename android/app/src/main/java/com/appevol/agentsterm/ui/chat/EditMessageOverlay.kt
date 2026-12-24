package com.appevol.agentsterm.ui.chat

import android.Manifest
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.skills.ComposerPlusButton
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.CompactFadeLength
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class EditMessageSeed(
    val id: String,
    val text: String,
    val attachments: List<MessageAttachment> = emptyList(),
    val replyTo: MessageReplyRef? = null,
)

internal data class EditMessagePresentation(
    val title: String,
    val placeholder: String,
    val submitDescription: String,
    val genericError: String,
    val notice: String? = null,
    val submitIcon: ImageVector,
    val canSubmit: Boolean = true,
)

@Composable
private fun sentMessageEditPresentation(): EditMessagePresentation =
    EditMessagePresentation(
        title = stringResource(R.string.edit_message_title),
        placeholder = stringResource(R.string.edit_message_placeholder),
        submitDescription = stringResource(R.string.edit_message_send),
        genericError = stringResource(R.string.edit_message_error_generic),
        notice = stringResource(R.string.edit_message_notice),
        submitIcon = AppIcons.ArrowUpward,
        canSubmit = true,
    )

@Composable
private fun queuedMessageEditPresentation(isStillQueued: Boolean): EditMessagePresentation =
    EditMessagePresentation(
        title = stringResource(R.string.edit_queued_message_title),
        placeholder = stringResource(R.string.edit_queued_message_placeholder),
        submitDescription = stringResource(R.string.edit_queued_message_save),
        genericError = stringResource(R.string.edit_queued_message_error_generic),
        notice =
            if (isStillQueued) null else stringResource(R.string.edit_queued_message_gone_notice),
        submitIcon = Icons.Rounded.Check,
        canSubmit = isStillQueued,
    )

@Composable
private fun EditMessageDialogHost(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.setDimAmount(0f)
            @Suppress("DEPRECATION")
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        content()
    }
}

/**
 * Full-screen overlay for editing a previously sent user message and restarting the conversation
 * from that point. Matches the ChatGPT mobile edit flow: circular close button, centered title,
 * restart notice card, and an auto-focused composer docked above the keyboard.
 */
@Composable
internal fun EditMessageOverlay(
    message: ChatMessage,
    agentLabel: String,
    isConnected: Boolean,
    attachments: ComposerAttachments?,
    onSubmit: suspend (editedText: String, replyToMessageId: String?) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val keyboard = ComposerKeyboard.forAgent(AgentKind.Claude)
    EditMessageDialogHost(onDismiss = onDismiss) {
        EditMessageOverlayContent(
            message = message,
            agentLabel = agentLabel,
            isConnected = isConnected,
            attachments = attachments,
            keyboard = keyboard,
            onSubmit = onSubmit,
            onDismiss = onDismiss,
        )
    }
}

/** Full-screen overlay for editing a queued message in place before it is sent. */
@Composable
internal fun EditQueuedMessageOverlay(
    queuedMessage: QueuedMessage,
    isStillQueued: Boolean,
    agent: AgentKind,
    agentLabel: String,
    isConnected: Boolean,
    attachments: ComposerAttachments?,
    onSubmit: suspend (editedText: String, replyToMessageId: String?) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val isShell = agent.isShell
    val keyboard = ComposerKeyboard.forAgent(agent)
    val seed =
        EditMessageSeed(
            id = queuedMessage.id,
            text = queuedMessage.text,
            attachments = if (isShell) emptyList() else queuedMessage.attachments,
            replyTo = if (isShell) null else queuedMessage.replyTo,
        )
    val presentation = queuedMessageEditPresentation(isStillQueued = isStillQueued)
    EditMessageDialogHost(onDismiss = onDismiss) {
        EditMessageOverlayBody(
            seed = seed,
            presentation = presentation,
            agentLabel = agentLabel,
            isConnected = isConnected,
            attachments = if (isShell) null else attachments,
            keyboard = keyboard,
            onSubmit = onSubmit,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun EditMessageOverlayContent(
    message: ChatMessage,
    agentLabel: String,
    isConnected: Boolean,
    attachments: ComposerAttachments?,
    onSubmit: suspend (editedText: String, replyToMessageId: String?) -> Result<Unit>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    keyboard: ComposerKeyboard = ComposerKeyboard.forAgent(AgentKind.Claude),
) {
    EditMessageOverlayBody(
        seed =
            EditMessageSeed(
                id = message.id,
                text = message.text,
                attachments = message.attachments,
                replyTo = message.replyTo,
            ),
        presentation = sentMessageEditPresentation(),
        agentLabel = agentLabel,
        isConnected = isConnected,
        attachments = attachments,
        onSubmit = onSubmit,
        onDismiss = onDismiss,
        modifier = modifier,
        keyboard = keyboard,
    )
}

@Suppress("LongMethod")
@Composable
private fun EditMessageOverlayBody(
    seed: EditMessageSeed,
    presentation: EditMessagePresentation,
    agentLabel: String,
    isConnected: Boolean,
    attachments: ComposerAttachments?,
    onSubmit: suspend (editedText: String, replyToMessageId: String?) -> Result<Unit>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    keyboard: ComposerKeyboard = ComposerKeyboard.forAgent(AgentKind.Claude),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val voiceRecognizerFactory = LocalVoiceRecognizerFactory.current
    val hasRecordAudioPermission = LocalHasRecordAudioPermission.current
    val genericError = presentation.genericError

    val draft: TextFieldState =
        key(seed.id) {
            rememberSaveable(seed.id, saver = TextFieldState.Saver) {
                TextFieldState(
                    initialText = seed.text,
                    initialSelection = TextRange(seed.text.length),
                )
            }
        }
    var replyCleared by key(seed.id) { rememberSaveable(seed.id) { mutableStateOf(false) } }
    val replyTarget = if (replyCleared) null else seed.replyTo
    var isSubmitting by remember(seed.id) { mutableStateOf(false) }
    var errorMessage by remember(seed.id) { mutableStateOf<String?>(null) }

    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(seed.id) {
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    val currentDraft by rememberUpdatedState(draft)
    val currentReplyTarget by rememberUpdatedState(replyTarget)
    val currentAttachments by rememberUpdatedState(attachments)
    val currentIsConnected by rememberUpdatedState(isConnected)
    val currentCanSubmit by rememberUpdatedState(presentation.canSubmit)
    val currentIsSubmitting by rememberUpdatedState(isSubmitting)
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    fun submitEdit() {
        if (currentIsSubmitting || !currentIsConnected || !currentCanSubmit) return
        val atts = currentAttachments
        if (atts?.isUploading == true) return
        val trimmed = currentDraft.text.toString().trim()
        val hasAttachments =
            atts?.hasReady == true || (atts == null && seed.attachments.isNotEmpty())
        if (trimmed.isEmpty() && !hasAttachments) return
        isSubmitting = true
        errorMessage = null
        scope.launch {
            val result = currentOnSubmit(trimmed, currentReplyTarget?.messageId)
            isSubmitting = false
            result
                .onSuccess { currentOnDismiss() }
                .onFailure { err -> errorMessage = err.message ?: genericError }
        }
    }

    val voiceController =
        remember(voiceRecognizerFactory) {
            VoiceInputController(
                engine = voiceRecognizerFactory(context),
                scope = scope,
                onTranscriptReady = { transcript, action ->
                    val merged = mergeVoiceTranscript(currentDraft.text.toString(), transcript)
                    currentDraft.setTextAndPlaceCursorAtEnd(merged)
                    if (action == VoiceFinishAction.SEND_IMMEDIATELY) {
                        submitEdit()
                    }
                },
            )
        }
    val voiceState by voiceController.uiState.collectAsState()

    DisposableEffect(voiceController) { onDispose { voiceController.destroy() } }
    BackHandler(enabled = voiceState.isActive || isSubmitting) {
        if (voiceState.isActive) {
            voiceController.cancel()
        }
    }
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

    val hasAttachments =
        attachments?.hasReady == true || (attachments == null && seed.attachments.isNotEmpty())
    val hasContent = (draft.text.isNotBlank() || hasAttachments) && attachments?.isUploading != true
    val canSend = isConnected && presentation.canSubmit && !isSubmitting && hasContent

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .testTag("edit_message_overlay"),
    ) {
        EditMessageTopBar(
            title = presentation.title,
            enabled = !isSubmitting,
            onClose = {
                voiceController.cancel()
                onDismiss()
            },
        )

        presentation.notice?.let { noticeText ->
            EditMessageNoticeCard(
                text = noticeText,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        errorMessage?.let { err ->
            EditMessageErrorBanner(
                message = err,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        voiceState.error?.let { voiceErr ->
            EditMessageErrorBanner(
                message = voiceErrorMessage(voiceErr),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            replyTarget?.let { target ->
                EditMessageReplyStrip(
                    reply = target,
                    agentLabel = agentLabel,
                    enabled = !isSubmitting,
                    onClear = { replyCleared = true },
                )
            }

            if (attachments != null && attachments.pending.isNotEmpty()) {
                PendingAttachmentsRow(
                    pending = attachments.pending,
                    onRemove = { localId ->
                        if (!isSubmitting) attachments.onRemove(localId)
                    },
                )
            }

            EditMessageComposerPill(
                draft = draft,
                keyboard = keyboard,
                focusRequester = focusRequester,
                attachments = attachments,
                composerState =
                    EditMessageComposerUiState(
                        voiceState = voiceState,
                        isConnected = isConnected,
                        isSubmitting = isSubmitting,
                        canSend = canSend,
                        placeholder = presentation.placeholder,
                        submitDescription = presentation.submitDescription,
                        submitIcon = presentation.submitIcon,
                    ),
                callbacks =
                    EditMessageComposerCallbacks(
                        onStartVoice = ::handleStartVoiceInput,
                        onCancelVoice = { voiceController.cancel() },
                        onStopVoiceToDraft = {
                            voiceController.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)
                        },
                        onStopVoiceAndSend = {
                            voiceController.stopRecording(VoiceFinishAction.SEND_IMMEDIATELY)
                        },
                        onSend = ::submitEdit,
                    ),
            )
        }
    }
}

@Composable
private fun EditMessageTopBar(
    title: String,
    enabled: Boolean,
    onClose: () -> Unit,
) {
    val closeDesc = stringResource(CoreUiR.string.action_close)
    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border =
                BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                ),
            modifier =
                Modifier.align(Alignment.CenterStart)
                    .size(42.dp)
                    .clip(CircleShape)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = closeDesc }
                    .testTag("edit_message_close"),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.align(Alignment.Center).testTag("edit_message_title"),
        )
    }
}

@Composable
private fun EditMessageNoticeCard(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = themedCorner(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border =
            BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            ),
        modifier = modifier.fillMaxWidth().testTag("edit_message_notice"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = AppIcons.InfoOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 1.dp).size(22.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun EditMessageErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = themedCorner(12.dp),
        color = AppTheme.colors.danger.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth().testTag("edit_message_error"),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.danger,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun EditMessageReplyStrip(
    reply: MessageReplyRef,
    agentLabel: String,
    enabled: Boolean,
    onClear: () -> Unit,
) {
    val author =
        if (reply.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    val clearDesc = stringResource(R.string.reply_clear_description)
    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth().testTag("edit_message_reply_strip"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.reply_banner_title, author),
                    style =
                        MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (reply.preview.isNotBlank()) {
                    Text(
                        text = reply.preview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(32.dp)
                        .clip(CircleShape)
                        .clickable(enabled = enabled, role = Role.Button, onClick = onClear)
                        .semantics { contentDescription = clearDesc }
                        .testTag("edit_message_clear_reply"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private data class EditMessageComposerUiState(
    val voiceState: VoiceInputUiState,
    val isConnected: Boolean,
    val isSubmitting: Boolean,
    val canSend: Boolean,
    val placeholder: String,
    val submitDescription: String,
    val submitIcon: ImageVector,
)

private data class EditMessageComposerCallbacks(
    val onStartVoice: () -> Unit,
    val onCancelVoice: () -> Unit,
    val onStopVoiceToDraft: () -> Unit,
    val onStopVoiceAndSend: () -> Unit,
    val onSend: () -> Unit,
)

@Composable
private fun EditMessageComposerPill(
    draft: TextFieldState,
    keyboard: ComposerKeyboard,
    focusRequester: FocusRequester,
    attachments: ComposerAttachments?,
    composerState: EditMessageComposerUiState,
    callbacks: EditMessageComposerCallbacks,
) {
    val voiceState = composerState.voiceState
    val isConnected = composerState.isConnected
    val isSubmitting = composerState.isSubmitting
    val canSend = composerState.canSend
    val composer = AppTheme.composer
    val sendDesc = composerState.submitDescription
    val placeholder = composerState.placeholder

    Surface(
        shape = themedCorner(22.dp),
        color = composer.inputColor,
        border =
            BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
            ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (voiceState.isActive) {
            VoiceRecordingBar(
                uiState = voiceState,
                canSend = isConnected && !isSubmitting && attachments?.isUploading != true,
                onCancel = callbacks.onCancelVoice,
                onStopToDraft = callbacks.onStopVoiceToDraft,
                onStopAndSend = callbacks.onStopVoiceAndSend,
            )
        } else {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ComposerPlusButton(
                    attachments = attachments,
                    skills = null,
                    enabled = isConnected && !isSubmitting,
                    notes = null,
                )

                Box(
                    modifier =
                        Modifier.weight(1f)
                            .heightIn(min = 40.dp)
                            .padding(
                                start = if (attachments != null) 4.dp else 12.dp,
                                end = 4.dp,
                                top = 8.dp,
                                bottom = 8.dp,
                            ),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (draft.text.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val textScrollState = rememberScrollState()
                    BasicTextField(
                        state = draft,
                        scrollState = textScrollState,
                        enabled = !isSubmitting,
                        textStyle =
                            MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = keyboard.keyboardOptions,
                        lineLimits =
                            TextFieldLineLimits.MultiLine(
                                minHeightInLines = 1,
                                maxHeightInLines = 6,
                            ),
                        modifier =
                            Modifier.fillMaxWidth()
                                .verticalFadingEdges(textScrollState, CompactFadeLength)
                                .focusRequester(focusRequester)
                                .testTag("edit_message_input"),
                    )
                }

                if (!isSubmitting) {
                    ComposerMicButton(onClick = callbacks.onStartVoice, compact = true)
                }

                val isActive = canSend || isSubmitting
                val sendBrush = composer.sendButtonBrush.takeIf { isActive }
                val buttonBg =
                    when {
                        sendBrush != null -> Color.Transparent
                        isActive -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    }
                val buttonFg =
                    when {
                        sendBrush != null -> Color.White
                        isActive -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier.size(40.dp)
                            .clip(composer.actionButtonShape)
                            .clickable(
                                enabled = canSend,
                                role = Role.Button,
                                onClick = callbacks.onSend,
                            )
                            .semantics { contentDescription = sendDesc }
                            .testTag("edit_message_send"),
                ) {
                    Surface(
                        shape = composer.actionButtonShape,
                        color = buttonBg,
                        modifier =
                            Modifier.size(34.dp)
                                .then(
                                    if (sendBrush != null) {
                                        Modifier.background(sendBrush, composer.actionButtonShape)
                                    } else {
                                        Modifier
                                    },
                                ),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (isSubmitting) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = buttonFg,
                                    modifier =
                                        Modifier.size(16.dp).testTag("edit_message_progress"),
                                )
                            } else {
                                Icon(
                                    imageVector = composerState.submitIcon,
                                    contentDescription = null,
                                    tint = buttonFg,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
