package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.ArtifactsResponse
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonRollbackRequest
import com.appevol.agentsterm.data.DaemonUpdateRequest
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.ErrorResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.PublishArtifactGistRequest
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.SendStdinRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SingleArtifactResponse
import com.appevol.agentsterm.data.SingleTabResponse
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabsResponse
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WsServerEnvelope
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.updates.OUTDATED_DAEMON_ENDPOINT_ERROR
import com.appevol.agentsterm.updates.isUnknownEndpointResponse
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

const val HTTP_UNAUTHORIZED = 401
const val HTTP_FORBIDDEN = 403
const val HTTP_NOT_FOUND = 404
private const val DEFAULT_ATTACHMENT_READ_TIMEOUT_MS = 10_000L
private const val ATTACHMENT_DOWNLOAD_MAX_ATTEMPTS = 2

fun isAuthStatusCode(statusCode: Int?): Boolean =
    statusCode == HTTP_UNAUTHORIZED || statusCode == HTTP_FORBIDDEN

class HttpStatusException(
    val statusCode: Int,
    message: String,
    val isUnknownEndpoint: Boolean = isUnknownEndpointResponse(statusCode, message),
    val errorCode: String? = null,
) : IOException(message)

val Throwable.isAuthError: Boolean
    get() = this is HttpStatusException && isAuthStatusCode(statusCode)

val Throwable.isUnknownEndpointError: Boolean
    get() = this is HttpStatusException && isUnknownEndpoint

internal fun recordWebSocketFailure(
    debugRecorder: DebugRecorder?,
    reason: String,
    httpStatusCode: Int?,
    isInForeground: Boolean,
) {
    if (debugRecorder == null) return
    if (!isInForeground && !isAuthStatusCode(httpStatusCode)) {
        debugRecorder.record(
            category = "ws",
            event = "ws_background_closed",
            detail = "WebSocket closed while backgrounded: $reason",
        )
    } else {
        debugRecorder.record(
            category = "error",
            event = "ws_failure",
            detail = "WebSocket failure: $reason",
        )
    }
}

