package com.appevol.agentsterm

import com.appevol.agentsterm.data.AgentsTermApiClient
import com.appevol.agentsterm.data.AgentsTermRepository
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionSettings
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.MESSAGES_PAGE_SIZE
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WsServerEnvelope
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString

internal object TlcTraceValidator {
    private val repoRoot: File by lazy { locateRepoRoot() }

    private val tlaJarPath: String by lazy {
        val script = File(repoRoot, "scripts/run-tla-checks.sh")
        check(script.isFile) { "Missing TLA runner script at ${script.absolutePath}" }
        val proc =
            ProcessBuilder(script.absolutePath, "--ensure-jar")
                .directory(repoRoot)
                .redirectErrorStream(true)
                .start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        val finished = proc.waitFor(120, TimeUnit.SECONDS)
        check(finished && proc.exitValue() == 0) {
            "Failed to prepare tla2tools.jar (exit=${if (finished) proc.exitValue() else -1}):\n$output"
        }
        output.lineSequence().last().trim()
    }

    fun validateTrace(traceModuleSource: String, label: String) {
        val workDir = Files.createTempDirectory("tla-trace-$label-").toFile()
        val metaDir = File(workDir, "meta").apply { mkdirs() }
        try {
            File(workDir, "TraceData.tla").writeText(traceModuleSource)
            val specDir = File(repoRoot, "specs/tla")
            val proc =
                ProcessBuilder(
                        "java",
                        "-XX:+UseParallelGC",
                        "-DTLA-Library=${workDir.absolutePath}:${specDir.absolutePath}",
                        "-cp",
                        tlaJarPath,
                        "tlc2.TLC",
                        "-workers",
                        "1",
                        "-cleanup",
                        "-metadir",
                        metaDir.absolutePath,
                        "-config",
                        File(specDir, "TabHistorySyncTrace.cfg").absolutePath,
                        File(specDir, "TabHistorySyncTrace.tla").absolutePath,
                    )
                    .directory(repoRoot)
                    .redirectErrorStream(true)
                    .start()
            val output = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(60, TimeUnit.SECONDS)
            if (!finished || proc.exitValue() != 0) {
                val lines = output.lines()
                val errors = lines.filter { it.startsWith("Error:") }.joinToString("\n")
                val tail = lines.takeLast(20).joinToString("\n")
                val stepSnippet = extractTraceSnippet(traceModuleSource, output)
                throw AssertionError(
                    "TLC trace validation failed for '$label' " +
                        "(exit=${if (finished) proc.exitValue() else -1}):\n$errors\n---\n$tail$stepSnippet",
                )
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun extractTraceSnippet(traceModuleSource: String, tlcOutput: String): String {
        val lastIdx =
            Regex("""/\\ idx = (\d+)""")
                .findAll(tlcOutput)
                .lastOrNull()
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return ""
        val stepIndex = lastIdx - 1
        val pos = traceModuleSource.indexOf("step |-> $stepIndex,")
        if (pos < 0) return ""
        val from = (pos - 800).coerceAtLeast(0)
        val to = (pos + 900).coerceAtMost(traceModuleSource.length)
        return "\nTrace around step $stepIndex:\n" + traceModuleSource.substring(from, to)
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "specs/tla/TabHistorySyncTrace.tla").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate repository root containing specs/tla/TabHistorySyncTrace.tla")
    }
}

internal class TlaTraceRecorder(private val allTabs: List<String>) {
    private val records = mutableListOf<String>()

    fun record(
        action: String,
        connected: Boolean,
        gen: Int,
        serverTabs: Set<String>,
        serverMsgs: Map<String, List<ChatMessage>>,
        repo: AgentsTermRepository,
    ) {
        val step = records.size
        val uiState = repo.state.value
        val effState = repo.snapshotStateWithPendingDeltas()
        val clientTabs = uiState.tabs.map { it.id }.toSet()
        val selected = uiState.selectedTabId ?: "NONE"
        val rec = buildString {
            append("  [\n")
            append("    step |-> ").append(step).append(",\n")
            append("    action |-> ").append(tlaStr(action)).append(",\n")
            append("    connected |-> ").append(if (connected) "TRUE" else "FALSE").append(",\n")
            append("    gen |-> ").append(gen).append(",\n")
            append("    serverTabs |-> ").append(tlaStringSet(serverTabs)).append(",\n")
            append("    clientTabs |-> ").append(tlaStringSet(clientTabs)).append(",\n")
            append("    selectedTab |-> ").append(tlaStr(selected)).append(",\n")
            append("    syncedTabs |-> ").append(tlaStringSet(uiState.syncedTabIds)).append(",\n")
            append("    loadingTabs |-> ").append(tlaStringSet(uiState.loadingTabIds)).append(",\n")
            append("    serverMsgs |-> ").append(tlaTabMsgsMap(serverMsgs)).append(",\n")
            append("    clientMsgs |-> ").append(tlaTabMsgsMap(uiState.messagesByTab)).append(",\n")
            append("    effectiveMsgs |-> ")
                .append(tlaTabMsgsMap(effState.messagesByTab))
                .append("\n")
            append("  ]")
        }
        records.add(rec)
    }

    fun toTlaModule(): String = buildString {
        append("---- MODULE TraceData ----\n")
        append("EXTENDS Integers, Sequences\n\n")
        append("TraceTabs == ").append(tlaStringSet(allTabs.toSet())).append("\n\n")
        append("Trace == <<\n")
        append(records.joinToString(",\n"))
        append("\n>>\n")
        append("====\n")
    }

    private fun tlaStr(value: String): String = "\"$value\""

    private fun tlaStringSet(values: Set<String>): String =
        values.sorted().joinToString(prefix = "{", postfix = "}", separator = ", ") { tlaStr(it) }

    private fun tlaTabMsgsMap(map: Map<String, List<ChatMessage>>): String {
        val entries = allTabs.map { tabId -> "$tabId |-> ${tlaMsgSeq(map[tabId].orEmpty())}" }
        return entries.joinToString(prefix = "[", postfix = "]", separator = ", ")
    }

    private fun tlaMsgSeq(msgs: List<ChatMessage>): String {
        if (msgs.isEmpty()) return "<<>>"
        return msgs.joinToString(prefix = "<<", postfix = ">>", separator = ", ") { msg ->
            val numericId = msg.id.removePrefix("m").toInt()
            "[id |-> $numericId, status |-> ${tlaStr(msg.status)}, " +
                "textLen |-> ${msg.text.length}, thinkLen |-> ${(msg.thinking ?: "").length}]"
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class TabSyncVerificationHarness(
    private val testScope: TestScope,
    dispatcher: TestDispatcher,
    val allTabs: List<String> = listOf("t1", "t2"),
    val deltaFlushIntervalMs: Long = 50L,
    val recorder: TlaTraceRecorder = TlaTraceRecorder(allTabs),
) {
    private class MemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        private var lastTabId: String? = null

        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    class FakeSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEnvelope) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
    ) : WebSocket {
        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEnvelope) = onEventCb(ev)

        fun emitClosed(reason: String = "EOF") = onClosedCb(reason, null)

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = true

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    class PendingGet(
        val tabId: String,
        val after: String?,
        val before: String?,
        val capturedResponse: TabMessagesResponse,
        private val deferred: CompletableDeferred<TabMessagesResponse>,
    ) {
        var onBeforeReturn: (() -> Unit)? = null

        fun isCompleted(): Boolean = deferred.isCompleted

        fun complete() {
            deferred.complete(capturedResponse)
        }
    }

    private inner class ControllableApi : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        val pendingGets = mutableListOf<PendingGet>()
        var autoCompleteGets = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse =
            DeleteTabResponse(ok = true)

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEnvelope) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket = FakeSocket(onOpen, onEvent, onClosed).also { sockets.add(it) }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            after: String?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            val captured = buildMessagesResponse(tabId, after, before, limit)
            if (autoCompleteGets) return captured
            val deferred = CompletableDeferred<TabMessagesResponse>()
            val pending = PendingGet(tabId, after, before, captured, deferred)
            pendingGets.add(pending)
            val result = deferred.await()
            pending.onBeforeReturn?.invoke()
            return result
        }
    }

