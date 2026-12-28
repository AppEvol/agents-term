package com.appevol.agentsterm.attachments

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.displayName
import com.appevol.agentsterm.data.formatAttachmentCount
import com.appevol.agentsterm.data.isPreviewableImage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PendingAttachmentState {
    Uploading,
    Ready,
    Failed,
}

/** An image or file the user attached to the message they are composing, not sent yet. */
data class PendingAttachment(
    val localId: String,
    val state: PendingAttachmentState,
    val thumbnail: Bitmap? = null,
    val uploaded: MessageAttachment? = null,
    val error: String? = null,
    val fileName: String? = null,
    val bytes: Long? = null,
    val mimeType: String? = null,
    val isImage: Boolean = true,
)

/**
 * Holds the images and files attached to each tab's unsent message. Each attachment is prepared and
 * uploaded to the VM as soon as it is added, so sending the message only has to refer to it by id.
 */
class AttachmentController(
    private val scope: CoroutineScope,
    /**
     * Opens an image right away, on the calling thread, and returns the slower work of reading and
     * preparing it. Opening early matters because the permission to read a pasted or
     * keyboard-inserted image can end as soon as the paste has been handled.
     */
    private val open: (Uri, AttachmentLimits) -> (() -> PreparedImage),
    /** Opens an arbitrary file picked from the document picker without recompressing it. */
    private val openFile: (Uri, AttachmentLimits) -> (() -> PreparedAttachment) = { uri, limits ->
        val img = open(uri, limits)
        val loader: () -> PreparedAttachment = {
            val prepared = img()
            PreparedAttachment(
                bytes = prepared.bytes,
                mimeType = prepared.mimeType,
                fileName = uri.lastPathSegment,
                thumbnail = prepared.thumbnail,
            )
        }
        loader
    },
    private val upload:
        suspend (
            tabId: String,
            bytes: ByteArray,
            mimeType: String,
            fileName: String?,
        ) -> Result<MessageAttachment>,
    private val onError: (String) -> Unit,
    private val onUploaded: (MessageAttachment, Bitmap) -> Unit = { _, _ -> },
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val uploadStream:
        (suspend (
            tabId: String,
            body: AttachmentUploadBody.Streaming,
            mimeType: String,
            fileName: String?,
        ) -> Result<MessageAttachment>)? =
        null,
    private val resolveMimeType: (Uri) -> String? = { null },
    private val resolveFileName: (Uri) -> String? = { null },
) {
    private val _pendingByTab = MutableStateFlow<Map<String, List<PendingAttachment>>>(emptyMap())
    val pendingByTab: StateFlow<Map<String, List<PendingAttachment>>> = _pendingByTab.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val nextLocalId = AtomicLong(0L)

    fun attach(tabId: String, uris: List<Uri>, limits: AttachmentLimits) {
        attachInternal(tabId, uris, limits, isFilePicker = false)
    }

    fun attachFiles(tabId: String, uris: List<Uri>, limits: AttachmentLimits) {
        attachInternal(tabId, uris, limits, isFilePicker = true)
    }

    private fun attachInternal(
        tabId: String,
        uris: List<Uri>,
        limits: AttachmentLimits,
        isFilePicker: Boolean,
    ) {
        if (uris.isEmpty()) return
        val room = limits.maxPerMessage - _pendingByTab.value[tabId].orEmpty().size
        if (uris.size > room) {
            onError("A message can have at most ${formatAttachmentCount(limits.maxPerMessage)}")
        }
        uris.take(room.coerceAtLeast(0)).forEach { uri ->
            val useFilePipeline = isFilePicker || isNonImageMedia(uri)
            startUpload(tabId, uri, limits, useFilePipeline)
        }
    }

    private fun isNonImageMedia(uri: Uri): Boolean {
        val mime = runCatching { resolveMimeType(uri) }.getOrNull()?.trim().orEmpty()
        return mime.isNotEmpty() && !mime.startsWith("image/", ignoreCase = true)
    }

    private fun startUpload(
        tabId: String,
        uri: Uri,
        limits: AttachmentLimits,
        isFilePicker: Boolean,
    ) {
        val localId = "local_${nextLocalId.incrementAndGet()}"
        val initialFileName =
            if (isFilePicker) {
                runCatching { resolveFileName(uri) }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: fallbackNameFor(uri)
            } else {
                null
            }
        _pendingByTab.update { all ->
            all +
                (tabId to
                    all[tabId].orEmpty() +
                        PendingAttachment(
                            localId = localId,
                            state = PendingAttachmentState.Uploading,
                            fileName = initialFileName,
                            isImage = !isFilePicker,
                        ))
        }
        val source = openSource(uri, limits, isFilePicker)
        jobs[localId] = scope.launch {
            var prepared: PreparedAttachment? = null
            try {
                // Reading and scaling is blocking work, so nothing in it can swallow this
                // coroutine's cancellation.
                val ready =
                    withContext(workDispatcher) { runCatching { source() } }
                        .getOrElse {
                            return@launch fail(tabId, localId, prepareFailure(it, isFilePicker))
                        }
                prepared = ready
                markPrepared(tabId, localId, ready)
                uploadPrepared(tabId, ready)
                    .fold(
                        onSuccess = { uploaded ->
                            markUploaded(tabId, localId, ready, uploaded)
                        },
                        onFailure = {
                            val label = if (isFilePicker) "File" else "Image"
                            fail(
                                tabId,
                                localId,
                                "$label upload failed: ${it.message ?: it::class.java.simpleName}",
                            )
                        },
                    )
            } finally {
                prepared?.closeQuietly()
                jobs.remove(localId)
            }
        }
    }

    private suspend fun uploadPrepared(
        tabId: String,
        prepared: PreparedAttachment,
    ): Result<MessageAttachment> =
        when (val body = prepared.body) {
            is AttachmentUploadBody.InMemory ->
                upload(tabId, body.bytes, prepared.mimeType, prepared.fileName)
            is AttachmentUploadBody.Streaming -> {
                val streamer = uploadStream
                if (streamer != null) {
                    streamer(tabId, body, prepared.mimeType, prepared.fileName)
                } else {
                    Result.failure(IllegalStateException("Streaming upload is not configured"))
                }
            }
        }

    private fun openSource(
        uri: Uri,
        limits: AttachmentLimits,
        isFilePicker: Boolean,
    ): () -> PreparedAttachment {
        if (isFilePicker) return openFile(uri, limits)
        val imgSource = open(uri, limits)
        val loader: () -> PreparedAttachment = {
            val prepared = imgSource()
            PreparedAttachment(
                bytes = prepared.bytes,
                mimeType = prepared.mimeType,
                fileName = null,
                thumbnail = prepared.thumbnail,
            )
        }
        return loader
    }

    private fun markPrepared(tabId: String, localId: String, prepared: PreparedAttachment) {
        replace(tabId, localId) {
            it.copy(
                thumbnail = prepared.thumbnail,
                fileName = prepared.fileName ?: it.fileName,
                bytes = prepared.sizeBytes ?: it.bytes,
                mimeType = prepared.mimeType,
                isImage = prepared.thumbnail != null,
            )
        }
    }

    private fun markUploaded(
        tabId: String,
        localId: String,
        prepared: PreparedAttachment,
        uploaded: MessageAttachment,
    ) {
        prepared.thumbnail?.let { thumb -> onUploaded(uploaded, thumb) }
        replace(tabId, localId) {
            it.copy(
                state = PendingAttachmentState.Ready,
                uploaded = uploaded,
                fileName = uploaded.displayName,
                bytes = uploaded.bytes.takeIf { b -> b > 0L } ?: it.bytes,
                mimeType = uploaded.mimeType.ifBlank { it.mimeType },
                isImage = uploaded.isPreviewableImage && it.thumbnail != null,
            )
        }
    }

    private fun fallbackNameFor(uri: Uri): String? =
        uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.trim()?.takeIf {
            it.isNotEmpty()
        }

    private fun prepareFailure(err: Throwable, isFilePicker: Boolean): String =
        when (err) {
            is AttachmentException ->
                err.message
                    ?: if (isFilePicker) {
                        "That file could not be attached"
                    } else {
                        "That image could not be attached"
                    }
            else -> {
                val noun = if (isFilePicker) "file" else "image"
                "That $noun could not be attached: ${err.message ?: err::class.java.simpleName}"
            }
        }

    private fun fail(tabId: String, localId: String, reason: String) {
        replace(tabId, localId) { it.copy(state = PendingAttachmentState.Failed, error = reason) }
        onError(reason)
    }

    private fun replace(
        tabId: String,
        localId: String,
        change: (PendingAttachment) -> PendingAttachment,
    ) {
        _pendingByTab.update { all ->
            val list = all[tabId] ?: return@update all
            all + (tabId to list.map { if (it.localId == localId) change(it) else it })
        }
    }

    fun remove(tabId: String, localId: String) {
        jobs.remove(localId)?.cancel()
        _pendingByTab.update { all ->
            val remaining = all[tabId].orEmpty().filterNot { it.localId == localId }
            if (remaining.isEmpty()) all - tabId else all + (tabId to remaining)
        }
    }

    /**
     * Replaces [tabId]'s pending attachments with already-uploaded attachments (e.g. for editing).
     */
    fun seedReady(tabId: String, attachments: List<MessageAttachment>) {
        clear(tabId)
        if (attachments.isEmpty()) return
        val seeded = attachments.map { att ->
            PendingAttachment(
                localId = "existing_${att.id}",
                state = PendingAttachmentState.Ready,
                uploaded = att,
                fileName = att.displayName,
                bytes = att.bytes.takeIf { it > 0L },
                mimeType = att.mimeType.ifBlank { null },
                isImage = false,
            )
        }
        _pendingByTab.update { all -> all + (tabId to seeded) }
    }

    /** Returns ready uploaded attachments for [tabId] without clearing them. */
    fun readyAttachments(tabId: String): List<MessageAttachment> =
        _pendingByTab.value[tabId].orEmpty().mapNotNull {
            it.uploaded.takeIf { _ -> it.state == PendingAttachmentState.Ready }
        }

    /** Cancels in-flight uploads and clears all pending attachments for [tabId]. */
    fun clear(tabId: String) {
        val current = _pendingByTab.value[tabId].orEmpty()
        current.forEach { item -> jobs.remove(item.localId)?.cancel() }
        _pendingByTab.update { all -> if (tabId in all) all - tabId else all }
    }

    /**
     * Hands over the uploaded attachments of [tabId] for sending and clears them from the composer.
     * Failed attachments are dropped; ones still uploading stay for the next message.
     */
    fun takeReady(tabId: String): List<MessageAttachment> {
        var taken = emptyList<MessageAttachment>()
        _pendingByTab.update { all ->
            val list = all[tabId] ?: return@update all
            taken = list.mapNotNull {
                it.uploaded.takeIf { _ -> it.state == PendingAttachmentState.Ready }
            }
            val remaining = list.filter { it.state == PendingAttachmentState.Uploading }
            if (remaining.isEmpty()) all - tabId else all + (tabId to remaining)
        }
        return taken
    }
}

