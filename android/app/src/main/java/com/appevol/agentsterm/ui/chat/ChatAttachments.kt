package com.appevol.agentsterm.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.appevol.agentsterm.R
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.attachments.PendingAttachment
import com.appevol.agentsterm.attachments.PendingAttachmentState
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.displayName
import com.appevol.agentsterm.data.fileExtensionBadge
import com.appevol.agentsterm.data.formatAttachmentBytes
import com.appevol.agentsterm.data.isPreviewableImage
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loads sent attachments; absent in previews and tests that do not show attachment content. */
val LocalAttachmentImages = staticCompositionLocalOf<AttachmentImageStore?> { null }

/** What the composer needs to attach images and files. Absent when the tab cannot take them. */
@Immutable
class ComposerAttachments(
    val limits: AttachmentLimits,
    val pending: List<PendingAttachment>,
    val onAttach: (List<Uri>) -> Unit,
    val onRemove: (String) -> Unit,
    val onAttachFiles: (List<Uri>) -> Unit = onAttach,
) {
    val isUploading: Boolean
        get() = pending.any { it.state == PendingAttachmentState.Uploading }

    val hasReady: Boolean
        get() = pending.any { it.state == PendingAttachmentState.Ready }
}

private const val CAMERA_CAPTURE_FOLDER = "camera_captures"
private const val SHARED_ATTACHMENTS_FOLDER = "shared_attachments"
private const val TEMP_CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000
private const val FILE_PROVIDER_SUFFIX = ".debugfileprovider"
private const val MAX_ZOOM = 5f
private const val FALLBACK_FILE_MIME = "application/octet-stream"
private val UNSAFE_EXPORT_CHARS = Regex("[^A-Za-z0-9._-]")

/** A new file for the camera app to write a photo into, shared through the app's file provider. */
internal fun createCameraCaptureUri(
    context: Context,
    nowMs: Long = System.currentTimeMillis(),
): Uri {
    val dir = File(context.cacheDir, CAMERA_CAPTURE_FOLDER).apply { mkdirs() }
    // Photos are uploaded right after they are taken, so older ones are leftovers.
    dir.listFiles()?.forEach { old ->
        if (nowMs - old.lastModified() > TEMP_CACHE_MAX_AGE_MS) old.delete()
    }
    val file = File(dir, "capture_$nowMs.jpg")
    return FileProvider.getUriForFile(context, context.packageName + FILE_PROVIDER_SUFFIX, file)
}

/** Allocates a FileProvider-accessible cache destination for an exported attachment. */
internal fun targetExportAttachmentCacheFile(
    context: Context,
    attachment: MessageAttachment,
    nowMs: Long = System.currentTimeMillis(),
): File {
    val dir = File(context.cacheDir, SHARED_ATTACHMENTS_FOLDER).apply { mkdirs() }
    dir.listFiles()?.forEach { old ->
        if (nowMs - old.lastModified() > TEMP_CACHE_MAX_AGE_MS) old.delete()
    }
    val safeName =
        attachment.displayName.replace(UNSAFE_EXPORT_CHARS, "_").trimStart('.').ifEmpty {
            attachment.id
        }
    val targetName =
        if (safeName.startsWith(attachment.id)) safeName else "${attachment.id}_$safeName"
    return File(dir, targetName)
}

/** Exports downloaded attachment bytes to a FileProvider-accessible cache file. */
internal fun exportAttachmentCacheFile(
    context: Context,
    attachment: MessageAttachment,
    bytes: ByteArray,
    nowMs: Long = System.currentTimeMillis(),
): File = targetExportAttachmentCacheFile(context, attachment, nowMs).also { it.writeBytes(bytes) }

/** Opens an exported file in a system viewer, falling back to Android's Share Sheet. */
internal fun openOrShareAttachmentFile(
    context: Context,
    file: File,
    mimeType: String,
    chooserTitle: String,
): Boolean {
    val uri = FileProvider.getUriForFile(context, context.packageName + FILE_PROVIDER_SUFFIX, file)
    val effectiveMime = mimeType.trim().ifEmpty { FALLBACK_FILE_MIME }
    val viewIntent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, effectiveMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return try {
        context.startActivity(viewIntent)
        true
    } catch (_: ActivityNotFoundException) {
        val shareIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = effectiveMime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        val chooser =
            Intent.createChooser(shareIntent, chooserTitle).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        runCatching { context.startActivity(chooser) }.isSuccess
    }
}