    private val api = ControllableApi()
    private val config = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
    private var virtualClockMs = 1_000L
    private var msgSeq = 0

    val serverTabs = linkedSetOf<String>()
    val serverMsgs = mutableMapOf<String, MutableList<ChatMessage>>()
    var connected = false
        private set

    var gen = 1
        private set

    val repo =
        AgentsTermRepository(
            api = api,
            settings = MemorySettings(config),
            reconnectBaseDelayMs = 60_000L,
            reconnectMaxDelayMs = 60_000L,
            deltaFlushIntervalMs = deltaFlushIntervalMs,
            clockMs = { virtualClockMs },
            ioDispatcher = dispatcher,
        )

    private val currentSocket: FakeSocket
        get() = api.sockets.last()

    fun pendingGets(): List<PendingGet> = api.pendingGets.filterNot { it.isCompleted() }

    fun connectInitial(initialTabs: List<String> = emptyList()) {
        initialTabs.forEach { tabId ->
            serverTabs.add(tabId)
            serverMsgs.putIfAbsent(tabId, mutableListOf())
        }
        repo.connect(config)
        testScope.runCurrent()
        currentSocket.emitOpen()
        connected = true
        currentSocket.emitEvent(
            WsServerEnvelope(type = "snapshot", tabs = serverTabRecords()),
        )
        testScope.runCurrent()
        record("init")
    }