/** The controller as the app uses it: images and files are read through the content resolver. */
fun attachmentControllerFor(
    context: Context,
    scope: CoroutineScope,
    images: AttachmentImageStore,
    onError: (String) -> Unit,
    uploadStream:
        (suspend (
            tabId: String,
            body: AttachmentUploadBody.Streaming,
            mimeType: String,
            fileName: String?,
        ) -> Result<MessageAttachment>)? =
        null,
    upload:
        suspend (
            tabId: String,
            bytes: ByteArray,
            mimeType: String,
            fileName: String?,
        ) -> Result<MessageAttachment>,
) =
    AttachmentController(
        scope = scope,
        open = { uri, limits ->
            ImageAttachmentPreparer.open(context.contentResolver, uri, limits.maxBytes)
        },
        openFile = { uri, limits ->
            FileAttachmentPreparer.open(context.contentResolver, uri, limits.maxBytes)
        },
        upload = upload,
        onError = onError,
        onUploaded = { attachment, thumbnail ->
            images.rememberThumbnail(attachment.id, thumbnail)
        },
        uploadStream = uploadStream,
        resolveMimeType = { uri ->
            runCatching { context.contentResolver.getType(uri) }.getOrNull()
        },
        resolveFileName = { uri ->
            FileAttachmentPreparer.queryDisplayName(context.contentResolver, uri)
        },
    )