open class AgentsTermApiClient(
    private val debugRecorder: DebugRecorder? = null,
    attachmentReadTimeoutMs: Long = DEFAULT_ATTACHMENT_READ_TIMEOUT_MS,
    baseClient: OkHttpClient? = null,
) {
    @Volatile internal var isAppInForeground: () -> Boolean = { true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    internal val httpClient: OkHttpClient =
        (baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

    private val attachmentDownloadClient =
        httpClient.newBuilder().readTimeout(attachmentReadTimeoutMs, TimeUnit.MILLISECONDS).build()

    private fun buildApiUrl(
        config: ConnectionConfig,
        vararg pathSegments: String,
        queryParams: Map<String, String> = emptyMap(),
    ): HttpUrl {
        val base = config.httpBaseUrl().toHttpUrlOrNull() ?: throw IOException("Invalid host URL")
        return base
            .newBuilder()
            .apply {
                for (segment in pathSegments) {
                    addPathSegment(segment)
                }
                for ((name, value) in queryParams) {
                    addQueryParameter(name, value)
                }
            }
            .build()
    }

    private fun Request.Builder.withAuth(config: ConnectionConfig): Request.Builder {
        if (config.token.isNotBlank()) {
            header("Authorization", "Bearer ${config.token.trim()}")
        }
        return this
    }

    private fun handleJsonResponse(
        resp: Response,
        endpoint: String,
        startMs: Long,
        logPayload: Boolean,
    ): String {
        val durationMs = System.currentTimeMillis() - startMs
        val bodyStr = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) {
            val parsedErr = runCatching {
                decodeAgentsTermJson<ErrorResponse>(bodyStr)
            }
                .getOrNull()
            val errMsg = parsedErr?.error ?: "HTTP ${resp.code}: ${resp.message}"
            val errCode = parsedErr?.code
            debugRecorder?.record(
                category = "http",
                event = "http_error",
                detail = "$endpoint -> ${resp.code} (${durationMs}ms): $errMsg",
                payload = if (logPayload) bodyStr else null,
            )
            if (isUnknownEndpointResponse(resp.code, errMsg)) {
                throw HttpStatusException(
                    statusCode = resp.code,
                    message = OUTDATED_DAEMON_ENDPOINT_ERROR,
                    isUnknownEndpoint = true,
                    errorCode = errCode,
                )
            }
            throw HttpStatusException(resp.code, errMsg, errorCode = errCode)
        }
        debugRecorder?.record(
            category = "http",
            event = "http_ok",
            detail = "$endpoint -> ${resp.code} (${durationMs}ms, ${bodyStr.length}B)",
        )
        return bodyStr
    }

    private suspend fun executeRawJson(
        request: Request,
        logPayload: Boolean = true,
    ): String = suspendCancellableCoroutine { cont ->
        val startMs = System.currentTimeMillis()
        val endpoint = "${request.method} ${request.url.encodedPath}"
        val call = httpClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled() || !cont.isActive) return
                    val durationMs = System.currentTimeMillis() - startMs
                    debugRecorder?.record(
                        category = "http",
                        event = "http_exception",
                        detail =
                            "$endpoint failed (${durationMs}ms): ${e.message ?: e::class.java.simpleName}",
                    )
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bodyStr = response.use { resp ->
                            handleJsonResponse(resp, endpoint, startMs, logPayload)
                        }
                        if (cont.isActive) cont.resume(bodyStr)
                    } catch (err: HttpStatusException) {
                        if (cont.isActive) cont.resumeWithException(err)
                    } catch (err: IOException) {
                        if (call.isCanceled() || !cont.isActive) return
                        val durationMs = System.currentTimeMillis() - startMs
                        debugRecorder?.record(
                            category = "http",
                            event = "http_exception",
                            detail =
                                "$endpoint failed (${durationMs}ms): ${err.message ?: err::class.java.simpleName}",
                        )
                        if (cont.isActive) cont.resumeWithException(err)
                    }
                }
            },
        )
    }

    private suspend inline fun <reified T> executeJson(
        request: Request,
        logPayload: Boolean = true,
    ): T {
        val bodyStr = executeRawJson(request, logPayload)
        return decodeAgentsTermJson(bodyStr)
    }

    suspend fun getInfo(config: ConnectionConfig): ServerInfo {
        val req =
            Request.Builder().url(buildApiUrl(config, "api", "info")).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun getDaemonUpdateStatus(config: ConnectionConfig): DaemonUpdateStatus {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "daemon", "update"))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    open suspend fun startDaemonUpdate(
        config: ConnectionConfig,
        body: DaemonUpdateRequest,
    ): DaemonUpdateStatus {
        val json = encodeAgentsTermJson(body)
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "daemon", "update"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson(req)
    }

    open suspend fun cancelDaemonUpdate(config: ConnectionConfig): DaemonUpdateStatus {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "daemon", "update"))
                .withAuth(config)
                .delete()
                .build()
        return executeJson(req)
    }

    open suspend fun rollbackDaemon(
        config: ConnectionConfig,
        body: DaemonRollbackRequest = DaemonRollbackRequest(whenBusy = "force"),
    ): DaemonUpdateStatus {
        val json = encodeAgentsTermJson(body)
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "daemon", "rollback"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson(req)
    }

    open suspend fun getAgentModels(
        config: ConnectionConfig,
        agent: String,
        refresh: Boolean = false,
    ): AgentModelsResponse {
        val url =
            buildApiUrl(
                config,
                "api",
                "agents",
                agent,
                "models",
                queryParams = if (refresh) mapOf("refresh" to "1") else emptyMap(),
            )
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun getAgentUsage(
        config: ConnectionConfig,
        agent: String,
    ): AgentUsageResponse {
        val url = buildApiUrl(config, "api", "agents", agent, "usage")
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    suspend fun listTabs(config: ConnectionConfig): TabsResponse {
        val req =
            Request.Builder().url(buildApiUrl(config, "api", "tabs")).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun createTab(config: ConnectionConfig, body: CreateTabRequest): TabRecord {
        val json = encodeAgentsTermJson(body)
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson<SingleTabResponse>(req).tab
    }

    /** Opens a terminal tab that runs the sign-in command of [tabId]'s agent. */
    open suspend fun openSignInTab(config: ConnectionConfig, tabId: String): TabRecord {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "sign-in"))
                .withAuth(config)
                .post(ByteArray(0).toRequestBody(jsonMediaType))
                .build()
        return executeJson<SingleTabResponse>(req).tab
    }

    open suspend fun updateTab(
        config: ConnectionConfig,
        tabId: String,
        body: UpdateTabRequest,
    ): TabRecord {
        val json = encodeAgentsTermJson(body)
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId))
                .withAuth(config)
                .patch(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson<SingleTabResponse>(req).tab
    }

    open suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId))
                .withAuth(config)
                .delete()
                .build()
        return executeJson(req)
    }

    open suspend fun listClosedTabs(config: ConnectionConfig): ClosedTabsResponse {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", "closed"))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    open suspend fun reviveClosedTab(config: ConnectionConfig, tabId: String): ReviveTabResponse {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", "closed", tabId, "revive"))
                .withAuth(config)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
        return executeJson(req)
    }

    open suspend fun getTabMessages(
        config: ConnectionConfig,
        tabId: String,
        afterSeq: Long? = null,
        before: String? = null,
        limit: Int? = null,
    ): TabMessagesResponse {
        val query = buildMap {
            afterSeq?.takeIf { it >= 0L }?.let { put("afterSeq", it.toString()) }
            before?.takeIf { it.isNotBlank() }?.let { put("before", it) }
            limit?.takeIf { it > 0 }?.let { put("limit", it.toString()) }
        }
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "messages", queryParams = query))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    open suspend fun getToolCallDetails(
        config: ConnectionConfig,
        tabId: String,
        messageId: String,
        toolCallId: String,
    ): ToolCallItem {
        val req =
            Request.Builder()
                .url(
                    buildApiUrl(
                        config,
                        "api",
                        "tabs",
                        tabId,
                        "messages",
                        messageId,
                        "tools",
                        toolCallId,
                    ),
                )
                .withAuth(config)
                .get()
                .build()
        return executeJson<ToolCallResponse>(req).toolCall
    }

    private suspend inline fun <reified T> executeIdempotentPost(
        requestBuilder: Request.Builder,
        allowRetry: Boolean,
    ): T {
        var lastError: IOException? = null
        val maxAttempts = if (allowRetry) 2 else 1
        for (attempt in 1..maxAttempts) {
            val req =
                requestBuilder
                    .build()
                    .newBuilder()
                    .apply {
                        if (attempt > 1) header("Connection", "close")
                    }
                    .build()
            try {
                return executeJson(req)
            } catch (err: HttpStatusException) {
                throw err
            } catch (err: IOException) {
                lastError = err
            }
        }
        throw lastError ?: IOException("Request failed")
    }

    open suspend fun sendMessage(
        config: ConnectionConfig,
        tabId: String,
        text: String,
        overridePermissionMode: String? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        clientMutationId: String? = null,
    ): SendMessageResponse {
        val normalizedMutationId = clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val json =
            encodeAgentsTermJson(
                SendMessageRequest(
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachments = attachmentIds.takeIf { it.isNotEmpty() },
                    skills = skills.takeIf { it.isNotEmpty() },
                    clientMutationId = normalizedMutationId,
                ),
            )
        val reqBuilder =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "messages"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
        return executeIdempotentPost(reqBuilder, allowRetry = normalizedMutationId != null)
    }

    open suspend fun sendStdin(
        config: ConnectionConfig,
        tabId: String,
        data: String? = null,
        eof: Boolean = false,
    ) {
        val json = encodeAgentsTermJson(SendStdinRequest(data = data, eof = eof))
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "stdin"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        executeRawJson(req)
    }

    /** Stores an image on the VM for [tabId]; a message then refers to it by the returned id. */
    open suspend fun uploadAttachment(
        config: ConnectionConfig,
        tabId: String,
        bytes: ByteArray,
        mimeType: String,
    ): MessageAttachment {
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "attachments"))
                .withAuth(config)
                .post(bytes.toRequestBody(mediaType))
                .build()
        return executeJson<UploadAttachmentResponse>(req, logPayload = false).attachment
    }

    open suspend fun downloadAttachment(
        config: ConnectionConfig,
        tabId: String,
        attachmentId: String,
    ): ByteArray {
        var lastError: IOException? = null
        val url = buildApiUrl(config, "api", "tabs", tabId, "attachments", attachmentId)
        for (attempt in 1..ATTACHMENT_DOWNLOAD_MAX_ATTEMPTS) {
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply {
                        // Force a fresh socket on retry so a stalled/half-closed keep-alive
                        // connection is bypassed.
                        if (attempt > 1) header("Connection", "close")
                    }
                    .get()
                    .build()
            try {
                return executeAttachmentDownload(req)
            } catch (err: HttpStatusException) {
                throw err
            } catch (err: IOException) {
                lastError = err
            }
        }
        throw lastError ?: IOException("Attachment download failed")
    }

    open suspend fun listTabArtifacts(
        config: ConnectionConfig,
        tabId: String,
    ): List<HtmlArtifact> {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "artifacts"))
                .withAuth(config)
                .get()
                .build()
        return executeJson<ArtifactsResponse>(req).artifacts
    }

    open suspend fun getArtifact(
        config: ConnectionConfig,
        tabId: String,
        artifactId: String,
    ): HtmlArtifact {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "artifacts", artifactId))
                .withAuth(config)
                .get()
                .build()
        return executeJson<SingleArtifactResponse>(req).artifact
    }

    open suspend fun downloadArtifactContent(
        config: ConnectionConfig,
        tabId: String,
        artifactId: String,
    ): String {
        var lastError: IOException? = null
        val url = buildApiUrl(config, "api", "tabs", tabId, "artifacts", artifactId, "content")
        for (attempt in 1..ATTACHMENT_DOWNLOAD_MAX_ATTEMPTS) {
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply {
                        if (attempt > 1) header("Connection", "close")
                    }
                    .get()
                    .build()
            try {
                return String(executeAttachmentDownload(req), Charsets.UTF_8)
            } catch (err: HttpStatusException) {
                throw err
            } catch (err: IOException) {
                lastError = err
            }
        }
        throw lastError ?: IOException("Artifact download failed")
    }

    open suspend fun publishArtifactGist(
        config: ConnectionConfig,
        tabId: String,
        artifactId: String,
        force: Boolean = false,
    ): PublishArtifactGistResponse {
        val json = encodeAgentsTermJson(PublishArtifactGistRequest(force = force))
        val req =
            Request.Builder()
                .url(
                    buildApiUrl(
                        config,
                        "api",
                        "tabs",
                        tabId,
                        "artifacts",
                        artifactId,
                        "publish-gist",
                    ),
                )
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson(req)
    }

    private suspend fun executeAttachmentDownload(request: Request): ByteArray =
        suspendCancellableCoroutine { cont ->
            val startMs = System.currentTimeMillis()
            val endpoint = "${request.method} ${request.url.encodedPath}"
            val call = attachmentDownloadClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (call.isCanceled() || !cont.isActive) return
                        val durationMs = System.currentTimeMillis() - startMs
                        debugRecorder?.record(
                            category = "http",
                            event = "http_exception",
                            detail =
                                "$endpoint failed (${durationMs}ms): ${e.message ?: e::class.java.simpleName}",
                        )
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                val durationMs = System.currentTimeMillis() - startMs
                                if (!resp.isSuccessful) {
                                    val errMsg = "HTTP ${resp.code}: ${resp.message}"
                                    debugRecorder?.record(
                                        category = "http",
                                        event = "http_error",
                                        detail =
                                            "$endpoint -> ${resp.code} (${durationMs}ms): $errMsg",
                                    )
                                    throw HttpStatusException(resp.code, errMsg)
                                }
                                val bytes =
                                    resp.body?.bytes()
                                        ?: throw IOException("Empty attachment response")
                                debugRecorder?.record(
                                    category = "http",
                                    event = "http_ok",
                                    detail =
                                        "$endpoint -> ${resp.code} (${durationMs}ms, ${bytes.size}B)",
                                )
                                if (cont.isActive) cont.resume(bytes)
                            }
                        } catch (err: HttpStatusException) {
                            if (cont.isActive) cont.resumeWithException(err)
                        } catch (err: IOException) {
                            if (call.isCanceled() || !cont.isActive) return
                            val durationMs = System.currentTimeMillis() - startMs
                            debugRecorder?.record(
                                category = "http",
                                event = "http_exception",
                                detail =
                                    "$endpoint failed (${durationMs}ms): ${err.message ?: err::class.java.simpleName}",
                            )
                            if (cont.isActive) cont.resumeWithException(err)
                        }
                    }
                },
            )
        }

    open suspend fun interruptTab(
        config: ConnectionConfig,
        tabId: String,
        processQueue: Boolean = false,
        text: String? = null,
        overridePermissionMode: String? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        clientMutationId: String? = null,
    ): TabRecord? {
        val normalizedMutationId = clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val json =
            encodeAgentsTermJson(
                InterruptTabRequest(
                    processQueue = processQueue,
                    text = text?.trim()?.takeIf { it.isNotEmpty() },
                    overridePermissionMode = overridePermissionMode,
                    attachments = attachmentIds.takeIf { it.isNotEmpty() },
                    skills = skills.takeIf { it.isNotEmpty() },
                    clientMutationId = normalizedMutationId,
                ),
            )
        val reqBuilder =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "interrupt"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
        return executeIdempotentPost<QueueActionResponse>(
                reqBuilder,
                allowRetry = normalizedMutationId != null,
            )
            .tab
    }

    open suspend fun removeQueuedMessage(
        config: ConnectionConfig,
        tabId: String,
        queuedId: String,
    ): TabRecord? {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "queue", queuedId))
                .withAuth(config)
                .delete()
                .build()
        return executeJson<QueueActionResponse>(req).tab
    }

    open suspend fun markRead(config: ConnectionConfig, tabId: String) {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "read"))
                .withAuth(config)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
        executeRawJson(req)
    }

    open suspend fun listDirectories(config: ConnectionConfig, path: String?): FsListResponse {
        val url =
            buildApiUrl(
                config,
                "api",
                "fs",
                queryParams = if (!path.isNullOrBlank()) mapOf("path" to path) else emptyMap(),
            )
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    suspend fun uploadDebugDump(
        config: ConnectionConfig,
        body: DebugDumpUploadRequest,
    ): DebugDumpUploadResponse {
        val json = encodeAgentsTermJson(body)
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "debug", "dumps"))
                .withAuth(config)
                .post(json.toRequestBody(jsonMediaType))
                .build()
        return executeJson(req, logPayload = false)
    }

    open fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEnvelope) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket {
        val req = Request.Builder().url(config.wsUrl()).withAuth(config).build()

        debugRecorder?.record(
            category = "ws",
            event = "ws_connecting",
            detail = "Opening WebSocket to ${config.host}:${config.port}/ws",
        )

        val closedNotified = AtomicBoolean(false)
        val frameLogAggregator = WsFrameLogAggregator(debugRecorder)
        debugRecorder?.setPendingFlush(frameLogAggregator::flush)
        fun notifyClosedOnce(reason: String?, httpStatusCode: Int? = null) {
            if (closedNotified.compareAndSet(false, true)) {
                onClosed(reason, httpStatusCode)
            }
        }

        return httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val negotiatedExt =
                        response.header("Sec-WebSocket-Extensions")?.trim()?.takeIf {
                            it.isNotEmpty()
                        }
                    val extSuffix = negotiatedExt?.let { ", ext=$it" }.orEmpty()
                    debugRecorder?.record(
                        category = "ws",
                        event = "ws_open",
                        detail = "WebSocket connected (HTTP ${response.code}$extSuffix)",
                    )
                    onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching {
                        appTrace(AppTrace.WS_DECODE_ENVELOPE) {
                            decodeAgentsTermJson<WsServerEnvelope>(text)
                        }
                    }
                        .onSuccess { env ->
                            frameLogAggregator.onFrame(env, text)
                            onEvent(env)
                        }
                        .onFailure { err ->
                            debugRecorder?.record(
                                category = "error",
                                event = "ws_decode_failed",
                                detail =
                                    "Failed to decode WS frame: ${err.message ?: err::class.java.simpleName}",
                                payload = text,
                            )
                        }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    frameLogAggregator.flush()
                    debugRecorder?.record(
                        category = "ws",
                        event = "ws_closing",
                        detail =
                            "WebSocket closing (code=$code, reason=${reason.ifBlank { "none" }})",
                    )
                    webSocket.close(1000, null)
                    notifyClosedOnce(reason.ifBlank { null })
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    frameLogAggregator.flush()
                    debugRecorder?.record(
                        category = "ws",
                        event = "ws_closed",
                        detail =
                            "WebSocket closed (code=$code, reason=${reason.ifBlank { "none" }})",
                    )
                    notifyClosedOnce(reason.ifBlank { null })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    frameLogAggregator.flush()
                    val codeMsg = response?.let { "HTTP ${it.code}: ${it.message}" }
                    val reason = codeMsg ?: t.message ?: "Connection lost"
                    recordWebSocketFailure(
                        debugRecorder = debugRecorder,
                        reason = reason,
                        httpStatusCode = response?.code,
                        isInForeground = isAppInForeground(),
                    )
                    notifyClosedOnce(reason, response?.code)
                }
            },
        )
    }
}

