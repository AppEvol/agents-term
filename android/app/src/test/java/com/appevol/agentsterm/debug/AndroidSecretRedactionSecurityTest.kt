package com.appevol.agentsterm.debug

import android.app.Application
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.connect.BootstrapPhase
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.SshBootstrapController
import com.appevol.agentsterm.connect.SshBootstrapResult
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentSessionRef
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SanitizedWorkspaceSnapshot
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.ui.WindowSecureFlagTracker
import com.appevol.agentsterm.updates.DaemonUpdateController
import com.squareup.moshi.JsonReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidSecretRedactionSecurityTest {

    private class InMemorySettings(private var conn: ConnectionConfig = ConnectionConfig()) :
        ConnectionSettings {
        private var lastTabId: String? = null
        private val cwds = mutableMapOf<String, String>()

        override fun loadConnection(): ConnectionConfig = conn

        override fun saveConnection(config: ConnectionConfig) {
            conn = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = cwds[host]

        override fun saveLastCwd(host: String, cwd: String?) {
            if (cwd == null) cwds.remove(host) else cwds[host] = cwd
        }
    }

    private class NoOpWebSocket : WebSocket {
        override fun request() = okhttp3.Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = true

        override fun send(bytes: okio.ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class RecordingApi(debugRecorder: DebugRecorder? = null) :
        AgentsTermApiClient(debugRecorder) {
        val sentMessages = mutableListOf<Pair<String, String>>()

        override suspend fun sendMessage(
            config: ConnectionConfig,
            tabId: String,
            text: String,
            overridePermissionMode: PermissionMode?,
            attachmentIds: List<String>,
            skills: List<MessageSkillInput>,
            clientMutationId: String?,
            replyToMessageId: String?,
        ): SendMessageResponse {
            sentMessages += tabId to text
            return SendMessageResponse()
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
        ): WebSocket = NoOpWebSocket()
    }

    @Test
    fun sanitizeDebugTextRedactsBroadenedSecretFormatsAndIsIdempotent() {
        val samples =
            listOf(
                // Lowercase / mixed-case PEM private keys (complete & unterminated)
                "-----begin openssh private key-----\nSECRET_KEY_BODY_1\n-----end openssh private key-----" to
                    "SECRET_KEY_BODY_1",
                "prefix -----Begin Rsa Private Key-----\nTRUNCATED_KEY_BODY_2" to
                    "TRUNCATED_KEY_BODY_2",
                // Full bearer token charset (~ : % $ ! etc.)
                "Authorization: Bearer tok~abc:def+123/456=789%2F\$!@next" to "tok~abc:def",
                // JSON-escaped tokens (single & double escaped, complete & unterminated)
                """{"payload":"{\"token\":\"escaped_tok_111\",\"password\":\"escaped_pw_222\"}"}""" to
                    "escaped_tok_111",
                """{"payload":"{\"token\":\"escaped_tok_111\",\"password\":\"escaped_pw_222\"}"}""" to
                    "escaped_pw_222",
                """{"deep":"{\\"apiKey\\":\\"double_esc_333\\"}"}""" to "double_esc_333",
                """{"payload":"{\"token\":\"unterminated_esc_444"}""" to "unterminated_esc_444",
                // URL credentials
                "git clone https://alice:hunter2pass@github.com/org/repo.git" to "hunter2pass",
                "postgres://admin:p%40ssw0rd99@db.internal:5432/prod" to "p%40ssw0rd99",
                "https://ghp_1234567890abcdefghijklmnop:x-oauth-basic@github.com/org/repo" to
                    "ghp_1234567890abcdefghijklmnop",
                // Common API key prefixes (OpenAI, Anthropic, GitHub, Google, AWS, Slack, GitLab)
                "OPENAI_API_KEY=sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789" to
                    "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789",
                "key=sk-1234567890abcdefghijklmnopqr" to "1234567890abcdefghijklmnopqr",
                "ANTHROPIC_API_KEY=sk-ant-api03-ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210" to
                    "ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210",
                "gh=ghp_1234567890abcdefghijklmnopqrstuv" to "1234567890abcdefghijklmnopqrstuv",
                "pat=github_pat_11ABCDEFG_0123456789abcdefghij" to "11ABCDEFG_0123456789abcdefghij",
                "google=AIzaSyD1234567890abcdefghijklmnopqrstuv" to
                    "AIzaSyD1234567890abcdefghijklmnopqrstuv",
                "aws=AKIAIOSFODNN7EXAMPLE" to "AKIAIOSFODNN7EXAMPLE",
                "slack=xoxb-1234567890-1234567890-abcdef123456" to "abcdef123456",
                "gitlab=glpat-1234567890abcdefghij" to "1234567890abcdefghij",
            )

        for ((input, secret) in samples) {
            val cleaned = sanitizeDebugText(input)
            assertFalse(
                "Expected secret '$secret' to be redacted in: $cleaned",
                cleaned.contains(secret),
            )
            assertEquals(
                "sanitizeDebugText must be idempotent for: $input",
                cleaned,
                sanitizeDebugText(cleaned),
            )
        }
    }

    @Test
    fun sanitizeDebugTextPreservesCleanStringsAndAvoidsFalsePositives() {
        val fastPathClean = "type=message_updated tab=t1 msg=m1 msgStatus=complete"
        assertSame(fastPathClean, sanitizeDebugText(fastPathClean))

        val nonSecrets =
            listOf(
                "ssh://ned@100.71.219.26:22",
                "http://127.0.0.1:7501/api/tabs",
                "Connecting to ned@100.71.219.26:22 (auth=password, action=Bootstrap)",
                "task-1234567890abcdefghijklmnop",
                "disk-snapshot-2026-12-05-abcdefghij",
                "sk-short",
                "hasToken=true inputTokens=42",
            )
        for (benign in nonSecrets) {
            assertEquals(benign, sanitizeDebugText(benign))
        }
    }

    @Test
    fun buildSanitizedWorkspaceJsonRedactsSegmentsToolCallsAndTabMetadataWhileKeepingValidJson() {
        val openaiKey = "sk-proj-OpenAiSecretValue1234567890abcdef"
        val anthropicKey = "sk-ant-api03-AnthropicSecret1234567890abcdef"
        val githubPat = "ghp_GitHubTokenSecretValue1234567890ab"
        val googleKey = "AIzaSyDGoogleSecretKeyValue1234567890abc"
        val urlPass = "UrlPasswordSecret99"
        val segToken = "SegmentBearerSecret88"
        val toolInputToken = "ToolInputEscapedSecret77"
        val toolOutputKey = "TOOL_OUTPUT_PEM_KEY_BODY_66"
        val sysPromptToken = "SystemPromptSecret55"
        val previewToken = "PreviewSecret44"
        val queuedToken = "QueuedMessageSecret33"
        val summaryToken = "TaskSummarySecret22"
        val deniedToken = "DeniedActionSecret11"
        val signInToken = "SignInCommandSecret00"

        val tab =
            TabRecord(
                id = "t1",
                title = "Fix auth https://dev:$urlPass@git.example.com/repo",
                agent = AgentKind.Claude,
                cwd = "/home/ned/repo",
                systemPrompt = "Use Authorization: Bearer $sysPromptToken and $openaiKey",
                status = TabStatus.WORKING,
                statusDetail = "token=$summaryToken",
                sessionRef = AgentSessionRef(kind = "claude", value = "token: $summaryToken"),
                lastMessagePreview =
                    "Pairing agentsterm://connect?host=100.1.2.3&token=$previewToken",
                taskSummary = "Configured $githubPat",
                queuedMessages =
                    listOf(
                        QueuedMessage(
                            id = "q1",
                            text = "Run with $googleKey and token=$queuedToken",
                            attachments =
                                listOf(
                                    MessageAttachment(
                                        id = "a1",
                                        name = "token=$queuedToken.png",
                                        path = "/tmp/token=$queuedToken.png",
                                    ),
                                ),
                        ),
                    ),
            )
        val message =
            ChatMessage(
                id = "m1",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "Main reply with $anthropicKey",
                thinking = "Thinking about $openaiKey",
                segments =
                    listOf(
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "Streamed copy Bearer $segToken and $anthropicKey",
                        ),
                    ),
                toolCalls =
                    listOf(
                        ToolCallItem(
                            id = "tc1",
                            name = "bash",
                            inputSummary = "curl -H 'Authorization: Bearer $toolInputToken'",
                            inputJson =
                                """{"cmd":"echo '{\"token\":\"$toolInputToken\"}'","url":"https://u:$urlPass@host"}""",
                            output =
                                "-----BEGIN OPENSSH PRIVATE KEY-----\n$toolOutputKey\n-----END OPENSSH PRIVATE KEY-----",
                            status = ToolCallStatus.DONE,
                        ),
                    ),
                deniedActions =
                    listOf(
                        DeniedAction(
                            action = "bash",
                            displayName = "Run shell",
                            detail = "curl https://bot:$deniedToken@api.example.com",
                        ),
                    ),
                artifacts =
                    listOf(
                        HtmlArtifact(
                            id = "art1",
                            tabId = "t1",
                            title = "Report $githubPat",
                            gistUrl = "https://u:$deniedToken@gist.github.com/1",
                        ),
                    ),
                signInCommand = "cli login --token=$signInToken",
            )
        val state =
            WorkspaceState(
                config =
                    ConnectionConfig(
                        host = "100.71.219.26",
                        port = 7501,
                        token = "VmDaemonBearerTokenSecret",
                    ),
                connectionState = ConnectionState.CONNECTED,
                serverInfo =
                    ServerInfo(version = "0.5.0", protocolVersion = 1, hostname = "dev-vm"),
                tabs = listOf(tab),
                selectedTabId = "t1",
                messagesByTab = mapOf("t1" to listOf(message)),
            )

        val json = buildSanitizedWorkspaceJson(state)
        val allSecrets =
            listOf(
                "VmDaemonBearerTokenSecret",
                openaiKey,
                anthropicKey,
                githubPat,
                googleKey,
                urlPass,
                segToken,
                toolInputToken,
                toolOutputKey,
                sysPromptToken,
                previewToken,
                queuedToken,
                summaryToken,
                deniedToken,
                signInToken,
            )
        for (secret in allSecrets) {
            assertFalse("Secret leaked into workspace JSON: $secret", json.contains(secret))
        }

        // Must remain valid JSON and preserve non-secret structure.
        val decoded = decodeAgentsTermJson<SanitizedWorkspaceSnapshot>(json)
        assertEquals("100.71.219.26", decoded.host)
        assertEquals(7501, decoded.port)
        assertTrue(decoded.hasToken)
        assertEquals(1, decoded.serverProtocolVersion)
        assertEquals(1, decoded.tabs.size)
        assertEquals(1, decoded.activeTabMessages.size)
        assertEquals(1, decoded.activeTabMessages.single().segments.size)
        assertEquals(1, decoded.activeTabMessages.single().toolCalls.size)
    }

    @Test
    fun sanitizeJsonStringLeavesSafetyNetRedactsUnknownSecretFieldsWithoutCorruptingJson() {
        val rawJson =
            """{"port":7501,"hasToken":true,"futureToken":"raw_future_secret","nested":{"note":"-----BEGIN PRIVATE KEY-----\nUNTERMINATED_KEY_BODY","escaped":"{\"token\":\"nested_tok_99\"}"}}"""
        val sanitized = sanitizeJsonStringLeaves(rawJson)

        assertFalse(sanitized.contains("raw_future_secret"))
        assertFalse(sanitized.contains("UNTERMINATED_KEY_BODY"))
        assertFalse(sanitized.contains("nested_tok_99"))
        assertTrue(sanitized.contains(""""port":7501"""))
        assertTrue(sanitized.contains(""""hasToken":true"""))

        // Verify valid JSON by parsing with strict Moshi JsonReader.
        val reader = JsonReader.of(Buffer().writeUtf8(sanitized))
        reader.beginObject()
        val keys = mutableListOf<String>()
        while (reader.hasNext()) {
            keys += reader.nextName()
            reader.skipValue()
        }
        reader.endObject()
        assertEquals(listOf("port", "hasToken", "futureToken", "nested"), keys)
    }

    @Test
    fun sshBootstrapAndRollbackControllersRedactVisibleLogsWhilePreservingConnectToken() =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<Application>()
            val settings = SettingsStore(app)
            val recorder = DebugRecorder()
            val seenAuthHeaders = mutableListOf<String?>()
            val server = MockWebServer()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path == "/api/info") {
                            seenAuthHeaders += request.getHeader("Authorization")
                            return MockResponse()
                                .setResponseCode(200)
                                .setBody(
                                    """{"version":"0.5.0","protocolVersion":1,"hostname":"test-vm"}""",
                                )
                        }
                        return MockResponse().setResponseCode(404)
                    }
                }
            server.start()
            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val api = RecordingApi(recorder)
                val repo =
                    AgentsTermRepository(
                        api = api,
                        settings = InMemorySettings(),
                        debugRecorder = recorder,
                        ioDispatcher = Dispatchers.IO,
                    )

                val rawToken = "boot_tok_secret_987654"
                val daemonPort = server.port
                val rawUri = "agentsterm://connect?host=127.0.0.1&port=$daemonPort&token=$rawToken"
                val fakeSsh =
                    object : SshBootstrapClient(settings, recorder) {
                        override suspend fun bootstrapVm(
                            config: SshBootstrapConfig,
                            onPhase: (BootstrapPhase) -> Unit,
                            onHostFingerprint: (String) -> Unit,
                            onLog: (String) -> Unit,
                        ): SshBootstrapResult {
                            onLog("Pairing URI: $rawUri")
                            onLog("Token: $rawToken")
                            return SshBootstrapResult(
                                connectionConfig =
                                    ConnectionConfig(
                                        host = "127.0.0.1",
                                        port = daemonPort,
                                        token = rawToken,
                                    ),
                                rawPairingUri = rawUri,
                                hostFingerprint = "SHA256:testfp",
                            )
                        }

                        override suspend fun rollbackVmDaemon(
                            config: SshBootstrapConfig,
                            onPhase: (BootstrapPhase) -> Unit,
                            onHostFingerprint: (String) -> Unit,
                            onLog: (String) -> Unit,
                        ): SshBootstrapResult {
                            onLog("Restored daemon: $rawUri")
                            return SshBootstrapResult(
                                connectionConfig =
                                    ConnectionConfig(
                                        host = "127.0.0.1",
                                        port = daemonPort,
                                        token = rawToken,
                                    ),
                                rawPairingUri = rawUri,
                                hostFingerprint = "SHA256:testfp",
                            )
                        }
                    }

                var connectedCallbackCount = 0
                val bootstrapController =
                    SshBootstrapController(
                        settings = settings,
                        repo = repo,
                        sshClient = fakeSsh,
                        debugRecorder = recorder,
                        scope = testScope,
                        onBeforeConnect = {},
                        onBootstrapConnected = { connectedCallbackCount++ },
                    )
                val sshConfig =
                    SshBootstrapConfig(
                        host = "127.0.0.1",
                        username = "ned",
                        authMethod = SshAuthMethod.TAILSCALE_SSH,
                        daemonPort = daemonPort,
                    )
                bootstrapController.start(sshConfig)
                withTimeout(10_000L) {
                    while (
                        bootstrapController.bootstrapState.value.phase != BootstrapPhase.SUCCEEDED
                    ) {
                        delay(20L)
                    }
                }

                val uiState = bootstrapController.bootstrapState.value
                assertEquals(BootstrapPhase.SUCCEEDED, uiState.phase)
                assertEquals(1, connectedCallbackCount)
                assertTrue(uiState.logs.any { it.contains("token=[REDACTED]") })
                assertFalse(uiState.logs.any { it.contains(rawToken) })
                assertFalse(uiState.detectedPairingUri.orEmpty().contains(rawToken))
                assertFalse(recorder.toNdjson().contains(rawToken))
                // Auto-connect must still authenticate with the real token.
                assertEquals("Bearer $rawToken", seenAuthHeaders.first())

                val updateController =
                    DaemonUpdateController(
                        api = api,
                        repo = repo,
                        sshClient = fakeSsh,
                        debugRecorder = recorder,
                        scope = testScope,
                    )
                updateController.startSshBreakglassRollback(sshConfig)
                withTimeout(10_000L) {
                    while (!updateController.uiState.value.sshRollback.succeeded) {
                        delay(20L)
                    }
                }

                val rollbackState = updateController.uiState.value.sshRollback
                assertTrue(rollbackState.succeeded)
                assertTrue(rollbackState.logs.any { it.contains("token=[REDACTED]") })
                assertFalse(rollbackState.logs.any { it.contains(rawToken) })
                assertFalse(recorder.toNdjson().contains(rawToken))
                assertEquals("Bearer $rawToken", seenAuthHeaders.last())

                repo.disconnect()
            } finally {
                testScope.cancel()
                server.shutdown()
            }
        }

    @Test
    fun repositorySendMessageSkipsRawPayloadForShellTabsAndRedactsAgentTabs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recorder = DebugRecorder()
        val api = RecordingApi()
        val cfg = ConnectionConfig(host = "100.71.219.26", port = 7501, token = "tok")
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(cfg),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
            )

        val shellTab =
            TabRecord(
                id = "t-shell",
                title = "Shell",
                agent = AgentKind.Shell,
                cwd = "/home/ned",
                shellMode = ShellMode.COMMAND,
            )
        val agentTab =
            TabRecord(
                id = "t-claude",
                title = "Claude",
                agent = AgentKind.Claude,
                cwd = "/home/ned",
            )
        // Seed tabs via snapshot event on repository socket.
        val sockets = mutableListOf<(WsServerEvent) -> Unit>()
        val apiWithSocket =
            object : AgentsTermApiClient() {
                override suspend fun sendMessage(
                    config: ConnectionConfig,
                    tabId: String,
                    text: String,
                    overridePermissionMode: PermissionMode?,
                    attachmentIds: List<String>,
                    skills: List<MessageSkillInput>,
                    clientMutationId: String?,
                    replyToMessageId: String?,
                ): SendMessageResponse = SendMessageResponse()

                override fun openWebSocket(
                    config: ConnectionConfig,
                    onOpen: () -> Unit,
                    onEvent: (WsServerEvent) -> Unit,
                    onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
                ): WebSocket {
                    sockets += onEvent
                    return NoOpWebSocket()
                }
            }
        val repoWithTabs =
            AgentsTermRepository(
                api = apiWithSocket,
                settings = InMemorySettings(cfg),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
            )
        repoWithTabs.connect(cfg)
        sockets.single().invoke(WsServerEvent.Snapshot(tabs = listOf(shellTab, agentTab)))

        repoWithTabs.sendMessage("t-shell", "export MY_DB_PASS=super-sensitive-shell-input")
        repoWithTabs.sendMessage("t-unknown", "never-log-unknown-tab-input")
        repoWithTabs.sendMessage("t-claude", "Check sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789")

        val sendEvents = recorder.snapshot().filter { it.event == "send_message" }
        assertEquals(3, sendEvents.size)
        assertNull(
            "Command-mode shell input must not be logged in debug payload",
            sendEvents[0].payload,
        )
        assertNull(
            "Unknown tab input must fail closed without logging payload",
            sendEvents[1].payload,
        )
        val agentPayload = sendEvents[2].payload
        assertNotNull(agentPayload)
        assertFalse(agentPayload!!.contains("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"))
        assertTrue(agentPayload.contains("[REDACTED_API_KEY]"))

        repo.disconnect()
        repoWithTabs.disconnect()
    }

    @Test
    fun dumpShowsScreenshotToastOnlyWhenForegroundScreenshotIsCaptured() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo =
            AgentsTermRepository(
                api = RecordingApi(),
                settings = InMemorySettings(),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var currentActivity: ComponentActivity? = activity
        var settings = DebugSharingSettings(enabled = true, includeScreenshot = true)
        var nextShot: String? = "iVBORw0KGgo="
        var toastCount = 0
        var lastUploadedShot: String? = null

        val sources =
            ViewModelAppStateSources(
                platform = AndroidDebugPlatform(app),
                repo = repo,
                readDebugSettings = { settings },
                readUiState = { emptyMap() },
                uploadDump = { _, shot ->
                    lastUploadedShot = shot
                    Result.success(
                        DebugDumpUploadResponse(
                            ok = true,
                            dumpId = "d1",
                            remoteDir = "/tmp/d1",
                            files = emptyList(),
                        ),
                    )
                },
                currentActivity = { currentActivity },
                captureScreenshot = { nextShot },
                showScreenshotToast = { toastCount++ },
            )

        // 1. Dump with foreground screenshot enabled -> captures and shows toast.
        val withShot = sources.uploadDump(note = "check", includeScreenshot = true)
        assertEquals(true, withShot["includedScreenshot"])
        assertEquals("iVBORw0KGgo=", lastUploadedShot)
        assertEquals(1, toastCount)

        // 2. Dump requesting no screenshot -> no toast.
        val withoutShot = sources.uploadDump(note = "no shot", includeScreenshot = false)
        assertEquals(false, withoutShot["includedScreenshot"])
        assertNull(lastUploadedShot)
        assertEquals(1, toastCount)

        // 3. Screenshot sharing disabled in settings -> no toast.
        settings = settings.copy(includeScreenshot = false)
        val disabledShot = sources.uploadDump(note = "disabled", includeScreenshot = true)
        assertEquals(false, disabledShot["includedScreenshot"])
        assertEquals(1, toastCount)

        // 4. Screenshot capture returns null (e.g. FLAG_SECURE screen) -> no toast.
        settings = settings.copy(includeScreenshot = true)
        nextShot = null
        val blockedShot = sources.uploadDump(note = "blocked", includeScreenshot = true)
        assertEquals(false, blockedShot["includedScreenshot"])
        assertEquals(1, toastCount)

        // 5. App in background -> no toast.
        nextShot = "iVBORw0KGgo="
        currentActivity = null
        val bgShot = sources.uploadDump(note = "bg", includeScreenshot = true)
        assertEquals(false, bgShot["includedScreenshot"])
        assertEquals(1, toastCount)

        // 6. Standalone screenshot command also shares the same toast notification.
        currentActivity = activity
        assertEquals("iVBORw0KGgo=", sources.screenshotPngBase64())
        assertEquals(2, toastCount)
    }

    @Test
    fun windowSecureFlagTrackerRefCountsAndBlocksCaptureFallback() = runTest {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val window = activity.window
        val flag = WindowManager.LayoutParams.FLAG_SECURE

        assertFalse((window.attributes.flags and flag) != 0)
        assertFalse(hasSecureWindow(activity))

        // Nested acquire/release keeps FLAG_SECURE until final release.
        WindowSecureFlagTracker.acquire(window)
        WindowSecureFlagTracker.acquire(window)
        assertTrue((window.attributes.flags and flag) != 0)
        assertTrue(hasSecureWindow(activity))

        // Software draw fallback must not bypass FLAG_SECURE.
        assertNull(captureWindowScreenshotBase64(activity))

        WindowSecureFlagTracker.release(window)
        assertTrue(
            "Nested holder must keep FLAG_SECURE active",
            (window.attributes.flags and flag) != 0,
        )

        WindowSecureFlagTracker.release(window)
        assertFalse(
            "Leaving credential screen must clear FLAG_SECURE",
            (window.attributes.flags and flag) != 0,
        )
        assertFalse(hasSecureWindow(activity))
    }
}
