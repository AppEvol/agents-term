package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AckReminderHandoffRequest
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.ArtifactsResponse
import com.appevol.agentsterm.data.AttachReminderHtmlArtifactRequest
import com.appevol.agentsterm.data.AttachTabNotesRequest
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.CheckConflictsRequest
import com.appevol.agentsterm.data.CheckConflictsResponse
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonRollbackRequest
import com.appevol.agentsterm.data.DaemonUpdateRequest
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteReminderResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.EditMessageRequest
import com.appevol.agentsterm.data.ErrorResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PublishArtifactGistRequest
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.ReminderMediaResponse
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.RemindersResponse
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.SendStdinRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SingleArtifactResponse
import com.appevol.agentsterm.data.SingleMessageResponse
import com.appevol.agentsterm.data.SingleReminderResponse
import com.appevol.agentsterm.data.SingleTabResponse
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabsResponse
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.UpcomingRemindersResponse
import com.appevol.agentsterm.data.UpdateMessageRequest
import com.appevol.agentsterm.data.UpdateQueuedMessageRequest
import com.appevol.agentsterm.data.UpdateReminderRequest
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WhenBusy
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.decodeWsServerEvent
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.formatAttachmentBytes
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.REQUEST_ID_HEADER
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.trace.beginAsyncTrace
import com.appevol.agentsterm.trace.endAsyncTrace
import com.appevol.agentsterm.trace.generateRequestId
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink

const val HTTP_UNAUTHORIZED = 401
const val HTTP_FORBIDDEN = 403
const val HTTP_NOT_FOUND = 404
private const val DEFAULT_ATTACHMENT_READ_TIMEOUT_MS = 10_000L
private const val DEFAULT_ATTACHMENT_UPLOAD_WRITE_TIMEOUT_MS = 60_000L
private const val DEFAULT_ATTACHMENT_UPLOAD_READ_TIMEOUT_MS = 120_000L
private const val DEFAULT_FILE_DOWNLOAD_READ_TIMEOUT_MS = 60_000L
private const val STREAM_BUFFER_BYTES = 64 * 1024
private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
private const val DEFAULT_READ_TIMEOUT_MS = 30_000L
private const val DEFAULT_WRITE_TIMEOUT_MS = 30_000L

fun isAuthStatusCode(statusCode: Int?): Boolean =
    statusCode == HTTP_UNAUTHORIZED || statusCode == HTTP_FORBIDDEN

internal fun encodeUpdateReminderBody(
    body: UpdateReminderRequest,
    clearSchedule: Boolean,
): String {
    val encoded = encodeAgentsTermJson(body).trim()
    if (!clearSchedule || body.schedule != null) return encoded
    return if (encoded == "{}") {
        """{"schedule":null}"""
    } else {
        "${encoded.dropLast(1)},\"schedule\":null}"
    }
}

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