/**
 * Keeps WebSocket telemetry from flooding the [DebugRecorder] ring buffer (#33, #188).
 *
 * Routine high-frequency frames are only counted and written as one `ws_frame_batch` summary per
 * window, without payload:
 * - `message_delta` streaming text,
 * - `tab_updated` that does not change the tab's status (progress text, `updatedAt`, unread),
 * - `tool_update` for a tool that is running or finished normally,
 * - `model_throughput` and `app_state_request` (the debug CLI command is logged separately as
 *   `app_state_command`).
 *
 * Every other frame (tab created/deleted, messages created/updated, tab status changes, failed
 * tools, unknown types) is still recorded as its own `ws_event` with a short payload.
 */
internal class WsFrameLogAggregator(
    private val debugRecorder: DebugRecorder?,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var frames = 0
    private var deltas = 0
    private var textChars = 0
    private var thinkingChars = 0
    private var tabUpdates = 0
    private var toolUpdates = 0
    private var throughput = 0
    private var appStateRequests = 0
    private val tabIds = LinkedHashSet<String>()
    private var windowStartMs = 0L
    private val lastTabStatus = HashMap<String, String>()

    fun onFrame(env: WsServerEnvelope, rawText: String) {
        if (debugRecorder == null) return
        if (isRoutine(env)) {
            countRoutine(env)
        } else {
            debugRecorder.record(
                category = "ws",
                event = "ws_event",
                detail = describe(env),
                payload = rawText,
                payloadLimit = EVENT_PAYLOAD_CHARS,
            )
        }
    }

    fun flush() {
        if (debugRecorder == null) return
        val summary: String
        val ts: Long
        synchronized(lock) {
            if (frames == 0) return
            ts = clockMs()
            summary = drainSummaryLocked(ts)
        }
        debugRecorder.record(category = "ws", event = BATCH_EVENT, detail = summary, ts = ts)
    }

    private fun isRoutine(env: WsServerEnvelope): Boolean =
        when (env.type) {
            "message_delta",
            "model_throughput",
            "app_state_request" -> true

            "tool_update" -> env.toolCall?.status in ROUTINE_TOOL_STATUSES

            "tab_updated" -> {
                val tab = env.tab
                if (tab == null) {
                    false
                } else {
                    synchronized(lock) { lastTabStatus.put(tab.id, tab.status) == tab.status }
                }
            }

            "tab_status" -> {
                val tabId = env.tabId
                val status = env.status
                if (tabId.isNullOrBlank() || status.isNullOrBlank()) {
                    false
                } else {
                    synchronized(lock) { lastTabStatus.put(tabId, status) == status }
                }
            }

            else -> false
        }

    private fun countRoutine(env: WsServerEnvelope) {
        val summary: String?
        val ts: Long
        synchronized(lock) {
            val now = clockMs()
            if (frames == 0) windowStartMs = now
            frames++
            when (env.type) {
                "message_delta" -> {
                    deltas++
                    textChars += env.textDelta?.length ?: 0
                    thinkingChars += env.thinkingDelta?.length ?: 0
                }

                "tab_updated",
                "tab_status" -> tabUpdates++

                "tool_update" -> toolUpdates++

                "model_throughput" -> throughput++

                "app_state_request" -> appStateRequests++
            }
            (env.tabId ?: env.tab?.id)?.takeIf { it.isNotBlank() }?.let { tabIds.add(it) }
            if (now - windowStartMs >= flushIntervalMs) {
                summary = drainSummaryLocked(now)
                ts = now
            } else {
                summary = null
                ts = 0L
            }
        }
        if (summary != null) {
            debugRecorder?.record(category = "ws", event = BATCH_EVENT, detail = summary, ts = ts)
        }
    }

    private fun drainSummaryLocked(nowMs: Long): String {
        val elapsedMs = (nowMs - windowStartMs).coerceAtLeast(0L)
        val detail = buildString {
            append("frames=").append(frames)
            if (deltas > 0)
                append(" deltas=").append(deltas).append(" textChars=").append(textChars)
            if (thinkingChars > 0) append(" thinkingChars=").append(thinkingChars)
            if (tabUpdates > 0) append(" tabUpdates=").append(tabUpdates)
            if (toolUpdates > 0) append(" toolUpdates=").append(toolUpdates)
            if (throughput > 0) append(" throughput=").append(throughput)
            if (appStateRequests > 0) append(" appStateRequests=").append(appStateRequests)
            append(" tabs=").append(tabIds.size)
            append(" windowMs=").append(elapsedMs)
        }
        frames = 0
        deltas = 0
        textChars = 0
        thinkingChars = 0
        tabUpdates = 0
        toolUpdates = 0
        throughput = 0
        appStateRequests = 0
        tabIds.clear()
        windowStartMs = nowMs
        return detail
    }

    private fun describe(env: WsServerEnvelope): String = buildString {
        append("type=${env.type}")
        env.tabId?.takeIf { it.isNotBlank() }?.let { append(" tab=$it") }
        env.messageId?.takeIf { it.isNotBlank() }?.let { append(" msg=$it") }
        env.tab?.let { append(" tabStatus=${it.status}") }
            ?: env.status?.takeIf { it.isNotBlank() }?.let { append(" tabStatus=$it") }
        env.message?.let { append(" msgStatus=${it.status}") }
        env.toolCall?.let { append(" tool=${it.name}:${it.status}") }
    }

    companion object {
        const val BATCH_EVENT = "ws_frame_batch"
        private const val DEFAULT_FLUSH_INTERVAL_MS = 10_000L
        private const val EVENT_PAYLOAD_CHARS = 512
        private val ROUTINE_TOOL_STATUSES = setOf("running", "done")
    }
}
