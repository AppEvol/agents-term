package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.appevol.agentsterm.R
import com.appevol.agentsterm.attachments.VmInlineImageOutcome
import com.appevol.agentsterm.attachments.VmInlineImageStore
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.MarkdownInlineImageLoader
import com.appevol.agentsterm.ui.markdown.MarkdownInlineImageResult
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loads VM-local inline images referenced in agent Markdown; absent in standalone previews. */
val LocalVmInlineImages = staticCompositionLocalOf<VmInlineImageStore?> { null }

private const val INLINE_SHARED_FOLDER = "shared_attachments"
private const val INLINE_SHARED_MAX_AGE_MS = 24L * 60 * 60 * 1000
private const val INLINE_FILE_PROVIDER_SUFFIX = ".debugfileprovider"
private const val INLINE_MAX_ZOOM = 5f
private const val INLINE_DOUBLE_TAP_ZOOM = 2.5f
private val INLINE_UNSAFE_FILENAME = Regex("[^A-Za-z0-9._-]")

@Immutable
internal data class OpenInlineImageState(
    val path: String,
    val caption: String?,
)

@Composable
internal fun rememberTabInlineImageLoader(
    tabId: String,
    onOpenImage: (path: String, caption: String?) -> Unit,
): MarkdownInlineImageLoader? {
    val store = LocalVmInlineImages.current ?: return null
    return remember(store, tabId, onOpenImage) {
        TabVmInlineImageLoader(store = store, tabId = tabId, onOpen = onOpenImage)
    }
}

private class TabVmInlineImageLoader(
    private val store: VmInlineImageStore,
    private val tabId: String,
    private val onOpen: (path: String, caption: String?) -> Unit,
) : MarkdownInlineImageLoader {
    override fun cachedPreview(path: String): MarkdownInlineImageResult? =
        store.cachedPreview(tabId, path)?.toMarkdownResult()

    override fun needsPreviewRevalidation(path: String, reconnectNonce: Int): Boolean =
        store.needsPreviewRevalidation(tabId, path, reconnectNonce)

    override suspend fun loadPreview(path: String): MarkdownInlineImageResult =
        store.loadPreview(tabId, path).toMarkdownResult()

    override suspend fun loadPreview(
        path: String,
        reconnectNonce: Int,
    ): MarkdownInlineImageResult =
        store.loadPreview(tabId, path, reconnectEpoch = reconnectNonce).toMarkdownResult()

    override suspend fun revalidatePreview(path: String): MarkdownInlineImageResult =
        store.loadPreview(tabId, path, revalidate = true).toMarkdownResult()

    override suspend fun revalidatePreview(
        path: String,
        reconnectNonce: Int,
    ): MarkdownInlineImageResult =
        store
            .loadPreview(tabId, path, revalidate = true, reconnectEpoch = reconnectNonce)
            .toMarkdownResult()

    override suspend fun loadFull(path: String): MarkdownInlineImageResult =
        store.loadFull(tabId, path).toMarkdownResult()

    override fun onOpenImage(path: String, caption: String?) {
        onOpen(path, caption)
    }
}

private fun VmInlineImageOutcome.toMarkdownResult(): MarkdownInlineImageResult =
    when (this) {
        is VmInlineImageOutcome.Loaded -> MarkdownInlineImageResult.Loaded(bitmap.asImageBitmap())
        VmInlineImageOutcome.NotFound -> MarkdownInlineImageResult.NotFound
        is VmInlineImageOutcome.Error -> MarkdownInlineImageResult.Error(message)
    }

@Immutable
private sealed interface InlineViewerState {
    data object Loading : InlineViewerState

    data object Unavailable : InlineViewerState

    @Immutable data class Error(val message: String?) : InlineViewerState

    @Immutable class Loaded(val image: ImageBitmap) : InlineViewerState
}

/**
 * Full-screen pinch/double-tap zoomable viewer for a VM-hosted inline image, with Copy path and
 * Share actions in the top overlay bar.
 */