    fun serverCreateTab(tabId: String) {
        serverTabs.add(tabId)
        serverMsgs[tabId] = mutableListOf()
        if (connected) {
            currentSocket.emitEvent(WsServerEnvelope(type = "tab_created", tab = tabRecord(tabId)))
            testScope.runCurrent()
        }
        record("server_create_tab")
    }

    fun serverCreateMessage(
        tabId: String,
        status: String = "streaming",
        text: String = "",
        thinking: String = "",
    ): ChatMessage {
        msgSeq += 1
        val msg =
            ChatMessage(
                id = "m$msgSeq",
                tabId = tabId,
                role = "assistant",
                text = text,
                thinking = thinking.ifEmpty { null },
                status = status,
                createdAt = msgSeq.toLong(),
            )
        serverMsgs.getOrPut(tabId) { mutableListOf() }.add(msg)
        if (connected) {
            currentSocket.emitEvent(
                WsServerEnvelope(type = "message_created", tabId = tabId, message = msg),
            )
            testScope.runCurrent()
        }
        record("server_create_message")
        return msg
    }

    fun serverStreamDelta(
        tabId: String,
        textDelta: String? = null,
        thinkingDelta: String? = null,
        advanceClockMs: Long = 10L,
    ) {
        virtualClockMs += advanceClockMs
        val list = serverMsgs[tabId] ?: error("Unknown tab $tabId")
        val tail = list.last()
        check(tail.status == "streaming") { "Cannot stream delta to non-streaming message" }
        val updated =
            tail.copy(
                text = tail.text + (textDelta ?: ""),
                thinking =
                    if (thinkingDelta != null) (tail.thinking ?: "") + thinkingDelta
                    else tail.thinking,
            )
        list[list.lastIndex] = updated
        if (connected) {
            currentSocket.emitEvent(
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = tabId,
                    messageId = tail.id,
                    textDelta = textDelta,
                    thinkingDelta = thinkingDelta,
                ),
            )
            testScope.runCurrent()
        }
        record("ws_delta")
    }

    fun serverFinishMessage(tabId: String) {
        val list = serverMsgs[tabId] ?: error("Unknown tab $tabId")
        val tail = list.last()
        val done = tail.copy(status = "done")
        list[list.lastIndex] = done
        if (connected) {
            currentSocket.emitEvent(
                WsServerEnvelope(type = "message_updated", tabId = tabId, message = done),
            )
            testScope.runCurrent()
        }
        record("server_finish_message")
    }

    fun serverDeleteTab(tabId: String, recordStep: Boolean = true) {
        serverTabs.remove(tabId)
        serverMsgs.remove(tabId)
        if (connected) {
            currentSocket.emitEvent(WsServerEnvelope(type = "tab_deleted", tabId = tabId))
            testScope.runCurrent()
        }
        if (recordStep) {
            record("tab_deleted")
        }
    }

    fun selectTab(tabId: String) {
        repo.selectTab(tabId)
        testScope.runCurrent()
        record("select_tab")
    }

    fun startForegroundRefresh() {
        repo.ensureConnectedOnForeground()
        testScope.runCurrent()
        record("http_refresh_start")
    }

    fun startLoadOlder(tabId: String) {
        repo.loadOlderMessages(tabId)
        testScope.runCurrent()
        record("http_older_start")
    }

    fun completePendingGet(pending: PendingGet, action: String = "http_refresh_ok") {
        pending.complete()
        testScope.runCurrent()
        record(action)
    }

    fun flushPendingTimer() {
        virtualClockMs += deltaFlushIntervalMs + 10L
        testScope.advanceTimeBy(deltaFlushIntervalMs + 10L)
        testScope.runCurrent()
        record("flush_pending")
    }

    fun disconnect() {
        check(connected) { "Already disconnected" }
        connected = false
        gen += 1
        currentSocket.emitClosed("network drop")
        testScope.runCurrent()
        record("disconnect")
    }

    fun reconnectSnapshot() {
        check(!connected) { "Already connected" }
        repo.connect(config)
        testScope.runCurrent()
        currentSocket.emitOpen()
        connected = true
        currentSocket.emitEvent(
            WsServerEnvelope(type = "snapshot", tabs = serverTabRecords()),
        )
        testScope.runCurrent()
        record("ws_snapshot")
    }

    fun settleAndCheck() {
        // Complete any pending HTTP requests, visit every remaining tab so stale background tabs
        // also catch up, and flush pending timers before asserting full convergence.
        fun drainPending() {
            var guard = 0
            while (pendingGets().isNotEmpty() && guard < 15) {
                guard += 1
                pendingGets().first().complete()
                testScope.runCurrent()
            }
        }
        drainPending()
        val tabIds = repo.state.value.tabs.map { it.id }
        for (tabId in tabIds) {
            if (repo.state.value.selectedTabId != tabId) {
                repo.selectTab(tabId)
                testScope.runCurrent()
                drainPending()
            }
        }
        virtualClockMs += deltaFlushIntervalMs + 10L
        testScope.advanceTimeBy(deltaFlushIntervalMs + 10L)
        testScope.runCurrent()
        drainPending()
        record("settle_check")
    }

    fun close() {
        repo.disconnect()
    }

    private fun record(action: String) {
        recorder.record(
            action = action,
            connected = connected,
            gen = gen,
            serverTabs = serverTabs.toSet(),
            serverMsgs = serverMsgs.mapValues { it.value.toList() },
            repo = repo,
        )
    }

    private fun serverTabRecords(): List<TabRecord> = serverTabs.map(::tabRecord)

    private fun tabRecord(tabId: String): TabRecord {
        val msgs = serverMsgs[tabId].orEmpty()
        return TabRecord(
            id = tabId,
            title = "Tab $tabId",
            agent = "claude",
            cwd = "/work",
            status = if (msgs.lastOrNull()?.status == "streaming") "working" else "idle",
            lastMessagePreview = msgs.lastOrNull()?.text,
            messageCount = msgs.size,
            lastMessageId = msgs.lastOrNull()?.id,
        )
    }

    private fun buildMessagesResponse(
        tabId: String,
        after: String?,
        before: String?,
        limit: Int?,
    ): TabMessagesResponse {
        val all = serverMsgs[tabId].orEmpty().toList()
        val tab = tabRecord(tabId)
        val size = limit ?: MESSAGES_PAGE_SIZE
        return when {
            after != null -> {
                val pos = all.indexOfFirst { it.id == after }
                if (pos >= 0) {
                    TabMessagesResponse(
                        tab = tab,
                        messages = all.subList(pos + 1, all.size),
                        hasMore = false,
                        totalCount = all.size,
                        incremental = true,
                    )
                } else {
                    val start = (all.size - size).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = all.subList(start, all.size),
                        hasMore = start > 0,
                        totalCount = all.size,
                        incremental = false,
                    )
                }
            }

            before != null -> {
                val pos = all.indexOfFirst { it.id == before }
                val start = (pos - size).coerceAtLeast(0)
                TabMessagesResponse(
                    tab = tab,
                    messages = if (pos > 0) all.subList(start, pos) else emptyList(),
                    hasMore = start > 0,
                    totalCount = all.size,
                    incremental = false,
                )
            }

            else -> {
                val start = (all.size - size).coerceAtLeast(0)
                TabMessagesResponse(
                    tab = tab,
                    messages = all.subList(start, all.size),
                    hasMore = start > 0,
                    totalCount = all.size,
                    incremental = false,
                )
            }
        }
    }
}
