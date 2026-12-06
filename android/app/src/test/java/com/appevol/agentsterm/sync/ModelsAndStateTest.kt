package com.appevol.agentsterm.sync

import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.buildDaemonBootstrapCommand
import com.appevol.agentsterm.connect.extractPairingUriFromOutput
import com.appevol.agentsterm.connect.parseSshSetupInput
import com.appevol.agentsterm.connect.parseSshSetupUri
import com.appevol.agentsterm.data.AgentSessionRef
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DEFAULT_AGENT_SYSTEM_PROMPT
import com.appevol.agentsterm.data.DEFAULT_FULL_ACCESS_AGENT_SYSTEM_PROMPT
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.ModelSlashCommand
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabActivity
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WORK_DONE_TOKEN
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEnvelope
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.formatToolCallSummary
import com.appevol.agentsterm.data.formatToolRunSummary
import com.appevol.agentsterm.data.isTabTaskFinished
import com.appevol.agentsterm.data.isTaskFinishedText
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.data.parseModelSlashCommand
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.data.resolveDefaultSystemPrompt
import com.appevol.agentsterm.data.resolveModelIdFromQuery
import com.appevol.agentsterm.data.resolvePreferredNewTabCwd
import com.appevol.agentsterm.data.resolveTabLatestDetail
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.data.stripWorkDoneToken
import com.appevol.agentsterm.data.summarizeCommandForDisplay
import com.appevol.agentsterm.data.summarizeTaskPromptForDisplay
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.buildSanitizedWorkspaceJson
import com.appevol.agentsterm.debug.isDifferentVmHost
import com.appevol.agentsterm.debug.sanitizeDebugText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsAndStateTest {

    @Test
    fun parsePairingUriExtractsHostPortAndToken() {
        val cfg =
            ConnectionConfig.parsePairingUri(
                "agentsterm://connect?host=100.71.219.26&port=7501&token=abc_123",
            )
        assertNotNull(cfg)
        assertEquals("100.71.219.26", cfg!!.host)
        assertEquals(7501, cfg.port)
        assertEquals("abc_123", cfg.token)
        assertEquals("http://100.71.219.26:7501", cfg.httpBaseUrl())
        assertEquals("ws://100.71.219.26:7501/ws", cfg.wsUrl())
        assertFalse(cfg.wsUrl().contains("abc_123"))
    }

    @Test
    fun parsePairingUriRejectsInvalidStrings() {
        assertNull(ConnectionConfig.parsePairingUri("https://example.com"))
        assertNull(ConnectionConfig.parsePairingUri("agentsterm://connect?port=7501"))
        // The legacy herdr:// scheme is no longer accepted.
        assertNull(ConnectionConfig.parsePairingUri("herdr://connect?host=100.1.2.3&port=7501"))
    }

    @Test
    fun parsePairingUriRejectsHostsThatSmuggleUrlParts() {
        listOf(
                "evil.example:9999",
                "evil.example%2Fpath",
                "evil.example%3Fq%3D1",
                "evil.example%23frag",
                "user%40evil.example",
                "evil%20example",
                "",
            )
            .forEach { host ->
                assertNull(
                    "host=$host must be rejected",
                    ConnectionConfig.parsePairingUri("agentsterm://connect?host=$host&port=7501"),
                )
            }
    }

    @Test
    fun parsePairingUriRejectsMalformedPercentEncodingWithoutThrowing() {
        assertNull(ConnectionConfig.parsePairingUri("agentsterm://connect?host=%zz&port=7501"))
        assertNull(
            ConnectionConfig.parsePairingUri("agentsterm://connect?host=vm.local&token=%E0%A4%A"),
        )
    }

    @Test
    fun parsePairingUriAcceptsHostNamesAndStripsScheme() {
        val cfg =
            ConnectionConfig.parsePairingUri(
                "agentsterm://connect?host=http%3A%2F%2Fmy-vm.ts.net%2F&port=7502",
            )
        assertNotNull(cfg)
        assertEquals("my-vm.ts.net", cfg!!.host)
        assertEquals(7502, cfg.port)
    }

    @Test
    fun debugSharingGrantsAreRevokedForADifferentVm() {
        val granted =
            DebugSharingSettings(
                enabled = true,
                includeScreenshot = true,
                includeLogcat = false,
                autoUploadOnError = true,
                remoteInspectionEnabled = true,
                remoteControlEnabled = true,
                remoteRecordingEnabled = true,
            )
        val revoked = granted.revokedForNewVm()
        assertFalse(revoked.remoteInspectionActive)
        assertFalse(revoked.remoteControlActive)
        assertFalse(revoked.remoteRecordingActive)
        assertFalse(revoked.autoUploadOnError)
        // Local-only preferences are kept.
        assertTrue(revoked.enabled)
        assertFalse(revoked.includeLogcat)

        assertFalse(isDifferentVmHost("100.1.2.3", " 100.1.2.3 "))
        assertFalse(isDifferentVmHost("My-VM.ts.net", "http://my-vm.ts.net/"))
        assertTrue(isDifferentVmHost("100.1.2.3", "100.1.2.4"))
        assertTrue(isDifferentVmHost("", "100.1.2.3"))
    }

    @Test
    fun reduceWorkspaceEventStreamsDeltasAndToolUpdates() {
        val tab =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · app",
                agent = "agy",
                cwd = "/home/ned/app",
                status = "working",
            )
        var state =
            reduceWorkspaceEvent(
                WorkspaceState(),
                WsServerEnvelope(type = "snapshot", tabs = listOf(tab), activeTabId = "tab_1"),
            )
        assertEquals("tab_1", state.selectedTabId)

        val msg =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = "assistant",
                text = "",
                status = "streaming",
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(type = "message_created", tabId = "tab_1", message = msg),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Hello ",
                    thinkingDelta = "Step 1",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Android!",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "tool_update",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem(
                            id = "t1",
                            name = "Bash",
                            inputSummary = "npm test",
                            status = "running",
                        ),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "tool_update",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem(
                            id = "t1",
                            name = "Bash",
                            inputSummary = "npm test",
                            output = "pass",
                            status = "done",
                        ),
                ),
            )

        val finalMsg = state.activeMessages.single()
        assertEquals("Hello Android!", finalMsg.text)
        assertEquals("Step 1", finalMsg.thinking)
        assertEquals(1, finalMsg.toolCalls.size)
        assertEquals("done", finalMsg.toolCalls[0].status)
        assertEquals("pass", finalMsg.toolCalls[0].output)
    }

    @Test
    fun deserializesServerSnapshotJsonEnvelope() {
        val raw =
            """
            {
              "type": "snapshot",
              "server": {
                "version": "0.1.0",
                "hostname": "example-vm",
                "tailscaleIp": "100.71.219.26",
                "defaultCwd": "/home/ned",
                "agents": [{"type": "agy", "name": "Antigravity", "available": true}]
              },
              "tabs": [],
              "activeTabId": null
            }
            """
                .trimIndent()
        val env = decodeAgentsTermJson<WsServerEnvelope>(raw)
        assertEquals("snapshot", env.type)
        assertEquals("example-vm", env.server?.hostname)
        assertEquals(1, env.server?.agents?.size)
    }

    @Test
    fun extractPairingUriHandlesAnsiAndMarkdownOutput() {
        val esc = '\u001B'
        val rawOutput =
            """
            >>> Invoking Antigravity (agy --dangerously-skip-permissions) on dev-vm...
            Setup complete! Connect using:
            $esc[32m`agentsterm://connect?host=100.88.12.4&port=7501&token=tok_xyz99`.$esc[0m
        """
                .trimIndent()

        val extracted = extractPairingUriFromOutput(rawOutput)
        assertNotNull(extracted)
        val (uri, cfg) = extracted!!
        assertEquals("agentsterm://connect?host=100.88.12.4&port=7501&token=tok_xyz99", uri)
        assertEquals("100.88.12.4", cfg.host)
        assertEquals(7501, cfg.port)
        assertEquals("tok_xyz99", cfg.token)
    }

    @Test
    fun bootstrapRejectsUnsafeReleaseUrlAndTreatsNonZeroExitAsFailure() {
        for (bad in
            listOf(
                "https://a; rm -rf ~",
                "\$(whoami)",
                "a b",
                "x'y",
                "",
                "http://127.0.0.1:18080/releases/v0.3.1",
                "http://example.com/releases",
                "file:///tmp/releases",
                "https://user@evil.example/releases",
            )) {
            assertTrue(
                "Expected URL '$bad' to be rejected by default",
                runCatching { buildDaemonBootstrapCommand(releaseBaseUrl = bad) }.isFailure,
            )
        }
        // Non-loopback HTTP and userinfo tricks remain rejected even with test opt-in.
        for (badLoopback in
            listOf(
                "http://example.com/releases",
                "http://127.0.0.1:80@evil.example/releases",
                "http://127.0.0.1.evil.example/releases",
                "file:///tmp/releases",
            )) {
            assertTrue(
                "Expected URL '$badLoopback' to be rejected even with test opt-in",
                runCatching {
                    buildDaemonBootstrapCommand(
                        releaseBaseUrl = badLoopback,
                        allowInsecureHttpForTests = true,
                    )
                }
                    .isFailure,
            )
        }
        // Loopback HTTP is allowed only when allowInsecureHttpForTests = true.
        buildDaemonBootstrapCommand(
            releaseBaseUrl = "http://127.0.0.1:18080/releases/v0.3.1",
            allowInsecureHttpForTests = true,
        )
        buildDaemonBootstrapCommand(
            releaseBaseUrl = "http://[::1]:18080/releases/v0.3.1",
            allowInsecureHttpForTests = true,
        )
        // Invalid expected build hash is rejected.
        assertTrue(
            runCatching {
                buildDaemonBootstrapCommand(
                    releaseBaseUrl = "https://example.invalid/releases",
                    expectedBuildHash = "not-a-hash",
                )
            }
                .isFailure,
        )

        assertFalse(com.appevol.agentsterm.connect.bootstrapExitIsFailure(0))
        assertFalse(
            com.appevol.agentsterm.connect.bootstrapExitIsFailure(-1),
        ) // dropped connection: handled separately
        assertTrue(com.appevol.agentsterm.connect.bootstrapExitIsFailure(3))
        assertTrue(com.appevol.agentsterm.connect.bootstrapExitIsFailure(4))
        assertTrue(com.appevol.agentsterm.connect.bootstrapExitIsFailure(127))
    }

    @Test
    fun sshBootstrapConfigValidatesHostAndUsername() {
        assertTrue(
            SshBootstrapConfig(host = "100.71.219.26", username = "ned").isValid,
        )
        assertTrue(
            SshBootstrapConfig(host = "dev-vm.tail1234.ts.net", username = "ubuntu").isValid,
        )
        assertFalse(
            SshBootstrapConfig(host = "100.71.219.26; rm -rf /", username = "ned").isValid,
        )
        assertFalse(
            SshBootstrapConfig(host = "100.71.219.26", username = "ned && id").isValid,
        )
    }

    @Test
    fun debugRecorderRedactsSecretsEnforcesRingLimitAndSerializesNdjson() {
        val rawSecret =
            "Authorization: Bearer super_secret_tok_99 and ws://100.1.2.3:7501/ws?token=abc_secret_2 and Token: -PpQT9y2xIYJ0u9U"
        val cleaned = sanitizeDebugText(rawSecret)
        assertFalse(cleaned.contains("super_secret_tok_99"))
        assertFalse(cleaned.contains("abc_secret_2"))
        assertFalse(cleaned.contains("-PpQT9y2xIYJ0u9U"))
        assertTrue(cleaned.contains("Bearer [REDACTED]"))
        assertTrue(cleaned.contains("token=[REDACTED]"))
        assertTrue(cleaned.contains("Token: [REDACTED]"))

        val recorder = DebugRecorder(maxEvents = 3)
        for (i in 1..5) {
            recorder.record(
                category = "ws",
                event = "evt_$i",
                detail = "detail $i token=secret_$i",
            )
        }
        assertEquals(3, recorder.count)
        val events = recorder.snapshot()
        assertEquals(listOf("evt_3", "evt_4", "evt_5"), events.map { it.event })
        assertFalse(events.any { it.detail.contains("secret_") })

        val ndjsonLines = recorder.toNdjson().trim().lines()
        assertEquals(3, ndjsonLines.size)
        assertTrue(ndjsonLines.first().contains("evt_3"))
    }

    @Test
    fun everyTabIsWorkingWaitingOrFinishedAndTheBadgeCountsUnopenedResults() {
        fun tab(id: String, status: String = "idle", unread: Boolean = false) =
            TabRecord(
                id = id,
                title = id,
                agent = "claude",
                cwd = "/home/ned/app",
                status = status,
                unread = unread,
            )

        val state =
            WorkspaceState(
                tabs =
                    listOf(
                        tab("t1", unread = true),
                        tab("t2", unread = true),
                        tab("t3", status = "blocked"),
                        tab("t4", status = "error", unread = true),
                        tab("t5", status = "working"),
                        tab("t6", status = "done", unread = true),
                    ),
                selectedTabId = "t1",
            )
        assertEquals(
            listOf(
                TabActivity.WAITING,
                TabActivity.WAITING,
                TabActivity.WAITING,
                TabActivity.WAITING,
                TabActivity.WORKING,
                TabActivity.FINISHED,
            ),
            state.tabs.map { state.activityOf(it) },
        )
        // The badge is the unread tabs other than the one on screen, whatever state they are in.
        assertEquals(
            listOf("t2", "t4", "t6"),
            state.tabs.filter { state.isTabUnread(it) }.map { it.id },
        )
        assertEquals(3, state.attentionCount)
        assertEquals(4, state.copy(selectedTabId = "t5").attentionCount)
        // With no explicit selection the first tab is the one shown.
        assertEquals(3, state.copy(selectedTabId = null).attentionCount)
        assertEquals(
            0,
            WorkspaceState(tabs = listOf(tab("t1", unread = true)), selectedTabId = "t1")
                .attentionCount,
        )
    }

    @Test
    fun debugDumpUploadSerializationAndWorkspaceRedaction() {
        val state =
            WorkspaceState(
                config =
                    ConnectionConfig(
                        host = "100.71.219.26",
                        port = 7501,
                        token = "my_private_bearer_token",
                    ),
                serverInfo =
                    ServerInfo(
                        version = "0.4.0",
                        protocolVersion = 1,
                        hostname = "dev-vm",
                    ),
                tabs =
                    listOf(
                        TabRecord(
                            id = "t1",
                            title = "Agy",
                            agent = "agy",
                            cwd = "/home/ned/app",
                            status = "working",
                        ),
                    ),
                selectedTabId = "t1",
            )
        val stateJson = buildSanitizedWorkspaceJson(state)
        assertFalse(stateJson.contains("my_private_bearer_token"))
        assertTrue(stateJson.contains("100.71.219.26"))
        assertTrue(stateJson.contains(""""serverProtocolVersion":1"""))

        val req =
            DebugDumpUploadRequest(
                dumpId = "abcd1234",
                createdAt = 1700000000000L,
                note = "agy agent mode glitched",
                appVersion = "1.0",
                deviceInfo = "Pixel 8",
                connectionSummary = "100.71.219.26:7501 (CONNECTED)",
                workspaceStateJson = stateJson,
                eventsNdjson = "",
            )
        val encoded = com.appevol.agentsterm.data.encodeAgentsTermJson(req)
        val decoded = decodeAgentsTermJson<DebugDumpUploadRequest>(encoded)
        assertEquals("abcd1234", decoded.dumpId)
        assertEquals("agy agent mode glitched", decoded.note)

        val resp =
            decodeAgentsTermJson<DebugDumpUploadResponse>(
                """{"ok":true,"dumpId":"abcd1234","remoteDir":"/home/ned/.agents-term/debug-dumps/latest",""" +
                    """"latestSymlink":"/home/ned/.agents-term/debug-dumps/latest","files":["summary.md","events.ndjson"]}""",
            )
        assertTrue(resp.ok)
        assertEquals("abcd1234", resp.dumpId)
        assertEquals(2, resp.files.size)
    }

    @Test
    fun sshSetupUriRoundTripAndDoesNotCollideWithPairingUri() {
        val profile =
            SshProfile(
                host = "100.71.219.26",
                sshPort = 2222,
                username = "ned",
                authMethod = SshAuthMethod.PRIVATE_KEY,
                daemonPort = 7502,
            )
        val uri = profile.toSetupUri()
        assertNotNull(uri)
        assertTrue(uri!!.startsWith("agentsterm://ssh?"))
        assertNull(ConnectionConfig.parsePairingUri(uri))

        val parsed = parseSshSetupUri(uri)
        assertNotNull(parsed)
        assertEquals("100.71.219.26", parsed!!.host)
        assertEquals("ned", parsed.username)
        assertEquals(2222, parsed.sshPort)
        assertEquals(7502, parsed.daemonPort)
        assertEquals(SshAuthMethod.PRIVATE_KEY, parsed.authMethod)

        val aliasUri =
            parseSshSetupUri(
                "agentsterm://ssh?host=example-vm&username=ubuntu&port=2200&daemonPort=7505&authMethod=password",
            )
        assertNotNull(aliasUri)
        assertEquals("example-vm", aliasUri!!.host)
        assertEquals("ubuntu", aliasUri.username)
        assertEquals(2200, aliasUri.sshPort)
        assertEquals(7505, aliasUri.daemonPort)
        assertEquals(SshAuthMethod.PASSWORD, aliasUri.authMethod)

        // Reject shell-injection payloads and non-SSH schemes
        assertNull(parseSshSetupUri("agentsterm://ssh?host=100.1.2.3;rm&user=ned"))
        assertNull(parseSshSetupUri("agentsterm://ssh?host=100.1.2.3&user=ned%20%26%26%20id"))
        assertNull(parseSshSetupUri("agentsterm://connect?host=100.1.2.3&port=7501&token=abc"))
        assertNull(parseSshSetupUri("herdr://ssh?host=100.1.2.3&user=ned"))
    }

    @Test
    fun parseSshSetupInputHandlesCliCommandsSshUriAndUserAtHost() {
        val cliSimple = parseSshSetupInput("ssh ned@100.71.219.26")
        assertNotNull(cliSimple)
        assertEquals("100.71.219.26", cliSimple!!.host)
        assertEquals("ned", cliSimple.username)
        assertNull(cliSimple.sshPort)

        val cliWithFlags =
            parseSshSetupInput("ssh -p 2222 -i ~/.ssh/id_ed25519 ned@example-vm.tail1234.ts.net")
        assertNotNull(cliWithFlags)
        assertEquals("example-vm.tail1234.ts.net", cliWithFlags!!.host)
        assertEquals("ned", cliWithFlags.username)
        assertEquals(2222, cliWithFlags.sshPort)

        val cliCompactFlags = parseSshSetupInput("ssh -p2200 -l ubuntu 100.71.219.26")
        assertNotNull(cliCompactFlags)
        assertEquals("100.71.219.26", cliCompactFlags!!.host)
        assertEquals("ubuntu", cliCompactFlags.username)
        assertEquals(2200, cliCompactFlags.sshPort)

        val sshScheme = parseSshSetupInput("ssh://ned@100.71.219.26:2222")
        assertNotNull(sshScheme)
        assertEquals("100.71.219.26", sshScheme!!.host)
        assertEquals("ned", sshScheme.username)
        assertEquals(2222, sshScheme.sshPort)

        val shorthand = parseSshSetupInput("ned@100.71.219.26:2201")
        assertNotNull(shorthand)
        assertEquals("100.71.219.26", shorthand!!.host)
        assertEquals("ned", shorthand.username)
        assertEquals(2201, shorthand.sshPort)

        // Plain hostname/IP without user@ or ssh prefix should not trigger false autofill
        assertNull(parseSshSetupInput("100.71.219.26"))
        assertNull(parseSshSetupInput("example-vm"))
    }

    @Test
    fun modelSlashCommandsCatalogResolutionAndUpdateSerializationWork() {
        // Slash command parsing
        assertEquals(ModelSlashCommand.OpenPicker, parseModelSlashCommand("/model"))
        assertEquals(ModelSlashCommand.OpenPicker, parseModelSlashCommand("  /MODEL  "))
        assertEquals(ModelSlashCommand.ResetToDefault, parseModelSlashCommand("/model default"))
        assertEquals(ModelSlashCommand.ResetToDefault, parseModelSlashCommand("/model reset"))
        assertEquals(ModelSlashCommand.ResetToDefault, parseModelSlashCommand("/model auto"))
        assertEquals(
            ModelSlashCommand.SetModel("gemini-4-neon-high"),
            parseModelSlashCommand("/model gemini-4-neon-high"),
        )
        assertNull(parseModelSlashCommand("/models"))
        assertNull(parseModelSlashCommand("Explain /model usage"))

        // Server catalog + backward-compatible snapshot deserialization
        val raw =
            """
            {
              "type": "snapshot",
              "server": {
                "version": "0.1.0",
                "hostname": "example-vm",
                "agents": [
                  {
                    "type": "claude",
                    "name": "Claude Code",
                    "available": true,
                    "defaultModel": "claude-sonnet-5-5",
                    "models": [
                      {"id": "claude-opus-5-5", "name": "Opus 5.5", "description": "Complex work"},
                      {"id": "claude-sonnet-5-5", "name": "Sonnet 5.5", "isDefault": true}
                    ]
                  },
                  {
                    "type": "codex",
                    "name": "Codex",
                    "available": true
                  }
                ]
              },
              "tabs": []
            }
            """
                .trimIndent()
        val env = decodeAgentsTermJson<WsServerEnvelope>(raw)
        val agents = env.server!!.agents

        val (claudeModels, claudeDefault) = resolveAgentModelCatalog("claude", agents)
        assertEquals("claude-sonnet-5-5", claudeDefault)
        assertEquals(2, claudeModels.size)
        assertEquals("claude-opus-5-5", resolveModelIdFromQuery("Opus 5.5", claudeModels))
        assertEquals("claude-opus-5-5", resolveModelIdFromQuery("CLAUDE-OPUS-5-5", claudeModels))
        assertEquals("custom-slug", resolveModelIdFromQuery("custom-slug", claudeModels))

        assertEquals(
            "Opus 5.5",
            formatModelChipLabel("claude-opus-5-5", claudeModels, claudeDefault),
        )
        assertEquals(
            "Default · Sonnet 5.5",
            formatModelChipLabel(null, claudeModels, claudeDefault),
        )
        assertEquals(
            "custom-slug",
            formatModelChipLabel("custom-slug", claudeModels, claudeDefault),
        )

        // Older daemon without models falls back to built-in suggestions; shell stays empty
        val (codexModels, _) = resolveAgentModelCatalog("codex", agents)
        assertTrue(codexModels.isNotEmpty())
        val (shellModels, shellDefault) = resolveAgentModelCatalog("shell", agents)
        assertTrue(shellModels.isEmpty())
        assertNull(shellDefault)

        // UpdateTabRequest clearing model sends explicit empty string while title-only omits model
        val clearJson = encodeAgentsTermJson(UpdateTabRequest(model = ""))
        assertTrue(clearJson.contains("\"model\":\"\""))
        val renameJson = encodeAgentsTermJson(UpdateTabRequest(title = "Renamed"))
        assertFalse(renameJson.contains("\"model\""))
    }

    @Test
    fun preferredNewTabCwdPrioritizesLastFolderThenActiveTabThenHome() {
        assertEquals(
            "/home/ned/projects/app",
            resolvePreferredNewTabCwd(
                lastCwd = "/home/ned/projects/app",
                activeTabCwd = "/home/ned",
                homeCwd = "/home/ned",
            ),
        )
        assertEquals(
            "/home/ned/projects/active",
            resolvePreferredNewTabCwd(
                lastCwd = "   ",
                activeTabCwd = "/home/ned/projects/active",
                homeCwd = "/home/ned",
            ),
        )
        assertEquals(
            "/home/ned",
            resolvePreferredNewTabCwd(
                lastCwd = null,
                activeTabCwd = null,
                homeCwd = "/home/ned",
            ),
        )
        assertEquals(
            "/home",
            resolvePreferredNewTabCwd(lastCwd = null, activeTabCwd = null, homeCwd = null),
        )

        assertEquals("/", normalizeFsPath("/"))
        assertEquals("/", normalizeFsPath("///"))
        assertEquals("/home/ned/projects", normalizeFsPath(" /home/ned/projects/ "))

        val legacyFs =
            decodeAgentsTermJson<FsListResponse>(
                """{"path":"/home/ned","parent":"/home","directories":[]}""",
            )
        assertNull(legacyFs.exists)
        val explicitFs =
            decodeAgentsTermJson<FsListResponse>(
                """{"path":"/home/ned/gone","parent":"/home/ned","directories":[],"exists":false}""",
            )
        assertEquals(false, explicitFs.exists)
    }

    @Test
    fun toolCallSummariesPreferDescriptionAndStripLeadingCd() {
        assertEquals(
            "Run unit tests",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t1",
                    name = "Bash",
                    inputSummary = "cd ~/projects/agents-term-app-state && ./gradlew test",
                    inputJson =
                        """{"command":"cd ~/projects/agents-term-app-state && ./gradlew test","description":"Run unit tests"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "Check git status",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t2",
                    name = "run_command",
                    inputSummary = "cd ~/projects/app && git status",
                    inputJson =
                        """{"CommandLine":"cd ~/projects/app && git status","toolSummary":"Check git status"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "git diff --stat",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t3",
                    name = "Bash",
                    inputSummary = "cd ~/projects/agents-term-app-state && git diff --stat",
                    inputJson =
                        """{"command":"cd ~/projects/agents-term-app-state && git diff --stat"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "pytest -q",
            summarizeCommandForDisplay("""cd "/tmp/my app" && cd sub && pytest -q"""),
        )
        assertEquals("git log -n 5", summarizeCommandForDisplay("cd ~/projects/app\ngit log -n 5"))
        assertEquals("cd ~/projects/app", summarizeCommandForDisplay("cd ~/projects/app"))
        assertEquals(
            "ls -la",
            summarizeCommandForDisplay("/bin/bash -lc 'cd /work/repo && ls -la'"),
        )
    }

    @Test
    fun formatToolCallSummarySkipsLargeNonSummaryPayloads() {
        val hugeContent = "x".repeat(200_000)

        assertEquals(
            "Write big file",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_huge_desc",
                    name = "Write",
                    inputSummary = "",
                    inputJson =
                        """{"Content":"$hugeContent","nested":{"a":[1,2,3]},"description":"Write big file"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "/src/Main.kt",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_huge_detail",
                    name = "Write",
                    inputSummary = "",
                    inputJson =
                        """{"Content":"$hugeContent","url":"https://example.com","file_path":"/src/Main.kt"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "Fast short-circuit",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_short_circuit",
                    name = "Write",
                    inputSummary = "fallback",
                    inputJson = """{"description":"Fast short-circuit","Content":"truncated""",
                    status = "running",
                ),
            ),
        )
        assertEquals(
            "fallback summary",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_malformed",
                    name = "Write",
                    inputSummary = "fallback summary",
                    inputJson = """{"Content":"truncated""",
                    status = "running",
                ),
            ),
        )
    }

    @Test
    fun formatToolCallSummaryRespectsKeyPriorityAndTypeGuards() {
        assertEquals(
            "Highest rank description",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_prio_desc",
                    name = "Bash",
                    inputSummary = "fallback",
                    inputJson =
                        """{"title":"T","summary":"S","toolSummary":"TS","description":"Highest rank description"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "Tool summary wins over title",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_prio_blank",
                    name = "Bash",
                    inputSummary = "fallback",
                    inputJson =
                        """{"description":"   ","title":"Title","toolSummary":"Tool summary wins over title"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "git status",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_non_string",
                    name = "Bash",
                    inputSummary = "",
                    inputJson =
                        """{"description":42,"command":["ls"],"CommandLine":"cd /repo && git status"}""",
                    status = "done",
                ),
            ),
        )
        assertEquals(
            "existing summary",
            formatToolCallSummary(
                ToolCallItem(
                    id = "t_keep_summary",
                    name = "Read",
                    inputSummary = "existing summary",
                    inputJson = """{"file_path":"/ignored/when/summary/present.kt"}""",
                    status = "done",
                ),
            ),
        )
    }

    @Test
    fun toolRunSummaryAndDisplayBlocksGroupAndInterleaveCalls() {
        val t1 = ToolCallItem("t1", "Bash", "git status", status = "done", durationMs = 100L)
        val t2 = ToolCallItem("t2", "Bash", "git diff", status = "done", durationMs = 150L)
        val t3 = ToolCallItem("t3", "Bash", "pytest", status = "running")
        val t4 = ToolCallItem("t4", "Bash", "lint", status = "error")
        val t5 = ToolCallItem("t5", "Write", "/etc/hosts", status = "denied")

        assertEquals("3 tool calls · 2 done · 1 running", formatToolRunSummary(listOf(t1, t2, t3)))
        assertEquals("2 tool calls · 2 done", formatToolRunSummary(listOf(t1, t2)))
        assertEquals(
            "4 tool calls · 1 done · 1 running · 1 failed · 1 blocked",
            formatToolRunSummary(listOf(t1, t3, t4, t5)),
        )

        val interleaved =
            ChatMessage(
                id = "m1",
                tabId = "tab_1",
                role = "assistant",
                text = "Step 1\n\nStep 2\n\nDone.",
                toolCalls = listOf(t1, t2, t3),
                segments =
                    listOf(
                        MessageSegment(type = "text", text = "Step 1"),
                        MessageSegment(type = "tool", toolCallId = "t1"),
                        MessageSegment(
                            type = "text",
                            text = "   ",
                        ), // blank text must not split run
                        MessageSegment(type = "tool", toolCallId = "t2"),
                        MessageSegment(type = "text", text = "Step 2"),
                        MessageSegment(type = "tool", toolCallId = "t3"),
                        MessageSegment(type = "text", text = "Done."),
                    ),
            )
        val blocks = buildAssistantDisplayBlocks(interleaved)
        assertEquals(
            listOf(
                AssistantDisplayBlock.TextBlock("Step 1"),
                AssistantDisplayBlock.ToolRunBlock(listOf(t1, t2)),
                AssistantDisplayBlock.TextBlock("Step 2"),
                AssistantDisplayBlock.ToolRunBlock(listOf(t3)),
                AssistantDisplayBlock.TextBlock("Done."),
            ),
            blocks,
        )

        // Legacy message without segments falls back to tool run then text
        val legacy =
            ChatMessage(
                id = "m_old",
                tabId = "tab_1",
                role = "assistant",
                text = "Final answer",
                toolCalls = listOf(t1, t2),
                segments = emptyList(),
            )
        assertEquals(
            listOf(
                AssistantDisplayBlock.ToolRunBlock(listOf(t1, t2)),
                AssistantDisplayBlock.TextBlock("Final answer"),
            ),
            buildAssistantDisplayBlocks(legacy),
        )
    }

    @Test
    fun assistantDisplayBlocksHideLeadingTaskSummaryTag() {
        val leaked =
            "<tab_task_summary>Retry the publish step.</tab_task_summary>\nI'll check GitHub access."
        val tool = ToolCallItem(id = "t1", name = "Bash", status = "done")
        val segmented =
            ChatMessage(
                id = "a1",
                tabId = "tab_1",
                role = "assistant",
                text = "$leaked\n\nPR is open.",
                toolCalls = listOf(tool),
                segments =
                    listOf(
                        MessageSegment(type = "text", text = leaked),
                        MessageSegment(type = "tool", toolCallId = "t1"),
                        MessageSegment(type = "text", text = "PR is open."),
                    ),
            )
        assertEquals(
            listOf(
                AssistantDisplayBlock.TextBlock("I'll check GitHub access."),
                AssistantDisplayBlock.ToolRunBlock(listOf(tool)),
                AssistantDisplayBlock.TextBlock("PR is open."),
            ),
            buildAssistantDisplayBlocks(segmented),
        )

        val legacy = ChatMessage(id = "a2", tabId = "tab_1", role = "assistant", text = leaked)
        assertEquals(
            listOf(AssistantDisplayBlock.TextBlock("I'll check GitHub access.")),
            buildAssistantDisplayBlocks(legacy),
        )

        // A tag quoted later in the text is part of the reply and stays.
        val quoted = "The `<tab_task_summary>x</tab_task_summary>` tag leaked."
        assertEquals(
            listOf(AssistantDisplayBlock.TextBlock(quoted)),
            buildAssistantDisplayBlocks(legacy.copy(text = quoted)),
        )
    }

    @Test
    fun reduceWorkspaceEventBuildsSegmentsLiveAndPreservesAcrossLegacyUpdate() {
        val tab = TabRecord("tab_1", "Claude · app", "claude", "/home/ned/app", status = "working")
        var state =
            reduceWorkspaceEvent(
                WorkspaceState(),
                WsServerEnvelope(type = "snapshot", tabs = listOf(tab), activeTabId = "tab_1"),
            )
        val msg =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = "assistant",
                text = "",
                status = "streaming",
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(type = "message_created", tabId = "tab_1", message = msg),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Checking now.",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "tool_update",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall = ToolCallItem("t1", "Bash", "git status", status = "running"),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "tool_update",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem("t1", "Bash", "git status", output = "clean", status = "done"),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "\n\nAll done.",
                ),
            )

        val streamed = state.activeMessages.single()
        assertEquals("Checking now.\n\nAll done.", streamed.text)
        assertEquals(
            listOf(
                MessageSegment(type = "text", text = "Checking now."),
                MessageSegment(type = "tool", toolCallId = "t1"),
                MessageSegment(type = "text", text = "All done."),
            ),
            streamed.segments,
        )

        // Legacy daemon sends message_updated without segments: streamed segments should be
        // preserved
        val legacyFinal = streamed.copy(status = "complete", segments = emptyList())
        val afterLegacyUpdate =
            reduceWorkspaceEvent(
                state,
                WsServerEnvelope(type = "message_updated", tabId = "tab_1", message = legacyFinal),
            )
        assertEquals(streamed.segments, afterLegacyUpdate.activeMessages.single().segments)

        // JSON backward compatibility: decodes with and without segments
        val withoutSegments =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m1","tabId":"t1","role":"assistant","text":"Hi","toolCalls":[]}""",
            )
        assertTrue(withoutSegments.segments.isEmpty())
        val withSegments =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m2","tabId":"t1","role":"assistant","text":"Hi","toolCalls":[],"segments":[{"type":"text","text":"Hi"}]}""",
            )
        assertEquals(listOf(MessageSegment(type = "text", text = "Hi")), withSegments.segments)
    }

    @Test
    fun systemPromptDefaultsResolutionAndSerializationWork() {
        assertTrue(DEFAULT_AGENT_SYSTEM_PROMPT.isNotBlank())
        assertTrue(DEFAULT_FULL_ACCESS_AGENT_SYSTEM_PROMPT.isNotBlank())
        assertNotEquals(DEFAULT_AGENT_SYSTEM_PROMPT, DEFAULT_FULL_ACCESS_AGENT_SYSTEM_PROMPT)

        assertEquals(DEFAULT_AGENT_SYSTEM_PROMPT, resolveDefaultSystemPrompt(null, "default"))
        assertEquals(
            DEFAULT_FULL_ACCESS_AGENT_SYSTEM_PROMPT,
            resolveDefaultSystemPrompt(null, "full-access"),
        )
        assertEquals(
            DEFAULT_AGENT_SYSTEM_PROMPT,
            resolveDefaultSystemPrompt(ServerInfo(defaultSystemPrompt = "   "), "plan"),
        )
        assertEquals(
            "Daemon custom default",
            resolveDefaultSystemPrompt(
                ServerInfo(defaultSystemPrompt = "  Daemon custom default  "),
                "accept-edits",
            ),
        )
        assertEquals(
            "Daemon full access default",
            resolveDefaultSystemPrompt(
                ServerInfo(
                    defaultSystemPrompt = "Daemon custom default",
                    defaultSystemPromptFullAccess = "  Daemon full access default  ",
                ),
                "full-access",
            ),
        )
        val fallbackFullAccess =
            resolveDefaultSystemPrompt(
                ServerInfo(defaultSystemPrompt = "Daemon custom default"),
                "full-access",
            )
        assertTrue(fallbackFullAccess.startsWith("Daemon custom default"))
        assertNotEquals("Daemon custom default", fallbackFullAccess)

        val snapshotWithPrompt =
            decodeAgentsTermJson<WsServerEnvelope>(
                """
                {
                  "type": "snapshot",
                  "server": {
                    "version": "0.2.0",
                    "hostname": "vm",
                    "defaultSystemPrompt": "From daemon",
                    "defaultSystemPromptFullAccess": "From daemon full access"
                  },
                  "tabs": [
                    {
                      "id": "tab_1",
                      "title": "Agy",
                      "agent": "agy",
                      "cwd": "/home/ned",
                      "systemPrompt": "Per-tab prompt"
                    }
                  ]
                }
                """
                    .trimIndent(),
            )
        assertEquals("From daemon", snapshotWithPrompt.server?.defaultSystemPrompt)
        assertEquals(
            "From daemon full access",
            snapshotWithPrompt.server?.defaultSystemPromptFullAccess,
        )
        assertEquals("Per-tab prompt", snapshotWithPrompt.tabs?.single()?.systemPrompt)

        val createEmptyJson =
            encodeAgentsTermJson(CreateTabRequest(agent = "claude", systemPrompt = ""))
        assertTrue(createEmptyJson.contains("\"systemPrompt\":\"\""))

        val clearJson = encodeAgentsTermJson(UpdateTabRequest(systemPrompt = ""))
        assertTrue(clearJson.contains("\"systemPrompt\":\"\""))
        val titleOnlyJson = encodeAgentsTermJson(UpdateTabRequest(title = "Renamed"))
        assertFalse(titleOnlyJson.contains("\"systemPrompt\""))
    }

    @Test
    fun workDoneTokenDetectionAndStrippingIgnoreCodeBlocks() {
        assertTrue(isTaskFinishedText("All tests pass.\n\n$WORK_DONE_TOKEN"))
        assertTrue(isTaskFinishedText("Done!\n${WORK_DONE_TOKEN.uppercase()}\n"))
        assertFalse(
            isTaskFinishedText(
                "This task is finished — you can close this tab whenever you're ready.",
            ),
        )
        assertFalse(isTaskFinishedText("Do not close this tab yet."))
        assertFalse(isTaskFinishedText("I will emit `$WORK_DONE_TOKEN` once finished."))
        assertFalse(isTaskFinishedText("```text\n$WORK_DONE_TOKEN\n```"))
        assertFalse(isTaskFinishedText("~~~\n$WORK_DONE_TOKEN\n~~~\nStill working."))
        assertFalse(isTaskFinishedText("```$WORK_DONE_TOKEN```"))
        assertTrue(
            isTaskFinishedText(
                "```kotlin\nconst val T = \"$WORK_DONE_TOKEN\"\n```\n\nAll fixed!\n\n$WORK_DONE_TOKEN",
            ),
        )
        assertEquals(
            "```kotlin\nconst val T = \"$WORK_DONE_TOKEN\"\n```\n\nAll fixed!",
            stripWorkDoneToken(
                "```kotlin\nconst val T = \"$WORK_DONE_TOKEN\"\n```\n\nAll fixed!\n\n$WORK_DONE_TOKEN\n",
            ),
        )
        assertEquals(
            "Look at foo`bar above.\n\nDone!",
            stripWorkDoneToken("Look at foo`bar above.\n\nDone!\n\n$WORK_DONE_TOKEN"),
        )

        val msgWithRawToken =
            ChatMessage(
                id = "m_done",
                tabId = "t_tok",
                role = "assistant",
                text = "Shipped!\n\n$WORK_DONE_TOKEN",
                segments =
                    listOf(MessageSegment(type = "text", text = "Shipped!\n\n$WORK_DONE_TOKEN")),
                status = "complete",
            )
        assertEquals(
            listOf(AssistantDisplayBlock.TextBlock("Shipped!")),
            buildAssistantDisplayBlocks(msgWithRawToken),
        )
    }

    @Test
    fun finishedTaskDetectionAndWorkspaceStateWork() {
        val explicitDone = TabRecord("t_done", "Done Tab", "agy", "/home/ned", status = "done")
        val tokenDone =
            TabRecord(
                "t_token",
                "Token Tab",
                "claude",
                "/home/ned",
                status = "idle",
                lastMessagePreview = "All set!\n$WORK_DONE_TOKEN",
            )
        val proseOnlyTab =
            TabRecord(
                "t_prose",
                "Prose Tab",
                "claude",
                "/home/ned",
                status = "idle",
                lastMessagePreview = "All set — you can close this tab.",
            )
        val workingTab =
            TabRecord("t_work", "Working Tab", "codex", "/home/ned", status = "working")
        val shellTab =
            TabRecord(
                "t_shell",
                "Shell",
                "shell",
                "/home/ned",
                status = "done",
                lastMessagePreview = WORK_DONE_TOKEN,
            )

        assertTrue(isTabTaskFinished(explicitDone))
        assertTrue(isTabTaskFinished(tokenDone))
        assertFalse(isTabTaskFinished(tokenDone, manuallyReopened = true))
        assertFalse(isTabTaskFinished(proseOnlyTab))
        assertFalse(isTabTaskFinished(workingTab))
        assertFalse(isTabTaskFinished(shellTab))
        assertEquals("All set!", resolveTabLatestDetail(tokenDone, null))

        val ws =
            WorkspaceState(
                tabs = listOf(explicitDone, tokenDone, proseOnlyTab, workingTab, shellTab),
            )
        assertEquals(setOf("t_done", "t_token"), ws.finishedTabIds)

        val statusJson = encodeAgentsTermJson(UpdateTabRequest(status = "done"))
        assertTrue(statusJson.contains("\"status\":\"done\""))
    }

    @Test
    fun workspaceChromeStateDropsMessagesAndPreservesFinishedActivity() {
        val messageDoneTab =
            TabRecord(
                "t_msg_done",
                "Msg Done",
                "claude",
                "/home/ned",
                status = "idle",
                unread = true,
            )
        val reopenedTab = TabRecord("t_reopened", "Reopened", "agy", "/home/ned", status = "idle")
        val streamingTab =
            TabRecord("t_stream", "Streaming", "codex", "/home/ned", status = "working")

        val doneMsg =
            ChatMessage(
                id = "m_done",
                tabId = "t_msg_done",
                role = "assistant",
                text = "Finished!\n$WORK_DONE_TOKEN",
                createdAt = 1L,
            )
        val base =
            WorkspaceState(
                tabs = listOf(messageDoneTab, reopenedTab, streamingTab),
                selectedTabId = "t_stream",
                messagesByTab =
                    mapOf(
                        "t_msg_done" to listOf(doneMsg),
                        "t_reopened" to listOf(doneMsg.copy(id = "m_reopen", tabId = "t_reopened")),
                        "t_stream" to
                            listOf(
                                ChatMessage(
                                    id = "m_1",
                                    tabId = "t_stream",
                                    role = "assistant",
                                    text = "chunk 1",
                                    createdAt = 2L,
                                ),
                            ),
                    ),
                reopenedTabIds = setOf("t_reopened"),
            )

        val chromeBefore = base.toChromeState()
        assertEquals(setOf("t_msg_done"), chromeBefore.finishedTabIds)
        assertEquals(TabActivity.FINISHED, chromeBefore.activityOf(messageDoneTab))
        assertEquals(TabActivity.WAITING, chromeBefore.activityOf(reopenedTab))
        assertEquals(TabActivity.WORKING, chromeBefore.activityOf(streamingTab))
        assertEquals(1, chromeBefore.attentionCount)
        assertEquals("t_stream", chromeBefore.activeTab?.id)

        // Streaming delta on messagesByTab without changing finished status must keep chromeState
        // equal.
        val updatedStreamMessages =
            listOf(
                ChatMessage(
                    id = "m_1",
                    tabId = "t_stream",
                    role = "assistant",
                    text = "chunk 1 + chunk 2",
                    createdAt = 2L,
                ),
            )
        val afterDelta =
            base.copy(
                messagesByTab = base.messagesByTab + ("t_stream" to updatedStreamMessages),
            )
        assertEquals(chromeBefore, afterDelta.toChromeState())

        // Once a tab finishes via message token, chromeState reflects it and becomes distinct.
        val afterFinish =
            base.copy(
                reopenedTabIds = emptySet(),
            )
        val chromeAfterFinish = afterFinish.toChromeState()
        assertEquals(setOf("t_msg_done", "t_reopened"), chromeAfterFinish.finishedTabIds)
        assertTrue(chromeBefore != chromeAfterFinish)
    }

    @Test
    fun queuedMessagesSerializationAndWorkspaceReductionRemainBackwardCompatible() {
        // Legacy tab JSON without queuedMessages decodes with an empty queue
        val legacyTab =
            decodeAgentsTermJson<TabRecord>(
                """{"id":"tab_legacy","title":"Agy","agent":"agy","cwd":"/home/ned","status":"working"}""",
            )
        assertTrue(legacyTab.queuedMessages.isEmpty())

        // Queued SendMessageResponse decodes cleanly without userMessage/assistantMessage
        val queuedResp =
            decodeAgentsTermJson<SendMessageResponse>(
                """
                {
                  "queued": true,
                  "queuedMessage": {"id": "q_1", "text": "Follow up", "createdAt": 1700000001000},
                  "tab": {
                    "id": "tab_1",
                    "title": "Agy",
                    "agent": "agy",
                    "cwd": "/home/ned",
                    "status": "working",
                    "queuedMessages": [{"id": "q_1", "text": "Follow up", "createdAt": 1700000001000}]
                  }
                }
                """
                    .trimIndent(),
            )
        assertTrue(queuedResp.queued)
        assertNull(queuedResp.userMessage)
        assertEquals("q_1", queuedResp.queuedMessage?.id)
        assertEquals(listOf("Follow up"), queuedResp.tab?.queuedMessages?.map { it.text })

        // InterruptTabRequest and QueueActionResponse round-trip cleanly (including legacy
        // {"ok":true})
        val intrJson =
            encodeAgentsTermJson(InterruptTabRequest(processQueue = true, text = "Run now"))
        assertTrue(intrJson.contains("\"processQueue\":true"))
        assertTrue(intrJson.contains("\"text\":\"Run now\""))
        val legacyOk = decodeAgentsTermJson<QueueActionResponse>("""{"ok":true}""")
        assertTrue(legacyOk.ok)
        assertNull(legacyOk.tab)

        // reduceWorkspaceEvent propagates queuedMessages updates via tab_updated
        val initial =
            reduceWorkspaceEvent(
                WorkspaceState(),
                WsServerEnvelope(
                    type = "snapshot",
                    tabs = listOf(legacyTab),
                    activeTabId = "tab_legacy",
                ),
            )
        val withQueue =
            legacyTab.copy(
                queuedMessages = listOf(QueuedMessage(id = "q_1", text = "Second prompt")),
            )
        val afterUpdate =
            reduceWorkspaceEvent(
                initial,
                WsServerEnvelope(type = "tab_updated", tab = withQueue),
            )
        assertEquals(
            listOf("Second prompt"),
            afterUpdate.activeTab?.queuedMessages?.map { it.text },
        )
    }

    @Test
    fun taskSummarySerializationAndFallbackResolutionWork() {
        // Legacy JSON without taskSummary decodes with null
        val legacyTab =
            decodeAgentsTermJson<TabRecord>(
                """{"id":"tab_old","title":"Agy","agent":"agy","cwd":"/home/ned","lastMessagePreview":"Done!"}""",
            )
        assertNull(legacyTab.taskSummary)

        // Newer daemon JSON with taskSummary decodes cleanly
        val modernTab =
            decodeAgentsTermJson<TabRecord>(
                """
                {
                  "id": "tab_new",
                  "title": "Agy",
                  "agent": "agy",
                  "cwd": "/home/ned",
                  "status": "idle",
                  "lastMessagePreview": "All tests pass.",
                  "taskSummary": "Fix daemon reconnect race condition"
                }
                """
                    .trimIndent(),
            )
        assertEquals("Fix daemon reconnect race condition", modernTab.taskSummary)
        assertEquals(
            "Fix daemon reconnect race condition",
            resolveTabTaskSummary(modernTab, emptyList()),
        )
        assertEquals("All tests pass.", resolveTabLatestDetail(modernTab, modernTab.taskSummary))
        // Avoid repeating identical text in latest detail
        assertNull(
            resolveTabLatestDetail(
                modernTab.copy(lastMessagePreview = "Fix daemon reconnect race condition"),
                modernTab.taskSummary,
            ),
        )

        // Older daemon fallback derives summary from first non-/model user message
        val messages =
            listOf(
                ChatMessage(id = "m1", tabId = "tab_old", role = "user", text = "/model opus"),
                ChatMessage(id = "m2", tabId = "tab_old", role = "assistant", text = "Switched"),
                ChatMessage(
                    id = "m3",
                    tabId = "tab_old",
                    role = "user",
                    text = "## Debug `ws` drop\nCheck [logs](https://example.com)",
                ),
            )
        assertEquals("Debug ws drop Check logs", resolveTabTaskSummary(legacyTab, messages))
        assertEquals("Done!", resolveTabTaskSummary(legacyTab, emptyList()))
        assertNull(resolveTabTaskSummary(legacyTab.copy(lastMessagePreview = null), emptyList()))

        // Working / blocked / error latest detail uses statusDetail or clear fallback
        assertEquals(
            "Running pytest",
            resolveTabLatestDetail(
                modernTab.copy(status = "working", statusDetail = "Running pytest"),
                modernTab.taskSummary,
            ),
        )
        assertEquals(
            "Waiting for approval",
            resolveTabLatestDetail(
                modernTab.copy(status = "blocked", statusDetail = null),
                modernTab.taskSummary,
            ),
        )
        assertEquals(
            "Last turn failed",
            resolveTabLatestDetail(
                modernTab.copy(status = "error", statusDetail = null),
                modernTab.taskSummary,
            ),
        )

        // Code-block stripping and clean truncation
        assertEquals(
            "Investigate crash in MainActivity",
            summarizeTaskPromptForDisplay(
                "Investigate crash in `MainActivity`\n```kotlin\nthrow Error()\n```",
            ),
        )
    }

    @Test
    fun agentUsageFormattingAndModelLookup() {
        val raw =
            """
            {
              "agent": "agy",
              "fetchedAt": 1700000000000,
              "plan": "pro",
              "items": [
                {
                  "id": "gemini-3-flash",
                  "label": "Gemini Models",
                  "remainingPercent": 75.6,
                  "usedPercent": 24.4,
                  "resetsAtMs": 1700009300000,
                  "modelIds": ["gemini-3-flash"],
                  "modelPrefixes": ["gemini-"]
                },
                {
                  "id": "claude-opus-5-5-high",
                  "label": "Claude Opus 5.5",
                  "remainingPercent": 0.4,
                  "usedPercent": 99.6,
                  "resetsAtMs": 1700090000000,
                  "modelIds": ["claude-opus-5-5-high"],
                  "modelPrefixes": []
                }
              ]
            }
            """
                .trimIndent()
        val parsed =
            com.appevol.agentsterm.data.decodeAgentsTermJson<
                com.appevol.agentsterm.data.AgentUsageResponse,
            >(
                raw,
            )
        assertEquals("agy", parsed.agent)
        assertEquals("pro", parsed.plan)
        assertEquals(2, parsed.items.size)

        assertEquals(
            "76%",
            com.appevol.agentsterm.data.formatUsagePercent(parsed.items[0].remainingPercent),
        )
        assertEquals(
            "<1%",
            com.appevol.agentsterm.data.formatUsagePercent(parsed.items[1].remainingPercent),
        )
        assertEquals("0%", com.appevol.agentsterm.data.formatUsagePercent(0.0))
        assertEquals("100%", com.appevol.agentsterm.data.formatUsagePercent(100.0))

        val now = 1_700_000_000_000L
        assertEquals(
            "Resets in 2h 35m",
            com.appevol.agentsterm.data.formatTimeUntilReset(now + 9_300_000L, now),
        )
        assertEquals(
            "Resets in 1d 1h",
            com.appevol.agentsterm.data.formatTimeUntilReset(now + 90_000_000L, now),
        )
        assertEquals(
            "Resets in 45m",
            com.appevol.agentsterm.data.formatTimeUntilReset(now + 2_700_000L, now),
        )
        assertEquals(
            "Resets in <1m",
            com.appevol.agentsterm.data.formatTimeUntilReset(now + 20_000L, now),
        )
        assertEquals(
            "Resets soon",
            com.appevol.agentsterm.data.formatTimeUntilReset(now - 5_000L, now),
        )
        assertNull(com.appevol.agentsterm.data.formatTimeUntilReset(null, now))

        assertEquals(
            "Gemini Models",
            com.appevol.agentsterm.data
                .findUsageForModel("gemini-4-neon-high", parsed.items)
                ?.label,
        )
        assertEquals(
            "Claude Opus 5.5",
            com.appevol.agentsterm.data
                .findUsageForModel("claude-opus-5-5-high", parsed.items)
                ?.label,
        )
        assertNull(com.appevol.agentsterm.data.findUsageForModel("unknown-model", parsed.items))
    }

    @Test
    fun pinnedTabsOrderFirstAndAreExcludedFromBulkCloseFinished() {
        val t1 =
            TabRecord(id = "t1", title = "First", agent = "agy", cwd = "/home", status = "done")
        val t2 =
            TabRecord(
                id = "t2",
                title = "Second Pinned",
                agent = "claude",
                cwd = "/home",
                status = "done",
                pinned = true,
            )
        val t3 =
            TabRecord(id = "t3", title = "Third", agent = "codex", cwd = "/home", status = "idle")
        val t4 =
            TabRecord(
                id = "t4",
                title = "Fourth Pinned",
                agent = "shell",
                cwd = "/home",
                status = "idle",
                pinned = true,
            )

        val ws = WorkspaceState(tabs = listOf(t1, t2, t3, t4))
        assertEquals(listOf("t2", "t4", "t1", "t3"), ws.orderedTabs.map { it.id })
        assertEquals(setOf("t1", "t2"), ws.finishedTabIds)
        assertEquals(setOf("t1"), ws.closableFinishedTabIds)

        val chrome = ws.toChromeState()
        assertEquals(listOf("t2", "t4", "t1", "t3"), chrome.orderedTabs.map { it.id })
        assertEquals(setOf("t1", "t2"), chrome.finishedTabIds)
        assertEquals(setOf("t1"), chrome.closableFinishedTabIds)

        // Unpinning restores original relative order.
        val afterUnpin = ws.copy(tabs = listOf(t1, t2.copy(pinned = false), t3, t4))
        assertEquals(listOf("t4", "t1", "t2", "t3"), afterUnpin.orderedTabs.map { it.id })
        assertEquals(setOf("t1", "t2"), afterUnpin.closableFinishedTabIds)

        // Legacy TabRecord JSON without pinned defaults to false, and UpdateTabRequest omits null
        // pinned.
        val legacyTab =
            decodeAgentsTermJson<TabRecord>(
                """{"id":"t_old","title":"Legacy","agent":"agy","cwd":"/home"}""",
            )
        assertFalse(legacyTab.pinned)
        assertTrue(
            encodeAgentsTermJson(UpdateTabRequest(pinned = true)).contains("\"pinned\":true"),
        )
        assertFalse(encodeAgentsTermJson(UpdateTabRequest(title = "Only")).contains("pinned"))
    }

    @Test
    fun tabRecordHasSameChromeAsTracksEveryNonEphemeralField() {
        val base =
            TabRecord(
                id = "t1",
                title = "Tab 1",
                agent = "agy",
                cwd = "/home",
                permissionMode = "full-access",
                model = "gemini",
                systemPrompt = "prompt",
                shellMode = "command",
                status = "idle",
                statusDetail = "step 1",
                sessionRef = AgentSessionRef(kind = "agy", value = "s1"),
                unread = false,
                pinned = false,
                lastMessagePreview = "hi",
                taskSummary = "sum",
                queuedMessages = listOf(QueuedMessage(id = "q1", text = "next")),
                createdAt = 100L,
                updatedAt = 200L,
                closedAt = null,
                messageCount = 2,
                lastMessageId = "m2",
            )
        val chromeMutations: Map<String, TabRecord> =
            mapOf(
                "id" to base.copy(id = "t2"),
                "title" to base.copy(title = "Tab 2"),
                "agent" to base.copy(agent = "claude"),
                "cwd" to base.copy(cwd = "/tmp"),
                "permissionMode" to base.copy(permissionMode = "plan"),
                "model" to base.copy(model = "opus"),
                "systemPrompt" to base.copy(systemPrompt = "other"),
                "shellMode" to base.copy(shellMode = "pty"),
                "status" to base.copy(status = "working"),
                "sessionRef" to base.copy(sessionRef = AgentSessionRef(kind = "agy", value = "s2")),
                "unread" to base.copy(unread = true),
                "pinned" to base.copy(pinned = true),
                "lastMessagePreview" to base.copy(lastMessagePreview = "bye"),
                "taskSummary" to base.copy(taskSummary = "other"),
                "queuedMessages" to base.copy(queuedMessages = emptyList()),
                "createdAt" to base.copy(createdAt = 101L),
                "closedAt" to base.copy(closedAt = 300L),
                "messageCount" to base.copy(messageCount = 3),
                "lastMessageId" to base.copy(lastMessageId = "m3"),
            )
        val ephemeralMutations: Map<String, TabRecord> =
            mapOf(
                "statusDetail" to base.copy(statusDetail = "step 2"),
                "updatedAt" to base.copy(updatedAt = 999L),
            )

        val actualFields =
            TabRecord::class
                .java
                .declaredFields
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
                .map { it.name }
                .toSet()
        assertEquals(
            "Every TabRecord property must be classified in hasSameChromeAs",
            chromeMutations.keys + ephemeralMutations.keys,
            actualFields,
        )
        chromeMutations.forEach { (field, mutated) ->
            assertFalse(
                "Changing TabRecord.$field must invalidate chromeState",
                base.hasSameChromeAs(mutated),
            )
        }
        ephemeralMutations.forEach { (field, mutated) ->
            assertTrue(
                "Changing ephemeral TabRecord.$field should keep chromeState unchanged",
                base.hasSameChromeAs(mutated),
            )
        }
    }
}
