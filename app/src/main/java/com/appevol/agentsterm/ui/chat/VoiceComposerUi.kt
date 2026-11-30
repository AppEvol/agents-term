package com.appevol.agentsterm.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MicNone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.theme.ComicInk
import com.appevol.agentsterm.ui.theme.isComicControls
import com.appevol.agentsterm.ui.theme.isRetroControls
import com.appevol.agentsterm.ui.theme.themedCorner

/** Provides the speech recognizer engine factory; overridden in tests with a deterministic fake. */
internal val LocalVoiceRecognizerFactory =
    staticCompositionLocalOf<(Context) -> VoiceRecognizerEngine> {
        { context -> AndroidVoiceRecognizerEngine(context) }
    }

/** Checks whether RECORD_AUDIO is currently granted; overridden in tests. */
internal val LocalHasRecordAudioPermission =
    staticCompositionLocalOf<(Context) -> Boolean> {
        { context ->
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

@Composable
internal fun voiceErrorMessage(error: VoiceInputError): String =
    when (error) {
        VoiceInputError.PERMISSION_DENIED -> stringResource(R.string.voice_permission_denied)
        VoiceInputError.UNAVAILABLE -> stringResource(R.string.voice_unavailable)
        VoiceInputError.NO_SPEECH -> stringResource(R.string.voice_no_speech)
        VoiceInputError.AUDIO -> stringResource(R.string.voice_error_audio)
        VoiceInputError.NETWORK -> stringResource(R.string.voice_error_network)
        VoiceInputError.GENERIC -> stringResource(R.string.voice_error_generic)
    }

@Composable
internal fun ComposerMicButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val description = stringResource(R.string.action_voice_input)
    val buttonShape = if (isRetroControls) themedCorner(4.dp) else CircleShape
    val width: Dp = if (compact) 42.dp else 48.dp
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(width = width, height = 48.dp)
                .clip(buttonShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description }
                .testTag("voice_input_button"),
    ) {
        Icon(
            imageVector = Icons.Rounded.MicNone,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(if (compact) 23.dp else 24.dp),
        )
    }
}

/**
 * ChatGPT-style inline voice recording bar rendered inside the composer pill: `[ × ] live scrolling
 * vertical-bar waveform [ ■ ] [ ↑ ]`
 *
 * - `×` cancels recording and discards audio without touching any pre-existing draft.
 * - `■` stops recording and transcribes audio into the composer text field for review/editing.
 * - `↑` stops recording, transcribes audio, and immediately sends (or queues) the message.
 */
@Composable
internal fun VoiceRecordingBar(
    uiState: VoiceInputUiState,
    canSend: Boolean,
    onCancel: () -> Unit,
    onStopToDraft: () -> Unit,
    onStopAndSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTranscribing = uiState.phase == VoiceInputPhase.TRANSCRIBING
    val buttonShape = if (isRetroControls) themedCorner(4.dp) else CircleShape
    val comicBorder = if (isComicControls) BorderStroke(1.5.dp, ComicInk) else null
    val cancelLabel = stringResource(R.string.action_voice_cancel)
    val stopLabel = stringResource(R.string.action_voice_stop)
    val sendLabel = stringResource(R.string.action_voice_send)
    val waveformLabel = stringResource(R.string.voice_recording_description)

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
                .testTag("voice_recording_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = buttonShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border = comicBorder,
            modifier =
                Modifier.size(44.dp)
                    .clip(buttonShape)
                    .clickable(role = Role.Button, onClick = onCancel)
                    .semantics { contentDescription = cancelLabel }
                    .testTag("voice_cancel_button"),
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

        VoiceWaveform(
            samples = uiState.waveformSamples,
            dimmed = isTranscribing,
            modifier =
                Modifier.weight(1f)
                    .height(36.dp)
                    .semantics { contentDescription = waveformLabel }
                    .testTag("voice_waveform"),
        )

        val stopBusy = isTranscribing && uiState.finishAction == VoiceFinishAction.INSERT_INTO_DRAFT
        Surface(
            shape = buttonShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border = comicBorder,
            modifier =
                Modifier.size(44.dp)
                    .clip(buttonShape)
                    .clickable(
                        enabled = !isTranscribing,
                        role = Role.Button,
                        onClick = onStopToDraft,
                    )
                    .semantics { contentDescription = stopLabel }
                    .testTag("voice_stop_button"),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                if (stopBusy) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.onSurface,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp).testTag("voice_stop_progress"),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        val sendBusy = isTranscribing && uiState.finishAction == VoiceFinishAction.SEND_IMMEDIATELY
        val sendEnabled = canSend && !isTranscribing
        val sendBg =
            if (canSend) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            }
        val sendTint =
            if (canSend) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        Surface(
            shape = buttonShape,
            color = sendBg,
            border = if (canSend) comicBorder else null,
            modifier =
                Modifier.size(44.dp)
                    .clip(buttonShape)
                    .clickable(enabled = sendEnabled, role = Role.Button, onClick = onStopAndSend)
                    .semantics { contentDescription = sendLabel }
                    .testTag("voice_send_button"),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                if (sendBusy) {
                    CircularProgressIndicator(
                        color = sendTint,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp).testTag("voice_send_progress"),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.ArrowUpward,
                        contentDescription = null,
                        tint = sendTint,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceWaveform(
    samples: List<Float>,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeAlpha = if (dimmed) 0.45f else 0.88f
    val quietAlpha = if (dimmed) 0.25f else 0.42f
    val activeColor = MaterialTheme.colorScheme.onSurface.copy(alpha = activeAlpha)
    val quietColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = quietAlpha)

    Canvas(modifier = modifier) {
        val barWidthPx = 2.5.dp.toPx()
        val barGapPx = 3.dp.toPx()
        val stepPx = barWidthPx + barGapPx
        val slotCount = ((size.width + barGapPx) / stepPx).toInt().coerceAtLeast(1)
        val totalWidthPx = slotCount * barWidthPx + (slotCount - 1) * barGapPx
        val startX = (size.width - totalWidthPx) / 2f + barWidthPx / 2f
        val centerY = size.height / 2f
        val minHalfHeight = 0.5f
        val maxHalfHeight = ((size.height - barWidthPx) / 2f).coerceAtLeast(minHalfHeight)

        val visibleOffset = (samples.size - slotCount).coerceAtLeast(0)
        for (slot in 0 until slotCount) {
            val sampleIndex = visibleOffset + slot
            val amp =
                if (sampleIndex < samples.size) {
                    samples[sampleIndex].coerceIn(0f, 1f)
                } else {
                    0f
                }
            val x = startX + slot * stepPx
            val halfHeight =
                if (amp <= QUIET_AMPLITUDE_THRESHOLD) {
                    minHalfHeight
                } else {
                    minHalfHeight + (maxHalfHeight - minHalfHeight) * amp
                }
            val barColor = if (amp <= QUIET_AMPLITUDE_THRESHOLD) quietColor else activeColor
            drawLine(
                color = barColor,
                start = Offset(x, centerY - halfHeight),
                end = Offset(x, centerY + halfHeight),
                strokeWidth = barWidthPx,
                cap = StrokeCap.Round,
            )
        }
    }
}

private const val QUIET_AMPLITUDE_THRESHOLD = 0.06f