/**
 * Makes a text field accept images that are pasted from the clipboard or inserted by the keyboard
 * (GIF and sticker pickers, screenshot suggestions). Text still pastes as usual.
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.receiveImages(onImages: (List<Uri>) -> Unit): Modifier =
    contentReceiver { content ->
        if (!content.hasMediaType(MediaType.Image)) return@contentReceiver content
        val uris = mutableListOf<Uri>()
        val remaining = content.consume { item ->
            val uri = item.uri
            if (uri != null) uris += uri
            uri != null
        }
        if (uris.isNotEmpty()) onImages(uris)
        remaining
    }

/** Previews of images and files attached to the message being written, each removable. */
@Composable
internal fun PendingAttachmentsRow(
    pending: List<PendingAttachment>,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalFadingEdges(scrollState, StripFadeLength)
                .horizontalScroll(scrollState)
                .testTag("pending_attachments_row"),
    ) {
        pending.forEach { item ->
            if (item.isImage || item.thumbnail != null) {
                PendingAttachmentThumbnail(item = item, onRemove = { onRemove(item.localId) })
            } else {
                PendingFileAttachmentChip(item = item, onRemove = { onRemove(item.localId) })
            }
        }
    }
}

@Composable
private fun PendingAttachmentThumbnail(item: PendingAttachment, onRemove: () -> Unit) {
    val failed = item.state == PendingAttachmentState.Failed
    val description =
        item.error
            ?: stringResource(
                when (item.state) {
                    PendingAttachmentState.Uploading -> R.string.attachment_uploading
                    PendingAttachmentState.Ready -> R.string.attachment_ready
                    PendingAttachmentState.Failed -> R.string.attachment_failed
                },
            )
    Box(
        modifier =
            Modifier.size(72.dp).testTag("pending_attachment_${item.localId}").semantics {
                contentDescription = description
            },
    ) {
        Surface(
            shape = themedCorner(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border =
                BorderStroke(
                    1.dp,
                    if (failed) AppTheme.colors.danger
                    else MaterialTheme.colorScheme.outlineVariant,
                ),
            modifier = Modifier.padding(top = 6.dp, end = 6.dp).fillMaxSize(),
        ) {
            Box(contentAlignment = Alignment.Center) {
                item.thumbnail?.let { ThumbnailImage(it) }
                when (item.state) {
                    PendingAttachmentState.Uploading -> {
                        Box(
                            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)),
                        )
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = Color.White,
                            modifier = Modifier.size(22.dp).testTag("pending_attachment_progress"),
                        )
                    }

                    PendingAttachmentState.Failed ->
                        Icon(
                            imageVector = AppIcons.ErrorOutline,
                            contentDescription = null,
                            tint = AppTheme.colors.danger,
                            modifier = Modifier.size(24.dp),
                        )

                    PendingAttachmentState.Ready -> Unit
                }
            }
        }
        RemoveAttachmentBadge(
            localId = item.localId,
            onRemove = onRemove,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

@Composable
private fun PendingFileAttachmentChip(item: PendingAttachment, onRemove: () -> Unit) {
    val failed = item.state == PendingAttachmentState.Failed
    val displayName =
        item.uploaded?.displayName
            ?: item.fileName?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.composer_menu_files)
    val description =
        item.error
            ?: when (item.state) {
                PendingAttachmentState.Uploading ->
                    stringResource(R.string.attachment_file_uploading)
                PendingAttachmentState.Ready ->
                    stringResource(R.string.attachment_file_ready, displayName)
                PendingAttachmentState.Failed -> stringResource(R.string.attachment_file_failed)
            }
    val subtitle =
        when (item.state) {
            PendingAttachmentState.Uploading -> stringResource(R.string.attachment_file_uploading)
            PendingAttachmentState.Failed ->
                item.error?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.attachment_file_failed)
            PendingAttachmentState.Ready -> {
                val byteCount = item.uploaded?.bytes?.takeIf { it > 0L } ?: item.bytes
                byteCount?.let(::formatAttachmentBytes) ?: ""
            }
        }

    Box(
        modifier =
            Modifier.height(72.dp)
                .widthIn(min = 152.dp, max = 236.dp)
                .testTag("pending_attachment_${item.localId}")
                .semantics { contentDescription = description },
    ) {
        Surface(
            shape = themedCorner(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            border =
                BorderStroke(
                    1.dp,
                    if (failed) AppTheme.colors.danger
                    else MaterialTheme.colorScheme.outlineVariant,
                ),
            modifier = Modifier.padding(top = 6.dp, end = 6.dp).fillMaxSize(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color =
                        if (failed) {
                            AppTheme.colors.danger.copy(alpha = 0.14f)
                        } else {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                        },
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        when (item.state) {
                            PendingAttachmentState.Uploading ->
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier =
                                        Modifier.size(18.dp).testTag("pending_attachment_progress"),
                                )

                            PendingAttachmentState.Failed ->
                                Icon(
                                    imageVector = AppIcons.ErrorOutline,
                                    contentDescription = null,
                                    tint = AppTheme.colors.danger,
                                    modifier = Modifier.size(18.dp),
                                )

                            PendingAttachmentState.Ready ->
                                Icon(
                                    imageVector = AppIcons.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                        }
                    }
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color =
                                if (failed) AppTheme.colors.danger
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (failed) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        RemoveAttachmentBadge(
            localId = item.localId,
            onRemove = onRemove,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

@Composable
private fun RemoveAttachmentBadge(
    localId: String,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.inverseSurface)
                .clickable(onClick = onRemove)
                .testTag("remove_attachment_$localId"),
    ) {
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = stringResource(R.string.action_remove_attachment),
            tint = MaterialTheme.colorScheme.inverseOnSurface,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun ThumbnailImage(bitmap: Bitmap, modifier: Modifier = Modifier) {
    Image(
        bitmap = remember(bitmap) { bitmap.asImageBitmap() },
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.fillMaxSize(),
    )
}

/**
 * The attachments of a sent message. Images show fixed-size thumbnails; other files show compact
 * file cards that open or share on tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessageAttachmentsRow(
    tabId: String,
    attachments: List<MessageAttachment>,
    modifier: Modifier = Modifier,
) {
    var viewing by remember { mutableStateOf<MessageAttachment?>(null) }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.testTag("message_attachments"),
    ) {
        attachments.forEachIndexed { index, attachment ->
            if (attachment.isPreviewableImage) {
                MessageAttachmentThumbnail(
                    tabId = tabId,
                    attachment = attachment,
                    description =
                        stringResource(
                            R.string.attachment_sent_image,
                            index + 1,
                            attachments.size,
                        ),
                    onOpen = { viewing = attachment },
                )
            } else {
                MessageFileAttachmentCard(
                    tabId = tabId,
                    attachment = attachment,
                    description =
                        stringResource(
                            R.string.attachment_sent_file,
                            attachment.displayName,
                            index + 1,
                            attachments.size,
                        ),
                )
            }
        }
    }
    viewing?.let { attachment ->
        AttachmentViewerDialog(
            tabId = tabId,
            attachment = attachment,
            onDismiss = { viewing = null },
        )
    }
}

@Composable
private fun MessageAttachmentThumbnail(
    tabId: String,
    attachment: MessageAttachment,
    description: String,
    onOpen: () -> Unit,
) {
    val images = LocalAttachmentImages.current
    val reconnectNonce = LocalMediaReconnectNonce.current ?: 0
    var thumbnail by
        remember(images, tabId, attachment.id) {
            mutableStateOf(images?.cachedThumbnail(attachment.id))
        }
    LaunchedEffect(images, tabId, attachment.id, reconnectNonce) {
        if (thumbnail == null && images != null) {
            thumbnail = images.thumbnail(tabId, attachment.id)
        }
    }
    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier =
            Modifier.size(96.dp)
                .clip(themedCorner(12.dp))
                .clickable(onClick = onOpen)
                .testTag("message_attachment_${attachment.id}")
                .semantics { contentDescription = description },
    ) {
        Box(contentAlignment = Alignment.Center) {
            val loaded = thumbnail
            if (loaded != null) {
                ThumbnailImage(
                    bitmap = loaded,
                    modifier = Modifier.testTag("message_attachment_image_${attachment.id}"),
                )
            } else {
                Icon(
                    imageVector = AppIcons.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                        Modifier.size(28.dp)
                            .testTag("message_attachment_placeholder_${attachment.id}"),
                )
            }
        }
    }
}

@Composable
private fun MessageFileAttachmentCard(
    tabId: String,
    attachment: MessageAttachment,
    description: String,
) {
    val context = LocalContext.current
    val images = LocalAttachmentImages.current
    val scope = rememberCoroutineScope()
    var isOpening by remember { mutableStateOf(false) }
    val chooserTitle = stringResource(R.string.attachment_share_file_chooser)
    val unavailableText = stringResource(R.string.attachment_file_unavailable)
    val metaLine =
        if (attachment.bytes > 0L) {
            "${attachment.fileExtensionBadge} · ${formatAttachmentBytes(attachment.bytes)}"
        } else {
            attachment.fileExtensionBadge
        }

    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            Modifier.widthIn(min = 160.dp, max = 264.dp)
                .clip(themedCorner(12.dp))
                .clickable(enabled = !isOpening) {
                    val store = images ?: return@clickable
                    scope.launch {
                        isOpening = true
                        try {
                            val target =
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        targetExportAttachmentCacheFile(context, attachment)
                                    }
                                        .getOrNull()
                                }
                            val exported =
                                if (
                                    target != null &&
                                        store.exportToFile(tabId, attachment.id, target)
                                ) {
                                    target
                                } else {
                                    null
                                }
                            if (
                                exported == null ||
                                    !openOrShareAttachmentFile(
                                        context,
                                        exported,
                                        attachment.mimeType,
                                        chooserTitle,
                                    )
                            ) {
                                Toast.makeText(context, unavailableText, Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            isOpening = false
                        }
                    }
                }
                .testTag("message_attachment_${attachment.id}")
                .semantics { contentDescription = description },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                modifier = Modifier.size(34.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isOpening) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    } else {
                        Icon(
                            imageVector = AppIcons.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Text(
                    text = attachment.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private sealed interface ViewerImage {
    data object Loading : ViewerImage

    data object Unavailable : ViewerImage

    class Loaded(val bitmap: Bitmap) : ViewerImage
}

/** Shows one sent image full screen; pinch to zoom, drag to pan, tap the close button to leave. */
@Composable
private fun AttachmentViewerDialog(
    tabId: String,
    attachment: MessageAttachment,
    onDismiss: () -> Unit,
) {
    val images = LocalAttachmentImages.current
    val reconnectNonce = LocalMediaReconnectNonce.current ?: 0
    var retryTick by remember(images, tabId, attachment.id) { mutableIntStateOf(0) }
    var image by
        remember(images, tabId, attachment.id) { mutableStateOf<ViewerImage>(ViewerImage.Loading) }
    LaunchedEffect(images, tabId, attachment.id, retryTick, reconnectNonce) {
        if (image is ViewerImage.Loaded) return@LaunchedEffect
        image = ViewerImage.Loading
        val bitmap = images?.fullImage(tabId, attachment.id)
        image = if (bitmap != null) ViewerImage.Loaded(bitmap) else ViewerImage.Unavailable
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize().background(Color.Black).testTag("attachment_viewer"),
        ) {
            when (val current = image) {
                ViewerImage.Loading -> CircularProgressIndicator(color = Color.White)

                ViewerImage.Unavailable ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier =
                            Modifier.clip(CircleShape)
                                .clickable(role = Role.Button) { retryTick++ }
                                .padding(horizontal = 24.dp, vertical = 16.dp)
                                .testTag("attachment_viewer_retry"),
                    ) {
                        Icon(
                            imageVector = AppIcons.BrokenImage,
                            contentDescription =
                                stringResource(R.string.attachment_image_unavailable),
                            tint = Color.White,
                            modifier = Modifier.size(48.dp),
                        )
                        Text(
                            text = stringResource(R.string.inline_image_tap_retry),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                        )
                    }

                is ViewerImage.Loaded -> ZoomableImage(current.bitmap)
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .systemBarsPadding()
                        .padding(12.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.18f))
                        .clickable(onClick = onDismiss)
                        .testTag("attachment_viewer_close"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close_image),
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun ZoomableImage(bitmap: Bitmap) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Image(
        bitmap = remember(bitmap) { bitmap.asImageBitmap() },
        contentDescription = stringResource(R.string.attachment_ready),
        contentScale = ContentScale.Fit,
        modifier =
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                        // Panning only makes sense once zoomed in; at rest the image stays centred.
                        offset = if (scale == 1f) Offset.Zero else offset + pan
                    }
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
                .testTag("attachment_viewer_image"),
    )
}
