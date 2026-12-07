package com.appevol.agentsterm.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataModelsAndStateTest {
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
    fun reduceWorkspaceEventStreamsDeltasAndToolUpdates() {
        val tab =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · app",
                agent = AgentKind.Agy,
                cwd = "/home/ned/app",
                status = TabStatus.WORKING,
            )
        var state =
            reduceWorkspaceEvent(
                WorkspaceState(),
                WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "tab_1"),
            )
        assertEquals("tab_1", state.selectedTabId)

        val msg =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageCreated(tabId = "tab_1", message = msg),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Hello ",
                    thinkingDelta = "Step 1",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Android!",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem(
                            id = "t1",
                            name = "Bash",
                            inputSummary = "npm test",
                            status = ToolCallStatus.RUNNING,
                        ),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem(
                            id = "t1",
                            name = "Bash",
                            inputSummary = "npm test",
                            output = "pass",
                            status = ToolCallStatus.DONE,
                        ),
                ),
            )

        val finalMsg = state.activeMessages.single()
        assertEquals("Hello Android!", finalMsg.text)
        assertEquals("Step 1", finalMsg.thinking)
        assertEquals(1, finalMsg.toolCalls.size)
        assertEquals(ToolCallStatus.DONE, finalMsg.toolCalls[0].status)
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
                "agents": [{"type": "agy", "name": "Antigravity", "label": "Antigravity", "available": true}]
              },
              "tabs": [],
              "activeTabId": null
            }
            """
                .trimIndent()
        val env = decodeWsServerEvent(raw) as WsServerEvent.Snapshot
        assertEquals("example-vm", env.server.hostname)
        assertEquals(1, env.server.agents.size)
        assertEquals(AgentKind.Agy, env.server.agents.single().type)
        assertEquals("Antigravity", env.server.agents.single().label)
    }

    @Test
    fun everyTabIsWorkingWaitingOrFinishedAndTheBadgeCountsUnopenedResults() {
        fun tab(id: String, status: TabStatus = TabStatus.IDLE, unread: Boolean = false) =
            TabRecord(
                id = id,
                title = id,
                agent = AgentKind.Claude,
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
                        tab("t3", status = TabStatus.BLOCKED),
                        tab("t4", status = TabStatus.ERROR, unread = true),
                        tab("t5", status = TabStatus.WORKING),
                        tab("t6", status = TabStatus.DONE, unread = true),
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
        val env = decodeWsServerEvent(raw) as WsServerEvent.Snapshot
        val agents = env.server.agents

        val (claudeModels, claudeDefault) = resolveAgentModelCatalog(AgentKind.Claude, agents)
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

        // Daemon /api/info is authoritative: agents without models and shell return empty lists.
        val (codexModels, codexDefault) = resolveAgentModelCatalog(AgentKind.Codex, agents)
        assertTrue(codexModels.isEmpty())
        assertNull(codexDefault)
        val (disconnectedModels, disconnectedDefault) =
            resolveAgentModelCatalog(AgentKind.Claude, emptyList())
        assertTrue(disconnectedModels.isEmpty())
        assertNull(disconnectedDefault)
        val (shellModels, shellDefault) = resolveAgentModelCatalog(AgentKind.Shell, agents)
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.RUNNING,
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
                    status = ToolCallStatus.RUNNING,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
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
                    status = ToolCallStatus.DONE,
                ),
            ),
        )
    }

    @Test
    fun toolRunSummaryAndDisplayBlocksGroupAndInterleaveCalls() {
        val t1 =
            ToolCallItem(
                "t1",
                "Bash",
                "git status",
                status = ToolCallStatus.DONE,
                durationMs = 100L,
            )
        val t2 =
            ToolCallItem("t2", "Bash", "git diff", status = ToolCallStatus.DONE, durationMs = 150L)
        val t3 = ToolCallItem("t3", "Bash", "pytest", status = ToolCallStatus.RUNNING)
        val t4 = ToolCallItem("t4", "Bash", "lint", status = ToolCallStatus.ERROR)
        val t5 = ToolCallItem("t5", "Write", "/etc/hosts", status = ToolCallStatus.DENIED)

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
                role = MessageRole.ASSISTANT,
                text = "Step 1\n\nStep 2\n\nDone.",
                toolCalls = listOf(t1, t2, t3),
                segments =
                    listOf(
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Step 1"),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "   ",
                        ), // blank text must not split run
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t2"),
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Step 2"),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t3"),
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Done."),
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
                role = MessageRole.ASSISTANT,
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
        val tool = ToolCallItem(id = "t1", name = "Bash", status = ToolCallStatus.DONE)
        val segmented =
            ChatMessage(
                id = "a1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "$leaked\n\nPR is open.",
                toolCalls = listOf(tool),
                segments =
                    listOf(
                        MessageSegment(type = MessageSegmentType.TEXT, text = leaked),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                        MessageSegment(type = MessageSegmentType.TEXT, text = "PR is open."),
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

        val legacy =
            ChatMessage(id = "a2", tabId = "tab_1", role = MessageRole.ASSISTANT, text = leaked)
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
        val tab =
            TabRecord(
                "tab_1",
                "Claude · app",
                AgentKind.Claude,
                "/home/ned/app",
                status = TabStatus.WORKING,
            )
        var state =
            reduceWorkspaceEvent(
                WorkspaceState(),
                WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "tab_1"),
            )
        val msg =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageCreated(tabId = "tab_1", message = msg),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "Checking now.",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem("t1", "Bash", "git status", status = ToolCallStatus.RUNNING),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    toolCall =
                        ToolCallItem(
                            "t1",
                            "Bash",
                            "git status",
                            output = "clean",
                            status = ToolCallStatus.DONE,
                        ),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "tab_1",
                    messageId = "msg_1",
                    textDelta = "\n\nAll done.",
                ),
            )

        val streamed = state.activeMessages.single()
        assertEquals("Checking now.\n\nAll done.", streamed.text)
        assertEquals(
            listOf(
                MessageSegment(type = MessageSegmentType.TEXT, text = "Checking now."),
                MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                MessageSegment(type = MessageSegmentType.TEXT, text = "All done."),
            ),
            streamed.segments,
        )

        // Legacy daemon sends message_updated without segments: streamed segments should be
        // preserved
        val legacyFinal = streamed.copy(status = MessageStatus.COMPLETE, segments = emptyList())
        val afterLegacyUpdate =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageUpdated(tabId = "tab_1", message = legacyFinal),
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
        assertEquals(
            listOf(MessageSegment(type = MessageSegmentType.TEXT, text = "Hi")),
            withSegments.segments,
        )
    }

    @Test
    fun systemPromptDefaultsResolutionAndSerializationWork() {
        // Daemon /api/info is authoritative: disconnected or blank prompts resolve to "".
        assertEquals("", resolveDefaultSystemPrompt(null, PermissionMode.DEFAULT))
        assertEquals("", resolveDefaultSystemPrompt(null, PermissionMode.FULL_ACCESS))
        assertEquals(
            "",
            resolveDefaultSystemPrompt(
                ServerInfo(defaultSystemPrompt = "   "),
                PermissionMode.PLAN,
            ),
        )
        assertEquals(
            "Daemon custom default",
            resolveDefaultSystemPrompt(
                ServerInfo(defaultSystemPrompt = "  Daemon custom default  "),
                PermissionMode.ACCEPT_EDITS,
            ),
        )
        assertEquals(
            "Daemon full access default",
            resolveDefaultSystemPrompt(
                ServerInfo(
                    defaultSystemPrompt = "Daemon custom default",
                    defaultSystemPromptFullAccess = "  Daemon full access default  ",
                ),
                PermissionMode.FULL_ACCESS,
            ),
        )
        assertEquals(
            "Daemon custom default",
            resolveDefaultSystemPrompt(
                ServerInfo(defaultSystemPrompt = "Daemon custom default"),
                PermissionMode.FULL_ACCESS,
            ),
        )

        val snapshotWithPrompt =
            decodeWsServerEvent(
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
                as WsServerEvent.Snapshot
        assertEquals("From daemon", snapshotWithPrompt.server.defaultSystemPrompt)
        assertEquals(
            "From daemon full access",
            snapshotWithPrompt.server.defaultSystemPromptFullAccess,
        )
        assertEquals("Per-tab prompt", snapshotWithPrompt.tabs.single().systemPrompt)

        val createEmptyJson =
            encodeAgentsTermJson(CreateTabRequest(agent = AgentKind.Claude, systemPrompt = ""))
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
                role = MessageRole.ASSISTANT,
                text = "Shipped!\n\n$WORK_DONE_TOKEN",
                segments =
                    listOf(
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "Shipped!\n\n$WORK_DONE_TOKEN",
                        ),
                    ),
                status = MessageStatus.COMPLETE,
            )
        assertEquals(
            listOf(AssistantDisplayBlock.TextBlock("Shipped!")),
            buildAssistantDisplayBlocks(msgWithRawToken),
        )
    }

    @Test
    fun finishedTaskDetectionAndWorkspaceStateWork() {
        val explicitDone =
            TabRecord("t_done", "Done Tab", AgentKind.Agy, "/home/ned", status = TabStatus.DONE)
        val tokenDone =
            TabRecord(
                "t_token",
                "Token Tab",
                AgentKind.Claude,
                "/home/ned",
                status = TabStatus.IDLE,
                lastMessagePreview = "All set!\n$WORK_DONE_TOKEN",
            )
        val proseOnlyTab =
            TabRecord(
                "t_prose",
                "Prose Tab",
                AgentKind.Claude,
                "/home/ned",
                status = TabStatus.IDLE,
                lastMessagePreview = "All set — you can close this tab.",
            )
        val workingTab =
            TabRecord(
                "t_work",
                "Working Tab",
                AgentKind.Codex,
                "/home/ned",
                status = TabStatus.WORKING,
            )
        val shellTab =
            TabRecord(
                "t_shell",
                "Shell",
                AgentKind.Shell,
                "/home/ned",
                status = TabStatus.DONE,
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

        val statusJson = encodeAgentsTermJson(UpdateTabRequest(status = TabStatus.DONE))
        assertTrue(statusJson.contains("\"status\":\"done\""))
    }

    @Test
    fun workspaceChromeStateDropsMessagesAndPreservesFinishedActivity() {
        val messageDoneTab =
            TabRecord(
                "t_msg_done",
                "Msg Done",
                AgentKind.Claude,
                "/home/ned",
                status = TabStatus.IDLE,
                unread = true,
            )
        val reopenedTab =
            TabRecord("t_reopened", "Reopened", AgentKind.Agy, "/home/ned", status = TabStatus.IDLE)
        val streamingTab =
            TabRecord(
                "t_stream",
                "Streaming",
                AgentKind.Codex,
                "/home/ned",
                status = TabStatus.WORKING,
            )

        val doneMsg =
            ChatMessage(
                id = "m_done",
                tabId = "t_msg_done",
                role = MessageRole.ASSISTANT,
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
                                    role = MessageRole.ASSISTANT,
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
                    role = MessageRole.ASSISTANT,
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
        assertEquals(true, queuedResp.queued)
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
                WsServerEvent.Snapshot(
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
                WsServerEvent.TabUpdated(tab = withQueue),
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
                ChatMessage(
                    id = "m1",
                    tabId = "tab_old",
                    role = MessageRole.USER,
                    text = "/model opus",
                ),
                ChatMessage(
                    id = "m2",
                    tabId = "tab_old",
                    role = MessageRole.ASSISTANT,
                    text = "Switched",
                ),
                ChatMessage(
                    id = "m3",
                    tabId = "tab_old",
                    role = MessageRole.USER,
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
                modernTab.copy(status = TabStatus.WORKING, statusDetail = "Running pytest"),
                modernTab.taskSummary,
            ),
        )
        assertEquals(
            "Waiting for approval",
            resolveTabLatestDetail(
                modernTab.copy(status = TabStatus.BLOCKED, statusDetail = null),
                modernTab.taskSummary,
            ),
        )
        assertEquals(
            "Last turn failed",
            resolveTabLatestDetail(
                modernTab.copy(status = TabStatus.ERROR, statusDetail = null),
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
            decodeAgentsTermJson<
                AgentUsageResponse,
            >(
                raw,
            )
        assertEquals(AgentKind.Agy, parsed.agent)
        assertEquals("pro", parsed.plan)
        assertEquals(2, parsed.items.size)

        assertEquals(
            "76%",
            formatUsagePercent(parsed.items[0].remainingPercent),
        )
        assertEquals(
            "<1%",
            formatUsagePercent(parsed.items[1].remainingPercent),
        )
        assertEquals("0%", formatUsagePercent(0.0))
        assertEquals("100%", formatUsagePercent(100.0))

        val now = 1_700_000_000_000L
        assertEquals(
            "Resets in 2h 35m",
            formatTimeUntilReset(now + 9_300_000L, now),
        )
        assertEquals(
            "Resets in 1d 1h",
            formatTimeUntilReset(now + 90_000_000L, now),
        )
        assertEquals(
            "Resets in 45m",
            formatTimeUntilReset(now + 2_700_000L, now),
        )
        assertEquals(
            "Resets in <1m",
            formatTimeUntilReset(now + 20_000L, now),
        )
        assertEquals(
            "Resets soon",
            formatTimeUntilReset(now - 5_000L, now),
        )
        assertNull(formatTimeUntilReset(null, now))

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
        assertNull(findUsageForModel("unknown-model", parsed.items))
    }

    @Test
    fun pinnedTabsOrderFirstAndAreExcludedFromBulkCloseFinished() {
        val t1 =
            TabRecord(
                id = "t1",
                title = "First",
                agent = AgentKind.Agy,
                cwd = "/home",
                status = TabStatus.DONE,
            )
        val t2 =
            TabRecord(
                id = "t2",
                title = "Second Pinned",
                agent = AgentKind.Claude,
                cwd = "/home",
                status = TabStatus.DONE,
                pinned = true,
            )
        val t3 =
            TabRecord(
                id = "t3",
                title = "Third",
                agent = AgentKind.Codex,
                cwd = "/home",
                status = TabStatus.IDLE,
            )
        val t4 =
            TabRecord(
                id = "t4",
                title = "Fourth Pinned",
                agent = AgentKind.Shell,
                cwd = "/home",
                status = TabStatus.IDLE,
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
                agent = AgentKind.Agy,
                cwd = "/home",
                permissionMode = PermissionMode.FULL_ACCESS,
                model = "gemini",
                systemPrompt = "prompt",
                shellMode = ShellMode.COMMAND,
                status = TabStatus.IDLE,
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
                "agent" to base.copy(agent = AgentKind.Claude),
                "cwd" to base.copy(cwd = "/tmp"),
                "permissionMode" to base.copy(permissionMode = PermissionMode.PLAN),
                "model" to base.copy(model = "opus"),
                "systemPrompt" to base.copy(systemPrompt = "other"),
                "shellMode" to base.copy(shellMode = ShellMode.PTY),
                "status" to base.copy(status = TabStatus.WORKING),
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
                "seq" to base.copy(seq = 42L),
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