@Composable
internal fun VmInlineImageViewerDialog(
    tabId: String,
    target: OpenInlineImageState,
    onDismiss: () -> Unit,
) {
    val store = LocalVmInlineImages.current
    val reconnectNonce = LocalMediaReconnectNonce.current ?: 0
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var retryTick by remember(store, tabId, target.path) { mutableIntStateOf(0) }
    var isSharing by remember(tabId, target.path) { mutableStateOf(false) }
    var state by
        remember(store, tabId, target.path) {
            mutableStateOf<InlineViewerState>(InlineViewerState.Loading)
        }

    LaunchedEffect(store, tabId, target.path, retryTick, reconnectNonce) {
        if (state is InlineViewerState.Loaded) return@LaunchedEffect
        state = InlineViewerState.Loading
        if (store == null) {
            state = InlineViewerState.Unavailable
            return@LaunchedEffect
        }
        state =
            when (val outcome = store.loadFull(tabId, target.path)) {
                is VmInlineImageOutcome.Loaded ->
                    InlineViewerState.Loaded(outcome.bitmap.asImageBitmap())
                VmInlineImageOutcome.NotFound -> InlineViewerState.Unavailable
                is VmInlineImageOutcome.Error -> InlineViewerState.Error(outcome.message)
            }
    }

    val title =
        remember(target) {
            target.caption?.takeIf { it.isNotBlank() } ?: inlineViewerFileName(target.path)
        }
    val copiedToast = stringResource(R.string.inline_image_path_copied, target.path)
    val shareChooserTitle = stringResource(R.string.inline_image_share_chooser)
    val unavailableToast = stringResource(R.string.attachment_image_unavailable)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxSize().background(Color.Black).testTag("inline_image_viewer"),
        ) {
            when (val current = state) {
                InlineViewerState.Loading -> CircularProgressIndicator(color = Color.White)

                InlineViewerState.Unavailable ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Icon(
                            imageVector = AppIcons.BrokenImage,
                            contentDescription =
                                stringResource(R.string.attachment_image_unavailable),
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(48.dp),
                        )
                        Text(
                            text = stringResource(R.string.attachment_image_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.85f),
                        )
                    }

                is InlineViewerState.Error ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier =
                            Modifier.clip(CircleShape)
                                .clickable(role = Role.Button) { retryTick++ }
                                .padding(horizontal = 24.dp, vertical = 16.dp),
                    ) {
                        Icon(
                            imageVector = AppIcons.BrokenImage,
                            contentDescription =
                                stringResource(R.string.attachment_image_unavailable),
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(44.dp),
                        )
                        Text(
                            text = stringResource(R.string.inline_image_tap_retry),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                        )
                    }

                is InlineViewerState.Loaded ->
                    ZoomableInlineImage(
                        loaded = current,
                        contentDescription = title,
                    )
            }

            InlineViewerTopBar(
                title = title,
                path = target.path,
                canShare = store != null && state is InlineViewerState.Loaded && !isSharing,
                onCopyPath = {
                    clipboard.setText(AnnotatedString(target.path))
                    Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                },
                onShare = {
                    val imageStore = store ?: return@InlineViewerTopBar
                    scope.launch {
                        isSharing = true
                        try {
                            val cached = imageStore.bytesForShare(tabId, target.path)
                            if (cached == null) {
                                Toast.makeText(context, unavailableToast, Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            val exportedFile =
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        exportInlineImageCacheFile(
                                            context = context,
                                            path = target.path,
                                            bytes = cached.bytes,
                                        )
                                    }
                                        .getOrNull()
                                }
                            val ok =
                                exportedFile != null &&
                                    shareInlineImageFile(
                                        context = context,
                                        file = exportedFile,
                                        mimeType = cached.mimeType,
                                        chooserTitle = shareChooserTitle,
                                    )
                            if (!ok) {
                                Toast.makeText(context, unavailableToast, Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            isSharing = false
                        }
                    }
                },
                onDismiss = onDismiss,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

@Composable
private fun InlineViewerTopBar(
    title: String,
    path: String,
    canShare: Boolean,
    onCopyPath: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent),
                    ),
                )
                .systemBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (path != title) {
                Text(
                    text = path,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        ViewerIconButton(
            icon = AppIcons.ContentCopy,
            contentDescription = stringResource(R.string.inline_image_copy_path),
            onClick = onCopyPath,
            tag = "inline_image_viewer_copy_path",
        )
        if (canShare) {
            ViewerIconButton(
                icon = Icons.Rounded.Share,
                contentDescription = stringResource(R.string.inline_image_share),
                onClick = onShare,
                tag = "inline_image_viewer_share",
            )
        }
        ViewerIconButton(
            icon = Icons.Rounded.Close,
            contentDescription = stringResource(R.string.action_close_image),
            onClick = onDismiss,
            tag = "inline_image_viewer_close",
        )
    }
}

@Composable
private fun ViewerIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tag: String,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(48.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.16f))
                .clickable(role = Role.Button, onClick = onClick)
                .testTag(tag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ZoomableInlineImage(
    loaded: InlineViewerState.Loaded,
    contentDescription: String,
) {
    var scale by remember(loaded) { mutableFloatStateOf(1f) }
    var offset by remember(loaded) { mutableStateOf(Offset.Zero) }
    Image(
        bitmap = loaded.image,
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        modifier =
            Modifier.fillMaxSize()
                .pointerInput(loaded) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1.05f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = INLINE_DOUBLE_TAP_ZOOM
                            }
                        },
                    )
                }
                .pointerInput(loaded) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, INLINE_MAX_ZOOM)
                        offset = if (scale == 1f) Offset.Zero else offset + pan
                    }
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
                .testTag("inline_image_viewer_image"),
    )
}

internal fun exportInlineImageCacheFile(
    context: Context,
    path: String,
    bytes: ByteArray,
    nowMs: Long = System.currentTimeMillis(),
): File {
    val dir = File(context.cacheDir, INLINE_SHARED_FOLDER).apply { mkdirs() }
    dir.listFiles()?.forEach { old ->
        if (nowMs - old.lastModified() > INLINE_SHARED_MAX_AGE_MS) old.delete()
    }
    val rawName = inlineViewerFileName(path)
    val safeName =
        rawName.replace(INLINE_UNSAFE_FILENAME, "_").trimStart('.').ifEmpty { "image.png" }
    val file = File(dir, "inline_$safeName")
    file.writeBytes(bytes)
    return file
}

private fun shareInlineImageFile(
    context: Context,
    file: File,
    mimeType: String,
    chooserTitle: String,
): Boolean {
    val uri =
        FileProvider.getUriForFile(context, context.packageName + INLINE_FILE_PROVIDER_SUFFIX, file)
    val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
            type = mimeType.ifBlank { "image/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    val chooser =
        Intent.createChooser(shareIntent, chooserTitle).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return runCatching { context.startActivity(chooser) }.isSuccess
}

private fun inlineViewerFileName(path: String): String {
    val clean = path.substringBefore('#').trimEnd('/')
    val slash = clean.lastIndexOf('/')
    return if (slash >= 0 && slash < clean.lastIndex) clean.substring(slash + 1) else clean
}
