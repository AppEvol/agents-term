package com.appevol.agentsterm

import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.ArtifactsResponse
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.PtyClientCommand
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.PublishArtifactGistRequest
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.SingleArtifactResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isShell
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Companion route handler for [FakeAgentsTermDaemon] covering attachments, HTML artifacts,
 * interactive PTY WebSockets, debug dump listings, and HTTP app-inspection routes so the fake stays
 * aligned with `daemon/src/server/mod.rs`.
 */
internal class FakeDaemonExtraRoutes(
    private val lock: Any,
    private val findTabLocked: (String) -> TabRecord?,
    private val allocateNextSeqLocked: (String) -> Long,
    private val broadcast: (WsServerEvent) -> Unit,
    private val uploadedDebugDumps: () -> List<DebugDumpUploadRequest>,
    private val connectedClientCount: () -> Int,
    private val latestAppHello: () -> Map<String, Any?>?,
    private val requestAppCommand:
        (command: String, argsJson: String, timeoutMs: Long) -> Map<String, Any?>,
    private val jsonResponse: (code: Int, body: String) -> MockResponse,
) {
    private data class StoredAttachment(
        val meta: MessageAttachment,
        val bytes: ByteArray,
    )

    private data class StoredArtifact(
        val meta: HtmlArtifact,
        val html: String,
    )

    private data class StoredInlineImage(
        val bytes: ByteArray,
        val mimeType: String,
        val etag: String,
    )

    private val attachmentCounter = AtomicInteger(0)
    private val artifactCounter = AtomicInteger(0)
    private val attachmentsByTab = mutableMapOf<String, LinkedHashMap<String, StoredAttachment>>()
    private val inlineImagesByTab = mutableMapOf<String, MutableMap<String, StoredInlineImage>>()
    private val artifactsByTab = mutableMapOf<String, LinkedHashMap<String, StoredArtifact>>()
    private val ptyInitialBytesByTab = mutableMapOf<String, ByteArray>()
    val recordedPtyInputs: MutableList<Pair<String, ByteArray>> = CopyOnWriteArrayList()

    fun seedInlineImage(
        tabId: String,
        path: String,
        bytes: ByteArray,
        mimeType: String = "image/png",
        etag: String = "\"fake-${path.hashCode()}\"",
    ) {
        synchronized(lock) {
            inlineImagesByTab.getOrPut(tabId) { LinkedHashMap() }[path] =
                StoredInlineImage(bytes = bytes.copyOf(), mimeType = mimeType, etag = etag)
        }
    }

    fun seedPtyOutput(tabId: String, bytes: ByteArray) {
        synchronized(lock) { ptyInitialBytesByTab[tabId] = bytes.copyOf() }
    }

    fun artifactsForTabLocked(tabId: String): List<HtmlArtifact> =
        artifactsByTab[tabId]?.values?.map { it.meta }.orEmpty()

    fun handleCoreExtraRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? =
        when {
            method == "GET" && path == "/api/debug/dumps" -> handleListDebugDumps()
            method == "GET" && path == "/api/app/status" -> handleAppStatus()
            method == "POST" && path == "/api/app/command" -> handleAppCommand(request)
            else -> null
        }

    fun handleTabExtraRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? =
        handleAttachmentsRoute(method, path, request)
            ?: handleInlineImageRoute(method, path, request)
            ?: handleArtifactsRoute(method, path, request)
            ?: handlePtyRoute(method, path)

    private fun handleListDebugDumps(): MockResponse {
        val dumps =
            uploadedDebugDumps().map { req ->
                val id = req.dumpId.orEmpty().ifBlank { "dump" }
                val dirName = "20261124_$id"
                mapOf(
                    "dirName" to dirName,
                    "remoteDir" to "/home/ci/.agents-term/debug-dumps/$dirName",
                    "files" to listOf("events.ndjson", "meta.json", "state.json", "summary.md"),
                )
            }
        val payload =
            mapOf(
                "root" to "/home/ci/.agents-term/debug-dumps",
                "dumps" to dumps,
            )
        return jsonResponse(200, encodeMapJson(payload))
    }

    private fun handleAppStatus(): MockResponse {
        val clientsCount = connectedClientCount()
        val hello = latestAppHello()
        val enabled = hello?.get("enabled") as? Boolean ?: false
        val controlEnabled = hello?.get("controlEnabled") as? Boolean ?: false
        val recordingEnabled = hello?.get("recordingEnabled") as? Boolean ?: false
        val commands = (hello?.get("commands") as? List<*>)?.map { it.toString() }.orEmpty()
        val now = System.currentTimeMillis()
        val summary =
            if (clientsCount > 0) {
                mapOf(
                    "clientId" to "fake_client_1",
                    "connectedAt" to now,
                    "helloAt" to (if (hello != null) now else null),
                    "enabled" to enabled,
                    "supportsReporter" to (hello != null),
                    "appVersion" to (hello?.get("appVersion") as? String),
                    "device" to (hello?.get("device") as? String),
                    "commands" to commands,
                    "supportsControl" to (hello?.get("supportsControl") as? Boolean ?: false),
                    "controlEnabled" to controlEnabled,
                    "recordingEnabled" to recordingEnabled,
                )
            } else {
                null
            }
        val ready = summary != null && enabled
        val controlReady = ready && controlEnabled
        val reason =
            when {
                ready -> null
                clientsCount == 0 -> "no_app_connected"
                hello != null -> "inspection_disabled"
                else -> "unsupported_app"
            }
        val controlReason =
            when {
                controlReady -> null
                !ready -> reason
                else -> "control_disabled"
            }
        val payload =
            mapOf(
                "connectedClients" to clientsCount,
                "ready" to ready,
                "reason" to reason,
                "activeClient" to if (ready) summary else null,
                "controlReady" to controlReady,
                "controlReason" to controlReason,
                "clients" to listOfNotNull(summary),
            )
        return jsonResponse(200, encodeMapJson(payload))
    }

    private fun handleAppCommand(request: RecordedRequest): MockResponse {
        val raw = request.body.readUtf8()
        val parsed = decodeMapJson(raw)
        val command = (parsed["command"] as? String)?.trim().orEmpty()
        if (command.isEmpty()) {
            return jsonResponse(
                400,
                encodeMapJson(
                    mapOf("ok" to false, "code" to "invalid_request", "error" to "Missing command"),
                ),
            )
        }
        val argsMap = parsed["args"] as? Map<*, *>
        val argsJson = if (argsMap != null) encodeMapJson(argsMap) else "{}"
        val timeoutMs = (parsed["timeoutMs"] as? Number)?.toLong() ?: 10_000L
        val started = System.currentTimeMillis()
        val frame = runCatching {
            requestAppCommand(command, argsJson, timeoutMs)
        }
            .getOrElse { err ->
                return jsonResponse(
                    503,
                    encodeMapJson(
                        mapOf(
                            "ok" to false,
                            "code" to "no_app_connected",
                            "error" to (err.message ?: "App command failed"),
                        ),
                    ),
                )
            }
        val ok = frame["ok"] as? Boolean ?: false
        return if (ok) {
            jsonResponse(
                200,
                encodeMapJson(
                    mapOf(
                        "ok" to true,
                        "clientId" to "fake_client_1",
                        "command" to command,
                        "elapsedMs" to (System.currentTimeMillis() - started).coerceAtLeast(0L),
                        "result" to (frame["result"] ?: emptyMap<String, Any?>()),
                    ),
                ),
            )
        } else {
            val code = (frame["code"] as? String).orEmpty().ifBlank { "command_failed" }
            val error = (frame["error"] as? String).orEmpty().ifBlank { "App command failed" }
            val httpStatus =
                if (code == "control_disabled" || code == "inspection_disabled") 403 else 400
            jsonResponse(
                httpStatus,
                encodeMapJson(mapOf("ok" to false, "code" to code, "error" to error)),
            )
        }
    }

    private fun handleAttachmentsRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? {
        val postMatch = Regex("^/api/tabs/([^/]+)/attachments$").matchEntire(path)
        if (postMatch != null) {
            return if (method == "POST") {
                handleUploadAttachment(postMatch.groupValues[1], request.body.readByteArray())
            } else {
                jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        val getMatch = Regex("^/api/tabs/([^/]+)/attachments/([^/]+)$").matchEntire(path)
        if (getMatch != null) {
            return if (method == "GET") {
                handleDownloadAttachment(getMatch.groupValues[1], getMatch.groupValues[2])
            } else {
                jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        return null
    }

    private fun handleUploadAttachment(tabId: String, bytes: ByteArray): MockResponse {
        val tab =
            synchronized(lock) { findTabLocked(tabId) }
                ?: return jsonResponse(404, """{"error":"Tab not found"}""")
        if (tab.agent.isShell) {
            return jsonResponse(400, """{"error":"Shell tabs cannot receive images"}""")
        }
        if (bytes.isEmpty()) {
            return jsonResponse(400, """{"error":"The image is empty"}""")
        }
        val (mime, ext) =
            sniffImageType(bytes)
                ?: return jsonResponse(
                    415,
                    """{"error":"Unsupported image format. Use PNG, JPEG, GIF, WebP or BMP."}""",
                )
        val id = "att_${attachmentCounter.incrementAndGet()}"
        val attachment =
            MessageAttachment(
                id = id,
                name = "$id.$ext",
                mimeType = mime,
                bytes = bytes.size.toLong(),
                path = "/home/ci/.agents-term/tabs/$tabId/attachments/$id.$ext",
            )
        synchronized(lock) {
            attachmentsByTab.getOrPut(tabId) { LinkedHashMap() }[id] =
                StoredAttachment(meta = attachment, bytes = bytes)
        }
        return jsonResponse(200, encodeAgentsTermJson(UploadAttachmentResponse(attachment)))
    }

    private fun handleDownloadAttachment(tabId: String, attachmentId: String): MockResponse {
        val stored =
            synchronized(lock) { attachmentsByTab[tabId]?.get(attachmentId) }
                ?: return jsonResponse(404, """{"error":"Attachment not found"}""")
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", stored.meta.mimeType)
            .addHeader("Cache-Control", "private, max-age=31536000, immutable")
            .setBody(Buffer().write(stored.bytes))
    }

    private fun handleInlineImageRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? {
        val match = Regex("^/api/tabs/([^/]+)/image$").matchEntire(path) ?: return null
        if (method != "GET") {
            return jsonResponse(405, """{"error":"Method not allowed"}""")
        }
        val tabId = match.groupValues[1]
        val tab =
            synchronized(lock) { findTabLocked(tabId) }
                ?: return jsonResponse(404, """{"error":"Tab not found"}""")
        val requestedPath = request.requestUrl?.queryParameter("path")?.trim().orEmpty()
        if (requestedPath.isEmpty()) {
            return jsonResponse(400, """{"error":"Invalid path"}""")
        }
        val stored =
            synchronized(lock) {
                inlineImagesByTab[tab.id]?.get(requestedPath)
                    ?: inlineImagesByTab[tab.id]?.get("${tab.cwd.trimEnd('/')}/$requestedPath")
            } ?: return jsonResponse(404, """{"error":"Image not found"}""")
        if (sniffImageType(stored.bytes) == null) {
            return jsonResponse(415, """{"error":"File is not a supported image"}""")
        }
        val ifNoneMatch = request.getHeader("If-None-Match")?.trim()
        if (ifNoneMatch != null && ifNoneMatch == stored.etag) {
            return MockResponse()
                .setResponseCode(304)
                .addHeader("Content-Type", stored.mimeType)
                .addHeader("ETag", stored.etag)
                .addHeader("Cache-Control", "private, no-cache")
                .addHeader("X-Content-Type-Options", "nosniff")
        }
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", stored.mimeType)
            .addHeader("ETag", stored.etag)
            .addHeader("Cache-Control", "private, no-cache")
            .addHeader("X-Content-Type-Options", "nosniff")
            .setBody(Buffer().write(stored.bytes))
    }

    private fun handleArtifactsRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? {
        val listMatch = Regex("^/api/tabs/([^/]+)/artifacts$").matchEntire(path)
        if (listMatch != null) {
            val tabId = listMatch.groupValues[1]
            return when (method) {
                "GET" -> handleListArtifacts(tabId)
                "POST" -> handleCreateArtifact(tabId, request.body.readUtf8())
                else -> jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        val contentMatch = Regex("^/api/tabs/([^/]+)/artifacts/([^/]+)/content$").matchEntire(path)
        if (contentMatch != null) {
            return if (method == "GET") {
                handleGetArtifactContent(contentMatch.groupValues[1], contentMatch.groupValues[2])
            } else {
                jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        val gistMatch =
            Regex("^/api/tabs/([^/]+)/artifacts/([^/]+)/publish-gist$").matchEntire(path)
        if (gistMatch != null) {
            return if (method == "POST") {
                handlePublishArtifactGist(
                    gistMatch.groupValues[1],
                    gistMatch.groupValues[2],
                    request.body.readUtf8(),
                )
            } else {
                jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        val itemMatch = Regex("^/api/tabs/([^/]+)/artifacts/([^/]+)$").matchEntire(path)
        if (itemMatch != null) {
            val tabId = itemMatch.groupValues[1]
            val artifactId = itemMatch.groupValues[2]
            return when (method) {
                "GET" -> handleGetArtifact(tabId, artifactId)
                "PUT" -> handleUpdateArtifact(tabId, artifactId, request.body.readUtf8())
                else -> jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }
        return null
    }

    private fun handleListArtifacts(tabId: String): MockResponse {
        val artifacts =
            synchronized(lock) {
                if (findTabLocked(tabId) == null)
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                artifactsForTabLocked(tabId)
            }
        return jsonResponse(200, encodeAgentsTermJson(ArtifactsResponse(artifacts)))
    }

    private fun handleCreateArtifact(tabId: String, body: String): MockResponse {
        val parsed = decodeMapJson(body)
        val html =
            parsed["html"] as? String
                ?: return jsonResponse(
                    400,
                    """{"error":"Field 'html' is required and must be a string"}""",
                )
        if (html.isBlank()) {
            return jsonResponse(400, """{"error":"Artifact HTML cannot be empty"}""")
        }
        val title = (parsed["title"] as? String)?.trim().orEmpty().ifBlank { "HTML Artifact" }
        val messageId = (parsed["messageId"] as? String)?.trim()?.ifBlank { null }
        val htmlBytes = html.toByteArray(Charsets.UTF_8)
        val id = "art_${artifactCounter.incrementAndGet()}"
        val artifact =
            HtmlArtifact(
                id = id,
                tabId = tabId,
                messageId = messageId,
                title = title,
                mimeType = "text/html; charset=utf-8",
                bytes = htmlBytes.size.toLong(),
                sha256 = sha256Hex(htmlBytes),
                createdAt = System.currentTimeMillis(),
            )
        val seq =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                artifactsByTab.getOrPut(tabId) { LinkedHashMap() }[id] =
                    StoredArtifact(meta = artifact, html = html)
                allocateNextSeqLocked(tabId)
            }
        broadcast(WsServerEvent.ArtifactCreated(tabId = tabId, seq = seq, artifact = artifact))
        return jsonResponse(200, encodeAgentsTermJson(SingleArtifactResponse(artifact)))
    }

    private fun handleGetArtifact(tabId: String, artifactId: String): MockResponse {
        val artifact =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                artifactsByTab[tabId]?.get(artifactId)?.meta
            } ?: return jsonResponse(404, """{"error":"Artifact not found"}""")
        return jsonResponse(200, encodeAgentsTermJson(SingleArtifactResponse(artifact)))
    }

    private fun handleUpdateArtifact(
        tabId: String,
        artifactId: String,
        body: String,
    ): MockResponse {
        val parsed = decodeMapJson(body)
        val html =
            parsed["html"] as? String
                ?: return jsonResponse(
                    400,
                    """{"error":"Field 'html' is required and must be a string"}""",
                )
        if (html.isBlank()) {
            return jsonResponse(400, """{"error":"Artifact HTML cannot be empty"}""")
        }
        val htmlBytes = html.toByteArray(Charsets.UTF_8)
        val (updated, seq) =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                val map = artifactsByTab[tabId]
                val existing =
                    map?.get(artifactId)
                        ?: return jsonResponse(404, """{"error":"Artifact not found"}""")
                val nextTitle =
                    (parsed["title"] as? String)?.trim()?.ifBlank { null } ?: existing.meta.title
                val nextMeta =
                    existing.meta.copy(
                        title = nextTitle,
                        bytes = htmlBytes.size.toLong(),
                        sha256 = sha256Hex(htmlBytes),
                        updatedAt = System.currentTimeMillis(),
                    )
                map[artifactId] = StoredArtifact(meta = nextMeta, html = html)
                nextMeta to allocateNextSeqLocked(tabId)
            }
        broadcast(WsServerEvent.ArtifactUpdated(tabId = tabId, seq = seq, artifact = updated))
        return jsonResponse(200, encodeAgentsTermJson(SingleArtifactResponse(updated)))
    }

    private fun handleGetArtifactContent(tabId: String, artifactId: String): MockResponse {
        val stored =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                artifactsByTab[tabId]?.get(artifactId)
            } ?: return jsonResponse(404, """{"error":"Artifact not found"}""")
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "text/html; charset=utf-8")
            .addHeader("X-Content-Type-Options", "nosniff")
            .addHeader("Content-Security-Policy", "sandbox; default-src 'none'")
            .addHeader("Content-Disposition", "attachment; filename=\"$artifactId.html\"")
            .addHeader("Cache-Control", "private, no-cache")
            .setBody(stored.html)
    }

    private fun handlePublishArtifactGist(
        tabId: String,
        artifactId: String,
        body: String,
    ): MockResponse {
        val req =
            if (body.isBlank()) {
                PublishArtifactGistRequest()
            } else {
                decodeAgentsTermJson<PublishArtifactGistRequest>(body)
            }
        val force = req.force == true
        val (artifact, alreadyPublished, seq) =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                val map = artifactsByTab[tabId]
                val existing =
                    map?.get(artifactId)
                        ?: return jsonResponse(404, """{"error":"Artifact not found"}""")
                if (!force && !existing.meta.gistId.isNullOrBlank()) {
                    Triple(existing.meta, true, null)
                } else {
                    val gistId = "0123456789abcdef0123456789abcdef"
                    val gistUrl = "https://gist.github.com/ci/$gistId"
                    val next = existing.meta.copy(gistId = gistId, gistUrl = gistUrl)
                    map[artifactId] = existing.copy(meta = next)
                    Triple(next, false, allocateNextSeqLocked(tabId))
                }
            }
        if (seq != null) {
            broadcast(WsServerEvent.ArtifactUpdated(tabId = tabId, seq = seq, artifact = artifact))
        }
        return jsonResponse(
            200,
            encodeAgentsTermJson(
                PublishArtifactGistResponse(
                    artifact = artifact,
                    gistId = artifact.gistId,
                    gistUrl = artifact.gistUrl,
                    alreadyPublished = alreadyPublished,
                ),
            ),
        )
    }

    private fun handlePtyRoute(method: String, path: String): MockResponse? {
        val ptyMatch = Regex("^/api/tabs/([^/]+)/pty$").matchEntire(path) ?: return null
        if (method != "GET") return jsonResponse(405, """{"error":"Method not allowed"}""")
        val tabId = ptyMatch.groupValues[1]
        val initialBytes =
            synchronized(lock) {
                if (findTabLocked(tabId) == null) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                ptyInitialBytesByTab[tabId] ?: "ci-test-vm:$ ".toByteArray(Charsets.UTF_8)
            }
        return MockResponse()
            .withWebSocketUpgrade(
                object : WebSocketListener() {
                    private var nextSeq = initialBytes.size.toLong()

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val ready =
                            PtyServerControl.Ready(
                                baseSeq = 0L,
                                cols = 80,
                                nextSeq = nextSeq,
                                replayFrom = 0L,
                                rows = 24,
                                running = true,
                                sessionId = "fake_pty_$tabId",
                                truncated = false,
                            )
                        webSocket.send(encodeAgentsTermJson(ready))
                        if (initialBytes.isNotEmpty()) {
                            webSocket.send(framePtyBinary(0L, initialBytes))
                        }
                        webSocket.send(
                            encodeAgentsTermJson(PtyServerControl.ReplayEnd(seq = nextSeq)),
                        )
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val raw = bytes.toByteArray()
                        recordedPtyInputs.add(tabId to raw)
                        val startSeq = nextSeq
                        nextSeq += raw.size
                        webSocket.send(framePtyBinary(startSeq, raw))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        runCatching { decodeAgentsTermJson<PtyClientCommand>(text) }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                },
            )
    }
}

private fun framePtyBinary(startSeq: Long, payload: ByteArray): ByteString {
    val framed = ByteArray(8 + payload.size)
    ByteBuffer.wrap(framed, 0, 8).order(ByteOrder.BIG_ENDIAN).putLong(startSeq)
    payload.copyInto(framed, destinationOffset = 8)
    return framed.toByteString()
}

private fun ByteArray.startsWithBytes(vararg prefix: Int): Boolean =
    size >= prefix.size && prefix.indices.all { i -> (this[i].toInt() and 0xFF) == prefix[i] }

private fun ByteArray.matchesAsciiAt(offset: Int, expected: String): Boolean =
    size >= offset + expected.length &&
        String(this, offset, expected.length, Charsets.US_ASCII) == expected

private fun sniffImageType(bytes: ByteArray): Pair<String, String>? =
    when {
        bytes.startsWithBytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) ->
            "image/png" to "png"
        bytes.startsWithBytes(0xFF, 0xD8, 0xFF) -> "image/jpeg" to "jpg"
        bytes.matchesAsciiAt(0, "GIF87a") || bytes.matchesAsciiAt(0, "GIF89a") ->
            "image/gif" to "gif"
        bytes.matchesAsciiAt(0, "RIFF") && bytes.matchesAsciiAt(8, "WEBP") -> "image/webp" to "webp"
        bytes.startsWithBytes(0x42, 0x4D) -> "image/bmp" to "bmp"
        else -> null
    }

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun decodeMapJson(raw: String): Map<String, Any?> =
    if (raw.isBlank()) {
        emptyMap()
    } else {
        @Suppress("UNCHECKED_CAST")
        (AgentsTermMoshi.adapter(Any::class.java).fromJson(raw) as? Map<String, Any?>).orEmpty()
    }

private fun encodeMapJson(value: Map<*, *>): String =
    AgentsTermMoshi.adapter(Any::class.java).toJson(value)