// Existing REST/WS API client covering all daemon endpoints; tracked for :app modularization
// (#450).
@Suppress("LargeClass", "TooManyFunctions")
open class AgentsTermApiClient(
    private val debugRecorder: DebugRecorder? = null,
    attachmentReadTimeoutMs: Long = DEFAULT_ATTACHMENT_READ_TIMEOUT_MS,
    baseClient: OkHttpClient? = null,
    private val jsonDispatcher: CoroutineDispatcher = Dispatchers.Default,
    connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    pingIntervalMs: Long = DEFAULT_WS_PING_INTERVAL_MS,
) {
    @Volatile var isAppInForeground: () -> Boolean = { true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val pendingWsActivity = ThreadLocal<(() -> Unit)?>()

    /** REST-only client: zero WebSocket pings and a short idle keep-alive pool for mobile NATs. */
    val httpClient: OkHttpClient =
        (baseClient?.newBuilder()
                ?: OkHttpClient.Builder()
                    .connectionPool(
                        ConnectionPool(
                            HTTP_POOL_MAX_IDLE_CONNECTIONS,
                            HTTP_POOL_KEEP_ALIVE_SECONDS,
                            TimeUnit.SECONDS,
                        ),
                    ))
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .pingInterval(0L, TimeUnit.MILLISECONDS)
            .build()

    /** Dedicated WebSocket client with its own pool so REST evictions never touch live sockets. */
    val wsClient: OkHttpClient =
        httpClient
            .newBuilder()
            .connectionPool(
                ConnectionPool(
                    HTTP_POOL_MAX_IDLE_CONNECTIONS,
                    HTTP_POOL_KEEP_ALIVE_SECONDS,
                    TimeUnit.SECONDS,
                ),
            )
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .pingInterval(pingIntervalMs, TimeUnit.MILLISECONDS)
            .build()

    private val attachmentDownloadClient =
        httpClient.newBuilder().readTimeout(attachmentReadTimeoutMs, TimeUnit.MILLISECONDS).build()

    private val attachmentUploadClient =
        httpClient
            .newBuilder()
            .writeTimeout(
                if (writeTimeoutMs == DEFAULT_WRITE_TIMEOUT_MS) {
                    DEFAULT_ATTACHMENT_UPLOAD_WRITE_TIMEOUT_MS
                } else {
                    writeTimeoutMs
                },
                TimeUnit.MILLISECONDS,
            )
            .readTimeout(
                if (readTimeoutMs == DEFAULT_READ_TIMEOUT_MS) {
                    DEFAULT_ATTACHMENT_UPLOAD_READ_TIMEOUT_MS
                } else {
                    readTimeoutMs
                },
                TimeUnit.MILLISECONDS,
            )
            .build()

    private val fileDownloadClient =
        httpClient
            .newBuilder()
            .readTimeout(
                if (readTimeoutMs == DEFAULT_READ_TIMEOUT_MS) {
                    DEFAULT_FILE_DOWNLOAD_READ_TIMEOUT_MS
                } else {
                    readTimeoutMs
                },
                TimeUnit.MILLISECONDS,
            )
            .build()

    /** Drains idle pooled REST connections without disturbing live WebSockets in [wsClient]. */
    open fun evictIdleConnections() {
        httpClient.connectionPool.evictAll()
    }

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

    private fun Request.withCorrelationId(): Pair<Request, String> {
        val existing = header(REQUEST_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
        if (existing != null) return this to existing
        val reqId = generateRequestId()
        return newBuilder().header(REQUEST_ID_HEADER, reqId).build() to reqId
    }

    private fun handleJsonResponse(
        resp: Response,
        endpoint: String,
        startMs: Long,
        logPayload: Boolean,
        fallbackReqId: String,
    ): String {
        val durationMs = System.currentTimeMillis() - startMs
        val reqId =
            resp.header(REQUEST_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackReqId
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
                detail = "$endpoint -> ${resp.code} (${durationMs}ms, req=$reqId): $errMsg",
                payload = if (logPayload) bodyStr else null,
                requestId = reqId,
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
            detail = "$endpoint -> ${resp.code} (${durationMs}ms, ${bodyStr.length}B, req=$reqId)",
            requestId = reqId,
        )
        return bodyStr
    }

    private suspend fun executeRawJson(
        request: Request,
        logPayload: Boolean = true,
        client: OkHttpClient = httpClient,
    ): String = suspendCancellableCoroutine { cont ->
        val (correlatedReq, reqId) = request.withCorrelationId()
        val traceCookie = reqId.hashCode()
        val traceEnded = AtomicBoolean(false)
        fun finishTrace() {
            if (traceEnded.compareAndSet(false, true)) {
                endAsyncTrace(AppTrace.HTTP_REQUEST, traceCookie)
            }
        }
        beginAsyncTrace(AppTrace.HTTP_REQUEST, traceCookie)
        val startMs = System.currentTimeMillis()
        val endpoint = "${correlatedReq.method} ${correlatedReq.url.encodedPath}"
        val call = client.newCall(correlatedReq)
        cont.invokeOnCancellation {
            finishTrace()
            call.cancel()
        }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finishTrace()
                    if (call.isCanceled() || !cont.isActive) return
                    val durationMs = System.currentTimeMillis() - startMs
                    debugRecorder?.record(
                        category = "http",
                        event = "http_exception",
                        detail =
                            "$endpoint failed (${durationMs}ms, req=$reqId): ${e.message ?: e::class.java.simpleName}",
                        requestId = reqId,
                    )
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bodyStr = response.use { resp ->
                            handleJsonResponse(resp, endpoint, startMs, logPayload, reqId)
                        }
                        finishTrace()
                        if (cont.isActive) cont.resume(bodyStr)
                    } catch (err: HttpStatusException) {
                        finishTrace()
                        if (cont.isActive) cont.resumeWithException(err)
                    } catch (err: IOException) {
                        finishTrace()
                        if (call.isCanceled() || !cont.isActive) return
                        val durationMs = System.currentTimeMillis() - startMs
                        debugRecorder?.record(
                            category = "http",
                            event = "http_exception",
                            detail =
                                "$endpoint failed (${durationMs}ms, req=$reqId): ${err.message ?: err::class.java.simpleName}",
                            requestId = reqId,
                        )
                        if (cont.isActive) cont.resumeWithException(err)
                    }
                }
            },
        )
    }

    private suspend fun executeAttachmentDownloadToFile(
        request: Request,
        targetFile: File,
    ): Long = suspendCancellableCoroutine { cont ->
        val (correlatedReq, reqId) = request.withCorrelationId()
        val startMs = System.currentTimeMillis()
        val endpoint = "${correlatedReq.method} ${correlatedReq.url.encodedPath}"
        val call = fileDownloadClient.newCall(correlatedReq)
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
                            "$endpoint failed (${durationMs}ms, req=$reqId): ${e.message ?: e::class.java.simpleName}",
                        requestId = reqId,
                    )
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val written = response.use { resp ->
                            writeAttachmentResponseToFile(
                                resp,
                                targetFile,
                                endpoint,
                                startMs,
                                reqId,
                            )
                        }
                        if (cont.isActive) cont.resume(written)
                    } catch (err: HttpStatusException) {
                        if (cont.isActive) cont.resumeWithException(err)
                    } catch (err: IOException) {
                        if (call.isCanceled() || !cont.isActive) return
                        val durationMs = System.currentTimeMillis() - startMs
                        debugRecorder?.record(
                            category = "http",
                            event = "http_exception",
                            detail =
                                "$endpoint failed (${durationMs}ms, req=$reqId): ${err.message ?: err::class.java.simpleName}",
                            requestId = reqId,
                        )
                        if (cont.isActive) cont.resumeWithException(err)
                    }
                }
            },
        )
    }

    private fun writeAttachmentResponseToFile(
        resp: Response,
        targetFile: File,
        endpoint: String,
        startMs: Long,
        reqId: String,
    ): Long {
        val durationMs = System.currentTimeMillis() - startMs
        val resolvedId = resp.header(REQUEST_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() } ?: reqId
        if (!resp.isSuccessful) {
            val errMsg = "HTTP ${resp.code}: ${resp.message}"
            debugRecorder?.record(
                category = "http",
                event = "http_error",
                detail = "$endpoint -> ${resp.code} (${durationMs}ms, req=$resolvedId): $errMsg",
                requestId = resolvedId,
            )
            throw HttpStatusException(resp.code, errMsg)
        }
        val stream = resp.body?.byteStream() ?: throw IOException("Empty attachment response")
        val written = streamToFileAtomically(stream, targetFile)
        debugRecorder?.record(
            category = "http",
            event = "http_ok",
            detail = "$endpoint -> ${resp.code} (${durationMs}ms, ${written}B, req=$resolvedId)",
            requestId = resolvedId,
        )
        return written
    }

    private fun streamToFileAtomically(stream: InputStream, targetFile: File): Long {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val temp = File.createTempFile("${targetFile.name}.", ".tmp", parent)
        var moved = false
        try {
            val written = copyStreamToFile(stream, temp)
            replaceFileFromTemp(temp, targetFile)
            moved = true
            return written
        } finally {
            if (!moved || temp.exists()) temp.delete()
        }
    }

    private fun copyStreamToFile(stream: InputStream, dest: File): Long = stream.use { input ->
        dest.outputStream().use { output -> input.copyTo(output, STREAM_BUFFER_BYTES) }
    }

    private fun replaceFileFromTemp(temp: File, targetFile: File) {
        if (targetFile.exists()) targetFile.delete()
        if (temp.renameTo(targetFile)) return
        temp.inputStream().use { input ->
            targetFile.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private suspend inline fun <reified T> executeJson(
        request: Request,
        logPayload: Boolean = true,
        allowRetry: Boolean = request.method == "GET",
        client: OkHttpClient = httpClient,
    ): T =
        withContext(jsonDispatcher) {
            val bodyStr =
                executeWithStaleSocketRetry(allowRetry = allowRetry) { forceClose ->
                    val attemptReq =
                        if (forceClose) request.newBuilder().header("Connection", "close").build()
                        else request
                    executeRawJson(attemptReq, logPayload, client)
                }
            decodeAgentsTermJson(bodyStr)
        }

    private suspend inline fun <reified Req, reified Resp> executeJsonWithBody(
        url: HttpUrl,
        config: ConnectionConfig,
        method: String,
        body: Req,
        logPayload: Boolean = true,
    ): Resp =
        withContext(jsonDispatcher) {
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .method(method, encodeAgentsTermJson(body).toRequestBody(jsonMediaType))
                    .build()
            val bodyStr = executeRawJson(req, logPayload)
            decodeAgentsTermJson(bodyStr)
        }

    open suspend fun getInfo(config: ConnectionConfig, refresh: Boolean = false): ServerInfo {
        val url =
            buildApiUrl(
                config,
                "api",
                "info",
                queryParams = if (refresh) mapOf("refresh" to "1") else emptyMap(),
            )
        val req = Request.Builder().url(url).withAuth(config).get().build()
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
    ): DaemonUpdateStatus =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "daemon", "update"),
            config = config,
            method = "POST",
            body = body,
        )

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
        body: DaemonRollbackRequest = DaemonRollbackRequest(whenBusy = WhenBusy.FORCE),
    ): DaemonUpdateStatus =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "daemon", "rollback"),
            config = config,
            method = "POST",
            body = body,
        )

    /** The VM's virtual desktop. Also makes the daemon look again for a display server. */
    open suspend fun getDesktopStatus(config: ConnectionConfig): DesktopStatus {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "desktop"))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    /** Detailed host CPU/RAM health including load averages, swap, uptime, and top processes. */
    open suspend fun getHostHealthDetails(config: ConnectionConfig): HostHealthDetailsResponse {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "system", "health"))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    /** Starts the desktop, or reopens the browser of a running one. */
    open suspend fun startDesktop(config: ConnectionConfig): DesktopStatus =
        postDesktop(config, "start")

    open suspend fun stopDesktop(config: ConnectionConfig): DesktopStatus =
        postDesktop(config, "stop")

    private suspend fun postDesktop(config: ConnectionConfig, action: String): DesktopStatus {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "desktop", action))
                .withAuth(config)
                .post(ByteArray(0).toRequestBody(jsonMediaType))
                .build()
        return executeJson(req)
    }

    open suspend fun getAgentModels(
        config: ConnectionConfig,
        agent: AgentKind,
        refresh: Boolean = false,
    ): AgentModelsResponse {
        val url =
            buildApiUrl(
                config,
                "api",
                "agents",
                agent.wireValue,
                "models",
                queryParams = if (refresh) mapOf("refresh" to "1") else emptyMap(),
            )
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun getAgentUsage(
        config: ConnectionConfig,
        agent: AgentKind,
    ): AgentUsageResponse {
        val url = buildApiUrl(config, "api", "agents", agent.wireValue, "usage")
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    /** Opens a terminal tab that runs the official remote installer for [agent]. */
    open suspend fun openInstallHarnessTab(config: ConnectionConfig, agent: AgentKind): TabRecord {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "agents", agent.wireValue, "install"))
                .withAuth(config)
                .post(ByteArray(0).toRequestBody(jsonMediaType))
                .build()
        return executeJson<SingleTabResponse>(req).tab
    }

    suspend fun listTabs(config: ConnectionConfig): TabsResponse {
        val req =
            Request.Builder().url(buildApiUrl(config, "api", "tabs")).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun createTab(config: ConnectionConfig, body: CreateTabRequest): TabRecord =
        executeJsonWithBody<CreateTabRequest, SingleTabResponse>(
                url = buildApiUrl(config, "api", "tabs"),
                config = config,
                method = "POST",
                body = body,
            )
            .tab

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
    ): TabRecord =
        executeJsonWithBody<UpdateTabRequest, SingleTabResponse>(
                url = buildApiUrl(config, "api", "tabs", tabId),
                config = config,
                method = "PATCH",
                body = body,
            )
            .tab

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

    private suspend inline fun <reified Req, reified Resp> executeIdempotentPost(
        url: HttpUrl,
        config: ConnectionConfig,
        body: Req,
        allowRetry: Boolean,
    ): Resp =
        withContext(jsonDispatcher) {
            val baseReq =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .post(encodeAgentsTermJson(body).toRequestBody(jsonMediaType))
                    .build()
            val bodyStr =
                executeWithStaleSocketRetry(allowRetry = allowRetry) { forceClose ->
                    val req =
                        if (forceClose) {
                            baseReq.newBuilder().header("Connection", "close").build()
                        } else {
                            baseReq
                        }
                    executeRawJson(req)
                }
            decodeAgentsTermJson(bodyStr)
        }

    open suspend fun sendMessage(
        config: ConnectionConfig,
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        clientMutationId: String? = null,
        replyToMessageId: String? = null,
    ): SendMessageResponse {
        val normalizedMutationId = clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedReplyToId = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        return executeIdempotentPost(
            url = buildApiUrl(config, "api", "tabs", tabId, "messages"),
            config = config,
            body =
                SendMessageRequest(
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachments = attachmentIds.takeIf { it.isNotEmpty() },
                    skills = skills.takeIf { it.isNotEmpty() },
                    replyToMessageId = normalizedReplyToId,
                    clientMutationId = normalizedMutationId,
                ),
            allowRetry = normalizedMutationId != null,
        )
    }

    open suspend fun updateMessage(
        config: ConnectionConfig,
        tabId: String,
        messageId: String,
        body: UpdateMessageRequest,
    ): ChatMessage =
        executeJsonWithBody<UpdateMessageRequest, SingleMessageResponse>(
                url = buildApiUrl(config, "api", "tabs", tabId, "messages", messageId),
                config = config,
                method = "PATCH",
                body = body,
            )
            .message

    open suspend fun editMessage(
        config: ConnectionConfig,
        tabId: String,
        messageId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        clientMutationId: String? = null,
        replyToMessageId: String? = null,
    ): SendMessageResponse {
        val normalizedMutationId = clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedReplyToId = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        return executeIdempotentPost(
            url = buildApiUrl(config, "api", "tabs", tabId, "messages", messageId, "edit"),
            config = config,
            body =
                EditMessageRequest(
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachments = attachmentIds.takeIf { it.isNotEmpty() },
                    skills = skills.takeIf { it.isNotEmpty() },
                    replyToMessageId = normalizedReplyToId,
                    clientMutationId = normalizedMutationId,
                ),
            allowRetry = normalizedMutationId != null,
        )
    }

    open suspend fun sendStdin(
        config: ConnectionConfig,
        tabId: String,
        data: String? = null,
        eof: Boolean = false,
    ) {
        val url = buildApiUrl(config, "api", "tabs", tabId, "stdin")
        val body = SendStdinRequest(data = data, eof = eof)
        withContext(jsonDispatcher) {
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .post(encodeAgentsTermJson(body).toRequestBody(jsonMediaType))
                    .build()
            executeRawJson(req)
        }
    }

    private fun attachmentUploadUrl(
        config: ConnectionConfig,
        tabId: String,
        fileName: String?,
    ): HttpUrl {
        val baseUrl = buildApiUrl(config, "api", "tabs", tabId, "attachments")
        return fileName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { baseUrl.newBuilder().addQueryParameter("filename", it).build() } ?: baseUrl
    }

    /** Stores an image or file on the VM for [tabId]; a message then refers to it by id. */
    open suspend fun uploadAttachment(
        config: ConnectionConfig,
        tabId: String,
        bytes: ByteArray,
        mimeType: String,
        fileName: String? = null,
    ): MessageAttachment {
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val url = attachmentUploadUrl(config, tabId, fileName)
        val req =
            Request.Builder().url(url).withAuth(config).post(bytes.toRequestBody(mediaType)).build()
        return executeJson<UploadAttachmentResponse>(
                req,
                logPayload = false,
                client = attachmentUploadClient,
            )
            .attachment
    }

    /**
     * Streams a file or video directly from [inputStream] to the VM without buffering the whole
     * payload in memory. Closes [inputStream] once written or aborted.
     */
    open suspend fun uploadAttachmentStream(
        config: ConnectionConfig,
        tabId: String,
        inputStream: InputStream,
        contentLength: Long,
        maxBytes: Long,
        mimeType: String,
        fileName: String? = null,
    ): MessageAttachment {
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val url = attachmentUploadUrl(config, tabId, fileName)
        val body =
            object : RequestBody() {
                override fun contentType() = mediaType

                override fun contentLength(): Long = contentLength

                override fun isOneShot(): Boolean = true

                override fun writeTo(sink: BufferedSink) {
                    inputStream.use { stream ->
                        val buffer = ByteArray(STREAM_BUFFER_BYTES)
                        var total = 0L
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            total += read
                            if (maxBytes > 0L && total > maxBytes) {
                                throw IOException(
                                    "That file is too large (max ${formatAttachmentBytes(maxBytes)})",
                                )
                            }
                            sink.write(buffer, 0, read)
                        }
                    }
                }
            }
        val req = Request.Builder().url(url).withAuth(config).post(body).build()
        return executeJson<UploadAttachmentResponse>(
                req,
                logPayload = false,
                allowRetry = false,
                client = attachmentUploadClient,
            )
            .attachment
    }

    open suspend fun downloadAttachment(
        config: ConnectionConfig,
        tabId: String,
        attachmentId: String,
    ): ByteArray {
        val url = buildApiUrl(config, "api", "tabs", tabId, "attachments", attachmentId)
        return executeWithStaleSocketRetry(allowRetry = true) { forceClose ->
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply {
                        // Force a fresh socket on retry so a stalled/half-closed keep-alive
                        // connection is bypassed.
                        if (forceClose) header("Connection", "close")
                    }
                    .get()
                    .build()
            executeAttachmentDownload(req)
        }
    }

    /** Streams a stored attachment directly to [targetFile] without buffering it in RAM. */
    open suspend fun downloadAttachmentToFile(
        config: ConnectionConfig,
        tabId: String,
        attachmentId: String,
        targetFile: File,
    ): Long {
        val url = buildApiUrl(config, "api", "tabs", tabId, "attachments", attachmentId)
        return executeWithStaleSocketRetry(allowRetry = true) { forceClose ->
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply { if (forceClose) header("Connection", "close") }
                    .get()
                    .build()
            executeAttachmentDownloadToFile(req, targetFile)
        }
    }

    sealed interface InlineImageDownloadResult {
        class Ok(val bytes: ByteArray, val mimeType: String, val etag: String?) :
            InlineImageDownloadResult

        data class NotModified(val etag: String?) : InlineImageDownloadResult

        data object NotFound : InlineImageDownloadResult

        data object UnsupportedMedia : InlineImageDownloadResult
    }

    open suspend fun downloadTabInlineImage(
        config: ConnectionConfig,
        tabId: String,
        path: String,
        ifNoneMatch: String? = null,
    ): InlineImageDownloadResult {
        val url =
            buildApiUrl(
                config,
                "api",
                "tabs",
                tabId,
                "image",
                queryParams = mapOf("path" to path),
            )
        return executeWithStaleSocketRetry(allowRetry = true) { forceClose ->
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply {
                        if (!ifNoneMatch.isNullOrBlank()) {
                            header("If-None-Match", ifNoneMatch)
                        }
                        if (forceClose) header("Connection", "close")
                    }
                    .get()
                    .build()
            executeInlineImageDownload(req)
        }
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
        val url = buildApiUrl(config, "api", "tabs", tabId, "artifacts", artifactId, "content")
        return withContext(jsonDispatcher) {
            val bytes =
                executeWithStaleSocketRetry(allowRetry = true) { forceClose ->
                    val req =
                        Request.Builder()
                            .url(url)
                            .withAuth(config)
                            .apply { if (forceClose) header("Connection", "close") }
                            .get()
                            .build()
                    executeAttachmentDownload(req)
                }
            String(bytes, Charsets.UTF_8)
        }
    }

    open suspend fun publishArtifactGist(
        config: ConnectionConfig,
        tabId: String,
        artifactId: String,
        force: Boolean = false,
    ): PublishArtifactGistResponse =
        executeJsonWithBody(
            url =
                buildApiUrl(
                    config,
                    "api",
                    "tabs",
                    tabId,
                    "artifacts",
                    artifactId,
                    "publish-gist",
                ),
            config = config,
            method = "POST",
            body = PublishArtifactGistRequest(force = force),
        )

    private suspend fun executeAttachmentDownload(request: Request): ByteArray =
        suspendCancellableCoroutine { cont ->
            val (correlatedReq, reqId) = request.withCorrelationId()
            val startMs = System.currentTimeMillis()
            val endpoint = "${correlatedReq.method} ${correlatedReq.url.encodedPath}"
            val call = attachmentDownloadClient.newCall(correlatedReq)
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
                                "$endpoint failed (${durationMs}ms, req=$reqId): ${e.message ?: e::class.java.simpleName}",
                            requestId = reqId,
                        )
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                val durationMs = System.currentTimeMillis() - startMs
                                val resolvedId =
                                    resp.header(REQUEST_ID_HEADER)?.trim()?.takeIf {
                                        it.isNotEmpty()
                                    } ?: reqId
                                if (!resp.isSuccessful) {
                                    val errMsg = "HTTP ${resp.code}: ${resp.message}"
                                    debugRecorder?.record(
                                        category = "http",
                                        event = "http_error",
                                        detail =
                                            "$endpoint -> ${resp.code} (${durationMs}ms, req=$resolvedId): $errMsg",
                                        requestId = resolvedId,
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
                                        "$endpoint -> ${resp.code} (${durationMs}ms, ${bytes.size}B, req=$resolvedId)",
                                    requestId = resolvedId,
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
                                    "$endpoint failed (${durationMs}ms, req=$reqId): ${err.message ?: err::class.java.simpleName}",
                                requestId = reqId,
                            )
                            if (cont.isActive) cont.resumeWithException(err)
                        }
                    }
                },
            )
        }

    private suspend fun executeInlineImageDownload(request: Request): InlineImageDownloadResult =
        suspendCancellableCoroutine { cont ->
            val (correlatedReq, reqId) = request.withCorrelationId()
            val startMs = System.currentTimeMillis()
            val endpoint = "${correlatedReq.method} ${correlatedReq.url.encodedPath}"
            val call = attachmentDownloadClient.newCall(correlatedReq)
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
                                "$endpoint failed (${durationMs}ms, req=$reqId): ${e.message ?: e::class.java.simpleName}",
                            requestId = reqId,
                        )
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                val durationMs = System.currentTimeMillis() - startMs
                                val resolvedId =
                                    resp.header(REQUEST_ID_HEADER)?.trim()?.takeIf {
                                        it.isNotEmpty()
                                    } ?: reqId
                                val result =
                                    parseInlineImageResponse(resp, endpoint, durationMs, resolvedId)
                                if (cont.isActive) cont.resume(result)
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
                                    "$endpoint failed (${durationMs}ms, req=$reqId): ${err.message ?: err::class.java.simpleName}",
                                requestId = reqId,
                            )
                            if (cont.isActive) cont.resumeWithException(err)
                        }
                    }
                },
            )
        }

    private fun parseInlineImageResponse(
        resp: Response,
        endpoint: String,
        durationMs: Long,
        resolvedId: String,
    ): InlineImageDownloadResult {
        val etag = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
        val result =
            when (resp.code) {
                304 -> InlineImageDownloadResult.NotModified(etag)
                400,
                403,
                404 -> InlineImageDownloadResult.NotFound
                413,
                415 -> InlineImageDownloadResult.UnsupportedMedia
                in 200..299 -> {
                    val bytes =
                        resp.body?.bytes() ?: throw IOException("Empty inline image response")
                    val mimeType =
                        resp.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf {
                            it.isNotEmpty()
                        } ?: "image/png"
                    InlineImageDownloadResult.Ok(bytes, mimeType, etag)
                }
                else -> {
                    val errMsg = "HTTP ${resp.code}: ${resp.message}"
                    debugRecorder?.record(
                        category = "http",
                        event = "http_error",
                        detail =
                            "$endpoint -> ${resp.code} (${durationMs}ms, req=$resolvedId): $errMsg",
                        requestId = resolvedId,
                    )
                    throw HttpStatusException(resp.code, errMsg)
                }
            }
        debugRecorder?.record(
            category = "http",
            event = "http_ok",
            detail = "$endpoint -> ${resp.code} (${durationMs}ms, req=$resolvedId)",
            requestId = resolvedId,
        )
        return result
    }

    open suspend fun interruptTab(
        config: ConnectionConfig,
        tabId: String,
        processQueue: Boolean = false,
        text: String? = null,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        clientMutationId: String? = null,
        replyToMessageId: String? = null,
    ): TabRecord? {
        val normalizedMutationId = clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedReplyToId = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        return executeIdempotentPost<InterruptTabRequest, QueueActionResponse>(
                url = buildApiUrl(config, "api", "tabs", tabId, "interrupt"),
                config = config,
                body =
                    InterruptTabRequest(
                        processQueue = processQueue,
                        text = text?.trim()?.takeIf { it.isNotEmpty() },
                        overridePermissionMode = overridePermissionMode,
                        attachments = attachmentIds.takeIf { it.isNotEmpty() },
                        skills = skills.takeIf { it.isNotEmpty() },
                        replyToMessageId = normalizedReplyToId,
                        clientMutationId = normalizedMutationId,
                    ),
                allowRetry = normalizedMutationId != null,
            )
            .tab
    }

    open suspend fun updateQueuedMessage(
        config: ConnectionConfig,
        tabId: String,
        queuedId: String,
        text: String,
        attachmentIds: List<String> = emptyList(),
        replyToMessageId: String? = null,
    ): TabRecord? {
        val normalizedReplyToId = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        return executeJsonWithBody<UpdateQueuedMessageRequest, QueueActionResponse>(
                url = buildApiUrl(config, "api", "tabs", tabId, "queue", queuedId),
                config = config,
                method = "PATCH",
                body =
                    UpdateQueuedMessageRequest(
                        text = text,
                        attachments = attachmentIds.takeIf { it.isNotEmpty() },
                        replyToMessageId = normalizedReplyToId,
                    ),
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

    open suspend fun listDirectories(
        config: ConnectionConfig,
        path: String?,
        query: String? = null,
        limit: Int? = null,
    ): FsListResponse {
        val params = buildMap {
            if (!path.isNullOrBlank()) put("path", path)
            query?.trim()?.takeIf { it.isNotEmpty() }?.let { put("q", it) }
            if (limit != null && limit > 0) put("limit", limit.toString())
        }
        val url = buildApiUrl(config, "api", "fs", queryParams = params)
        val req = Request.Builder().url(url).withAuth(config).get().build()
        return executeJson(req)
    }

    open suspend fun uploadDebugDump(
        config: ConnectionConfig,
        body: DebugDumpUploadRequest,
    ): DebugDumpUploadResponse =
        withContext(jsonDispatcher) {
            val url = buildApiUrl(config, "api", "debug", "dumps")
            val rawBytes = encodeAgentsTermJson(body).encodeToByteArray()
            val gzipReq =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .header("Content-Encoding", "gzip")
                    .post(gzipRequestBody(rawBytes, jsonMediaType))
                    .build()
            val bodyStr =
                try {
                    executeRawJson(gzipReq, logPayload = false)
                } catch (err: HttpStatusException) {
                    if (
                        err.statusCode != HTTP_UNSUPPORTED_MEDIA_TYPE &&
                            err.statusCode != HTTP_BAD_REQUEST
                    ) {
                        throw err
                    }
                    val plainReq =
                        Request.Builder()
                            .url(url)
                            .withAuth(config)
                            .post(rawBytes.toRequestBody(jsonMediaType))
                            .build()
                    executeRawJson(plainReq, logPayload = false)
                }
            decodeAgentsTermJson(bodyStr)
        }

    open suspend fun listReminders(
        config: ConnectionConfig,
        status: NoteStatus? = null,
        tag: String? = null,
        query: String? = null,
        scheduledOnly: Boolean? = null,
        notesOnly: Boolean? = null,
    ): List<ReminderNote> {
        val params = buildMap {
            status?.let { put("status", it.wireValue) }
            tag?.trim()?.takeIf { it.isNotEmpty() }?.let { put("tag", it) }
            query?.trim()?.takeIf { it.isNotEmpty() }?.let { put("q", it) }
            scheduledOnly?.let { put("scheduledOnly", it.toString()) }
            notesOnly?.let { put("notesOnly", it.toString()) }
        }
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "reminders", queryParams = params))
                .withAuth(config)
                .get()
                .build()
        return executeJson<RemindersResponse>(req).reminders
    }

    open suspend fun createReminder(
        config: ConnectionConfig,
        body: CreateReminderRequest,
    ): SingleReminderResponse =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "reminders"),
            config = config,
            method = "POST",
            body = body,
        )

    open suspend fun getReminder(config: ConnectionConfig, noteId: String): ReminderNote {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "reminders", noteId))
                .withAuth(config)
                .get()
                .build()
        return executeJson<SingleReminderResponse>(req).reminder
    }

    open suspend fun updateReminder(
        config: ConnectionConfig,
        noteId: String,
        body: UpdateReminderRequest,
        clearSchedule: Boolean = false,
    ): SingleReminderResponse =
        withContext(jsonDispatcher) {
            val payload = encodeUpdateReminderBody(body, clearSchedule)
            val req =
                Request.Builder()
                    .url(buildApiUrl(config, "api", "reminders", noteId))
                    .withAuth(config)
                    .method("PATCH", payload.toRequestBody(jsonMediaType))
                    .build()
            decodeAgentsTermJson(executeRawJson(req))
        }

    open suspend fun deleteReminder(
        config: ConnectionConfig,
        noteId: String,
        actorTabId: String? = null,
    ): DeleteReminderResponse {
        val params =
            actorTabId?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("actorTabId" to it) }
                ?: emptyMap()
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "reminders", noteId, queryParams = params))
                .withAuth(config)
                .delete()
                .build()
        return executeJson(req)
    }

    open suspend fun ackReminder(
        config: ConnectionConfig,
        noteId: String,
        body: AckReminderRequest,
    ): ReminderNote =
        executeJsonWithBody<AckReminderRequest, SingleReminderResponse>(
                url = buildApiUrl(config, "api", "reminders", noteId, "ack"),
                config = config,
                method = "POST",
                body = body,
            )
            .reminder

    open suspend fun ackReminderHandoff(
        config: ConnectionConfig,
        noteId: String,
        body: AckReminderHandoffRequest,
    ) {
        withContext(jsonDispatcher) {
            val payload = encodeAgentsTermJson(body)
            val req =
                Request.Builder()
                    .url(buildApiUrl(config, "api", "reminders", noteId, "ack-handoff"))
                    .withAuth(config)
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
            executeRawJson(req)
        }
    }

    open suspend fun stageReminderMedia(
        config: ConnectionConfig,
        noteId: String,
        mediaId: String,
        bytes: ByteArray,
        mimeType: String,
    ) {
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "reminders", noteId, "media", mediaId))
                .withAuth(config)
                .put(bytes.toRequestBody(mediaType))
                .build()
        executeRawJson(req, logPayload = false)
    }

    open suspend fun uploadReminderImage(
        config: ConnectionConfig,
        noteId: String,
        bytes: ByteArray,
        mimeType: String,
        filename: String? = null,
        actorTabId: String? = null,
    ): ReminderMediaResponse {
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val params =
            actorTabId?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("actorTabId" to it) }
                ?: emptyMap()
        val req =
            Request.Builder()
                .url(
                    buildApiUrl(
                        config,
                        "api",
                        "reminders",
                        noteId,
                        "media",
                        "image",
                        queryParams = params,
                    ),
                )
                .withAuth(config)
                .apply {
                    filename?.trim()?.takeIf { it.isNotEmpty() }?.let { header("X-Filename", it) }
                }
                .post(bytes.toRequestBody(mediaType))
                .build()
        return executeJson(req, logPayload = false)
    }

    open suspend fun attachReminderArtifact(
        config: ConnectionConfig,
        noteId: String,
        body: AttachReminderHtmlArtifactRequest,
    ): ReminderMediaResponse =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "reminders", noteId, "media", "artifact"),
            config = config,
            method = "POST",
            body = body,
            logPayload = false,
        )

    open suspend fun downloadReminderMedia(
        config: ConnectionConfig,
        noteId: String,
        mediaId: String,
    ): ByteArray {
        val url = buildApiUrl(config, "api", "reminders", noteId, "media", mediaId)
        return executeWithStaleSocketRetry(allowRetry = true) { forceClose ->
            val req =
                Request.Builder()
                    .url(url)
                    .withAuth(config)
                    .apply { if (forceClose) header("Connection", "close") }
                    .get()
                    .build()
            executeAttachmentDownload(req)
        }
    }

    open suspend fun deleteReminderMedia(
        config: ConnectionConfig,
        noteId: String,
        mediaId: String,
        actorTabId: String? = null,
    ): ReminderNote {
        val params =
            actorTabId?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("actorTabId" to it) }
                ?: emptyMap()
        val req =
            Request.Builder()
                .url(
                    buildApiUrl(
                        config,
                        "api",
                        "reminders",
                        noteId,
                        "media",
                        mediaId,
                        queryParams = params,
                    ),
                )
                .withAuth(config)
                .delete()
                .build()
        return executeJson<SingleReminderResponse>(req).reminder
    }

    open suspend fun getUpcomingReminders(
        config: ConnectionConfig,
        fromMs: Long? = null,
        toMs: Long? = null,
        days: Int? = null,
    ): UpcomingRemindersResponse {
        val params = buildMap {
            fromMs?.let { put("from", it.toString()) }
            toMs?.let { put("to", it.toString()) }
            days?.let { put("days", it.toString()) }
        }
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "reminders", "upcoming", queryParams = params))
                .withAuth(config)
                .get()
                .build()
        return executeJson(req)
    }

    open suspend fun checkReminderConflicts(
        config: ConnectionConfig,
        body: CheckConflictsRequest,
    ): CheckConflictsResponse =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "reminders", "conflicts"),
            config = config,
            method = "POST",
            body = body,
        )

    open suspend fun attachTabNotes(
        config: ConnectionConfig,
        tabId: String,
        noteIds: List<String>,
        notes: List<ReminderNote> = emptyList(),
    ): TabNotesMutationResponse =
        executeJsonWithBody(
            url = buildApiUrl(config, "api", "tabs", tabId, "notes"),
            config = config,
            method = "POST",
            body = AttachTabNotesRequest(noteIds = noteIds, notes = notes),
        )

    open suspend fun detachTabNote(
        config: ConnectionConfig,
        tabId: String,
        noteId: String,
    ): TabNotesMutationResponse {
        val req =
            Request.Builder()
                .url(buildApiUrl(config, "api", "tabs", tabId, "notes", noteId))
                .withAuth(config)
                .delete()
                .build()
        return executeJson(req)
    }

    /**
     * Opens the chat WebSocket while delivering throttled socket read-activity callbacks to
     * [onActivity] on real [AgentsTermApiClient] instances. Subclasses overriding the 4-arg
     * [openWebSocket] continue to work transparently without needing an extra override.
     */
    internal fun openWebSocketWithActivity(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
        onActivity: () -> Unit,
    ): WebSocket {
        pendingWsActivity.set(onActivity)
        return try {
            openWebSocket(config, onOpen, onEvent, onClosed)
        } finally {
            pendingWsActivity.remove()
        }
    }

    open fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket =
        openWebSocketImpl(
            config = config,
            onOpen = onOpen,
            onEvent = onEvent,
            onClosed = onClosed,
            onActivity = pendingWsActivity.get(),
        )

    private fun openWebSocketImpl(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
        onActivity: (() -> Unit)?,
    ): WebSocket {
        val wsReqId = generateRequestId()
        val req =
            Request.Builder()
                .url(config.wsUrl())
                .withAuth(config)
                .header(REQUEST_ID_HEADER, wsReqId)
                .build()
        val wsConnectCookie = wsReqId.hashCode()
        val wsTraceEnded = AtomicBoolean(false)
        fun finishWsConnectTrace() {
            if (wsTraceEnded.compareAndSet(false, true)) {
                endAsyncTrace(AppTrace.WS_CONNECT, wsConnectCookie)
            }
        }
        beginAsyncTrace(AppTrace.WS_CONNECT, wsConnectCookie)

        debugRecorder?.record(
            category = "ws",
            event = "ws_connecting",
            detail = "Opening WebSocket to ${config.host}:${config.port}/ws (req=$wsReqId)",
            requestId = wsReqId,
        )

        val closedNotified = AtomicBoolean(false)
        val frameLogAggregator = WsFrameLogAggregator(debugRecorder)
        debugRecorder?.setPendingFlush(frameLogAggregator::flush)
        fun notifyClosedOnce(reason: String?, httpStatusCode: Int? = null) {
            finishWsConnectTrace()
            if (closedNotified.compareAndSet(false, true)) {
                onClosed(reason, httpStatusCode)
            }
        }

        // Bound the HTTP 101 upgrade handshake with the REST readTimeout so a blackholed upgrade
        // cannot hang CONNECTING forever; OkHttp resets socket.soTimeout to 0 immediately after the
        // 101 upgrade in RealConnection.newWebSocketStreams.
        val callClient =
            wsClient
                .newBuilder()
                .readTimeout(httpClient.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                .apply {
                    if (onActivity != null && req.url.scheme == "http") {
                        socketFactory(ProgressTrackingSocketFactory(onReadProgress = onActivity))
                    }
                }
                .build()

        return callClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    finishWsConnectTrace()
                    val negotiatedExt =
                        response.header("Sec-WebSocket-Extensions")?.trim()?.takeIf {
                            it.isNotEmpty()
                        }
                    val resolvedReqId =
                        response.header(REQUEST_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: wsReqId
                    val extSuffix = negotiatedExt?.let { ", ext=$it" }.orEmpty()
                    debugRecorder?.record(
                        category = "ws",
                        event = "ws_open",
                        detail =
                            "WebSocket connected (HTTP ${response.code}, req=$resolvedReqId$extSuffix)",
                        requestId = resolvedReqId,
                    )
                    onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    onActivity?.invoke()
                    runCatching {
                        appTrace(AppTrace.WS_DECODE_ENVELOPE) { decodeWsServerEvent(text) }
                    }
                        .onSuccess { event ->
                            frameLogAggregator.onFrame(event, text)
                            onEvent(event)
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
