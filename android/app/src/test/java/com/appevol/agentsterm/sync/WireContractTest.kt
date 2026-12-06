package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.ArtifactsResponse
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonRollbackRequest
import com.appevol.agentsterm.data.DaemonUpdateRequest
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.ErrorResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.PtyClientCommand
import com.appevol.agentsterm.data.PtyServerControlMessage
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
import com.appevol.agentsterm.data.TabsResponse
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WsServerEnvelope
import com.appevol.agentsterm.data.WsTabSubscribeMessage
import com.appevol.agentsterm.data.WsTabUnsubscribeMessage
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.effectiveActiveTurnCount
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isPendingRestart
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.supportsGistPublish
import com.appevol.agentsterm.data.supportsSelfUpdate
import com.squareup.moshi.Types
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bidirectional Rust <-> Kotlin wire-contract tests against `contracts/wire-v1/`.
 *
 * The Kotlin models are generated from the Rust wire types (see "Wire Contract" in
 * `docs/testing.md`). Rust unit tests (`daemon/src/protocol/contract_tests.rs`) verify that Rust
 * serializes the server fixtures and deserializes `client_requests.json`. These tests verify the
 * Kotlin/Moshi half.
 */
class WireContractTest {
    private val mapAdapter =
        AgentsTermMoshi.adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
        )

    private fun fixtureFile(name: String): File {
        val configured = System.getProperty("agentsterm.contractsDir")?.takeIf { it.isNotBlank() }
        val candidates =
            listOfNotNull(
                configured?.let { File(it, name) },
                File("../../contracts/wire-v1", name),
                File("../contracts/wire-v1", name),
                File("contracts/wire-v1", name),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "Missing wire contract fixture '$name' (checked: ${candidates.joinToString()})",
            )
    }

    private fun readFixture(name: String): String = fixtureFile(name).readText(Charsets.UTF_8)

    private fun readObjectFixture(name: String): Map<String, Any?> =
        mapAdapter.fromJson(readFixture(name)) ?: error("Fixture '$name' is not a JSON object")

    private fun parseJsonObject(raw: String): Map<String, Any?> =
        mapAdapter.fromJson(raw) ?: error("Encoded JSON is not an object: $raw")

    private fun encodeMapValue(value: Any?): String {
        val adapter = AgentsTermMoshi.adapter(Any::class.java)
        return adapter.toJson(value)
    }

    @Test
    fun decodesServerInfoUpdateModelsAndUsageFixtures() {
        val info = decodeAgentsTermJson<ServerInfo>(readFixture("server_info.json"))
        assertEquals("0.3.0", info.version)
        assertEquals(2, info.protocolVersion)
        assertEquals("rust", info.runtime)
        assertEquals(2, info.agents.size)
        assertTrue(info.supportsSelfUpdate)
        assertEquals(5, info.skills?.maxPerMessage)
        assertEquals(16_384, info.skills?.maxInstructionBytes)
        assertTrue(info.supportsGistPublish)
        assertEquals(8 * 1024 * 1024L, info.attachments?.maxBytes)

        val update =
            decodeAgentsTermJson<DaemonUpdateStatus>(readFixture("daemon_update_status.json"))
        assertEquals("pending_restart", update.state)
        assertEquals(listOf("tab_abc123"), update.activeTabIds)
        assertEquals(1, update.effectiveActiveTurnCount)
        assertTrue(update.isPendingRestart)

        val models =
            decodeAgentsTermJson<AgentModelsResponse>(readFixture("agent_models_response.json"))
        assertEquals("claude", models.agent)
        assertEquals("sonnet", models.defaultModel)
        assertEquals(1, models.models.size)

        val usage =
            decodeAgentsTermJson<AgentUsageResponse>(readFixture("agent_usage_response.json"))
        assertEquals("claude", usage.agent)
        assertEquals("Max", usage.plan)
        assertEquals(76.5, usage.items.single().remainingPercent, 0.001)
    }

    @Test
    fun decodesTabsAndClosedTabsFixtures() {
        val tabs = decodeAgentsTermJson<TabsResponse>(readFixture("tabs_response.json"))
        assertEquals(2, tabs.tabs.size)
        assertEquals("tab_abc123", tabs.activeTabId)
        assertTrue(tabs.tabs[0].pinned)
        assertFalse(tabs.tabs[1].pinned)
        assertTrue(tabs.tabs[1].isPtyShell)
        assertEquals(1, tabs.closedTabs.size)
        assertEquals(1_699_999_600_000L, tabs.closedTabs.single().closedAt)

        val single =
            decodeAgentsTermJson<SingleTabResponse>(readFixture("single_tab_response.json"))
        assertEquals("tab_abc123", single.tab.id)
        assertTrue(single.tab.pinned)
        assertEquals("sess-claude-42", single.tab.sessionRef?.value)

        val closed =
            decodeAgentsTermJson<ClosedTabsResponse>(readFixture("closed_tabs_response.json"))
        assertEquals("tab_closed1", closed.closedTabs.single().id)

        val deleted =
            decodeAgentsTermJson<DeleteTabResponse>(readFixture("delete_tab_response.json"))
        assertTrue(deleted.ok)
        assertEquals("tab_closed1", deleted.closedTab?.id)
        assertEquals(listOf("tab_pruned"), deleted.prunedTabIds)

        val revived =
            decodeAgentsTermJson<ReviveTabResponse>(readFixture("revive_tab_response.json"))
        assertEquals("tab_abc123", revived.tab.id)
        assertEquals(2, revived.messages.size)
        assertEquals(5L, revived.seq)
        assertEquals("epoch_0123456789ab", revived.streamEpoch)
    }

    @Test
    fun decodesMessagesAndSixtyFourBitUsageStatsFixtures() {
        val transcript =
            decodeAgentsTermJson<TabMessagesResponse>(readFixture("tab_messages_response.json"))
        assertEquals("tab_abc123", transcript.tab.id)
        assertEquals(2, transcript.messages.size)

        val userMsg = transcript.messages[0]
        assertEquals("att_0123456789abcdef", userMsg.attachments.single().id)
        assertEquals("html-artifacts", userMsg.skills.single().id)
        assertEquals("HTML Artifacts", userMsg.skills.single().name)

        val assistantMsg = transcript.messages[1]
        assertEquals("tool", assistantMsg.segments[1].type)
        assertEquals("tool_1", assistantMsg.segments[1].toolCallId)
        val summaryTool = assistantMsg.toolCalls.single()
        assertEquals("Bash", summaryTool.name)
        assertEquals("cargo test", summaryTool.inputSummary)
        assertTrue(summaryTool.hasDetails)
        assertNull(summaryTool.inputJson)
        assertNull(summaryTool.output)
        assertEquals(2, transcript.tab.messageCount)
        assertEquals("msg_a1", transcript.tab.lastMessageId)
        assertEquals(5L, transcript.tab.seq)
        assertEquals(5L, transcript.seq)
        assertEquals("epoch_0123456789ab", transcript.streamEpoch)
        assertEquals(2, transcript.totalCount)
        assertFalse(transcript.hasMore)
        assertFalse(transcript.incremental)

        val fullTool =
            decodeAgentsTermJson<ToolCallResponse>(readFixture("tool_call_response.json")).toolCall
        assertEquals("tool_1", fullTool.id)
        assertEquals("""{"command":"cargo test"}""", fullTool.inputJson)
        assertEquals("test result: ok", fullTool.output)
        assertTrue(fullTool.hasDetails)
        assertEquals("Write", assistantMsg.deniedActions.single().action)
        assertEquals("art_0123456789abcdef", assistantMsg.artifacts.single().id)
        assertEquals("art_0123456789abcdef", transcript.artifacts.single().id)
        assertEquals(0, assistantMsg.exitCode)
        assertEquals("sonnet", assistantMsg.model)

        val usage = assistantMsg.usage
        assertNotNull(usage)
        assertEquals(2_500_000_000L, usage?.inputTokens)
        assertEquals(2_300_000_000L, usage?.cachedInputTokens)
        assertEquals(2_200_000_000L, usage?.outputTokens)
        assertEquals(2_150_000_000L, usage?.thinkingTokens)
        assertEquals(0.1234, usage?.costUsd ?: 0.0, 1e-9)
        assertEquals(1.5678, usage?.sessionCostUsd ?: 0.0, 1e-9)
        assertEquals(3_450L, usage?.durationMs)
    }

    @Test
    fun decodesSendMessageAttachmentFsDumpAndErrorFixtures() {
        val immediate =
            decodeAgentsTermJson<SendMessageResponse>(
                readFixture("send_message_immediate_response.json"),
            )
        assertNull(immediate.queued)
        assertEquals("msg_u1", immediate.userMessage?.id)
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            immediate.userMessage?.clientMutationId,
        )
        assertEquals("msg_a1", immediate.assistantMessage?.id)

        val queued =
            decodeAgentsTermJson<SendMessageResponse>(
                readFixture("send_message_queued_response.json"),
            )
        assertEquals(true, queued.queued)
        assertEquals("q_001", queued.queuedMessage?.id)
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440002",
            queued.queuedMessage?.clientMutationId,
        )
        assertEquals("html-artifacts", queued.queuedMessage?.skills?.single()?.id)
        assertEquals("tab_abc123", queued.tab?.id)

        val queueAction =
            decodeAgentsTermJson<QueueActionResponse>(readFixture("queue_action_response.json"))
        assertTrue(queueAction.ok)
        assertEquals("tab_abc123", queueAction.tab?.id)

        val upload =
            decodeAgentsTermJson<UploadAttachmentResponse>(
                readFixture("upload_attachment_response.json"),
            )
        assertEquals("image/png", upload.attachment.mimeType)

        val fsList = decodeAgentsTermJson<FsListResponse>(readFixture("fs_list_response.json"))
        assertEquals("/home/dev", fsList.path)
        assertEquals(true, fsList.exists)
        assertEquals("repo", fsList.directories.single().name)

        val dump =
            decodeAgentsTermJson<DebugDumpUploadResponse>(
                readFixture("debug_dump_upload_response.json"),
            )
        assertTrue(dump.ok)
        assertEquals("dump-1", dump.dumpId)

        val err = decodeAgentsTermJson<ErrorResponse>(readFixture("error_response.json"))
        assertEquals("Custom release URLs are not allowed via HTTP", err.error)
        assertEquals("custom_url_not_allowed", err.code)

        val artifacts =
            decodeAgentsTermJson<ArtifactsResponse>(readFixture("artifacts_response.json"))
        assertEquals("art_0123456789abcdef", artifacts.artifacts.single().id)

        val singleArtifact =
            decodeAgentsTermJson<SingleArtifactResponse>(
                readFixture("single_artifact_response.json"),
            )
        assertEquals("Build Metrics Dashboard", singleArtifact.artifact.title)
        assertEquals(1_700_000_009_000L, singleArtifact.artifact.updatedAt)

        val published =
            decodeAgentsTermJson<PublishArtifactGistResponse>(
                readFixture("publish_artifact_gist_response.json"),
            )
        assertEquals("a1b2c3d4e5f60718", published.gistId)
        assertFalse(published.alreadyPublished)
    }

    @Test
    fun decodesAllWsServerEventsAndPtyControlFixtures() {
        val wsEvents = readObjectFixture("ws_events.json")
        val expectedTypes =
            mapOf(
                "snapshot" to "snapshot",
                "tab_created" to "tab_created",
                "tab_updated" to "tab_updated",
                "tab_status" to "tab_status",
                "tab_deleted" to "tab_deleted",
                "tab_sync" to "tab_sync",
                "message_created" to "message_created",
                "message_delta" to "message_delta",
                "tool_update" to "tool_update",
                "message_updated" to "message_updated",
                "artifact_created" to "artifact_created",
                "artifact_updated" to "artifact_updated",
                "model_throughput" to "model_throughput",
                "daemon_update_status" to "daemon_update_status",
                "app_state_request" to "app_state_request",
            )
        assertEquals(expectedTypes.keys, wsEvents.keys)

        for ((name, expectedType) in expectedTypes) {
            val env = decodeAgentsTermJson<WsServerEnvelope>(encodeMapValue(wsEvents[name]))
            assertEquals("event '$name' type mismatch", expectedType, env.type)
        }

        val snapshot = decodeAgentsTermJson<WsServerEnvelope>(encodeMapValue(wsEvents["snapshot"]))
        assertEquals("0.3.0", snapshot.server?.version)
        assertEquals("epoch_0123456789ab", snapshot.streamEpoch)
        assertEquals(84.5, snapshot.throughput?.single()?.tokensPerSecond ?: 0.0, 0.001)

        val tabSync = decodeAgentsTermJson<WsServerEnvelope>(encodeMapValue(wsEvents["tab_sync"]))
        assertEquals("tab_abc123", tabSync.tabId)
        assertEquals("delta", tabSync.mode)
        assertEquals(7L, tabSync.syncId)
        assertEquals(5L, tabSync.seq)
        assertEquals("epoch_0123456789ab", tabSync.streamEpoch)
        assertEquals("msg_u1", tabSync.prevMessageId)
        assertEquals(true, tabSync.hasMore)
        assertEquals(2, tabSync.totalCount)
        assertEquals(1, tabSync.messages?.size)
        assertEquals(1, tabSync.artifacts?.size)

        val delta =
            decodeAgentsTermJson<WsServerEnvelope>(encodeMapValue(wsEvents["message_delta"]))
        assertEquals("All checks ", delta.textDelta)
        assertEquals("Checking...", delta.thinkingDelta)

        val tabStatus =
            decodeAgentsTermJson<WsServerEnvelope>(encodeMapValue(wsEvents["tab_status"]))
        assertEquals("tab_abc123", tabStatus.tabId)
        assertEquals("working", tabStatus.status)
        assertEquals("Running Bash: cargo test", tabStatus.statusDetail)
        assertEquals(1_700_000_010_500L, tabStatus.updatedAt)

        val ptyEvents = readObjectFixture("pty_server_control.json")
        val ready =
            decodeAgentsTermJson<PtyServerControlMessage>(encodeMapValue(ptyEvents["ready"]))
        assertEquals("ready", ready.type)
        assertEquals("pty_sess_1", ready.sessionId)
        assertEquals(120, ready.cols)
        assertEquals(512L, ready.nextSeq)
        assertEquals(true, ready.running)

        val replayEnd =
            decodeAgentsTermJson<PtyServerControlMessage>(encodeMapValue(ptyEvents["replay_end"]))
        assertEquals("replay_end", replayEnd.type)
        assertEquals(512L, replayEnd.seq)

        val exit = decodeAgentsTermJson<PtyServerControlMessage>(encodeMapValue(ptyEvents["exit"]))
        assertEquals("exit", exit.type)
        assertEquals(0, exit.exitCode)
        assertNull(exit.signal)

        val ptyErr =
            decodeAgentsTermJson<PtyServerControlMessage>(encodeMapValue(ptyEvents["error"]))
        assertEquals("error", ptyErr.type)
        assertEquals("Tab not found", ptyErr.error)
    }

    private fun tabAndMessageClientRequests(): Map<String, String> {
        val updateTabNullsAdapter =
            AgentsTermMoshi.adapter(UpdateTabRequest::class.java).serializeNulls()
        return mapOf(
            "createTab" to
                encodeAgentsTermJson(
                    CreateTabRequest(
                        agent = "claude",
                        title = "Refactor API",
                        cwd = "/home/dev/repo",
                        permissionMode = "full-access",
                        model = "sonnet",
                        systemPrompt = "Be concise",
                        shellMode = null,
                    ),
                ),
            "createPtyTab" to
                encodeAgentsTermJson(
                    CreateTabRequest(
                        agent = "shell",
                        cwd = "/home/dev/repo",
                        permissionMode = "full-access",
                        shellMode = "pty",
                    ),
                ),
            "updateTab" to
                encodeAgentsTermJson(
                    UpdateTabRequest(
                        title = "Renamed Tab",
                        cwd = "/home/dev/repo2",
                        permissionMode = "plan",
                        model = "opus",
                        systemPrompt = "Updated prompt",
                        status = "done",
                        pinned = true,
                    ),
                ),
            "updateTabPartial" to encodeAgentsTermJson(UpdateTabRequest(title = "Only Title")),
            "updateTabClearNulls" to updateTabNullsAdapter.toJson(UpdateTabRequest()),
            "sendMessage" to
                encodeAgentsTermJson(
                    SendMessageRequest(
                        text = "Check this screenshot",
                        overridePermissionMode = "plan",
                        attachments = listOf("att_0123456789abcdef"),
                        clientMutationId = "550e8400-e29b-41d4-a716-446655440000",
                    ),
                ),
            "sendStdin" to encodeAgentsTermJson(SendStdinRequest(data = "yes\n", eof = false)),
            "interruptTab" to
                encodeAgentsTermJson(
                    InterruptTabRequest(
                        processQueue = true,
                        text = "Stop and run tests",
                        overridePermissionMode = "full-access",
                        attachments = listOf("att_0123456789abcdef"),
                        clientMutationId = "550e8400-e29b-41d4-a716-446655440001",
                    ),
                ),
        )
    }

    private fun daemonDumpAndPtyClientRequests(): Map<String, String> =
        mapOf(
            "daemonUpdate" to
                encodeAgentsTermJson(
                    DaemonUpdateRequest(
                        version = "v0.3.42",
                        expectedHash = "0123456789abcdef0123456789abcdef01234567",
                        whenBusy = "defer",
                    ),
                ),
            "daemonRollback" to encodeAgentsTermJson(DaemonRollbackRequest(whenBusy = "force")),
            "publishArtifactGist" to encodeAgentsTermJson(PublishArtifactGistRequest(force = true)),
            "debugDumpUpload" to
                encodeAgentsTermJson(
                    DebugDumpUploadRequest(
                        dumpId = "dump-1",
                        createdAt = 1_700_000_001_000L,
                        note = "Repro note",
                        appVersion = "0.3.1",
                        deviceInfo = "Pixel 9",
                        connectionSummary = "100.64.0.10:7501",
                        workspaceStateJson = """{"tabs":[]}""",
                        eventsNdjson = "{\"event\":\"open\"}\n",
                        logcat = "I/App: ok",
                        lastCrash = null,
                        screenshotPngBase64 = "iVBORw0KGgo=",
                    ),
                ),
            "ptyResize" to
                encodeAgentsTermJson(PtyClientCommand(type = "resize", cols = 120, rows = 40)),
            "ptyRestart" to
                encodeAgentsTermJson(PtyClientCommand(type = "restart", cols = 100, rows = 30)),
            "tabSubscribe" to
                encodeAgentsTermJson(
                    WsTabSubscribeMessage(
                        tabId = "tab_abc123",
                        syncId = 7L,
                        streamEpoch = "epoch_0123456789ab",
                        afterSeq = 5L,
                        limit = 20,
                    ),
                ),
            "tabUnsubscribe" to encodeAgentsTermJson(WsTabUnsubscribeMessage(tabId = "tab_abc123")),
        )

    private fun skillsClientRequests(): Map<String, String> {
        val sampleSkill =
            MessageSkillInput(
                id = "html-artifacts",
                name = "HTML Artifacts",
                instructions =
                    "Create a self-contained HTML artifact via agentsterm-daemon artifact create.",
            )
        return mapOf(
            "sendMessageWithSkills" to
                encodeAgentsTermJson(
                    SendMessageRequest(
                        text = "Build a metrics dashboard",
                        overridePermissionMode = "plan",
                        skills = listOf(sampleSkill),
                    ),
                ),
            "interruptTabWithSkills" to
                encodeAgentsTermJson(
                    InterruptTabRequest(
                        processQueue = false,
                        text = "Switch to an interactive chart",
                        overridePermissionMode = "full-access",
                        skills = listOf(sampleSkill),
                    ),
                ),
        )
    }

    @Test
    fun encodesClientRequestsMatchingRustFixtures() {
        val expected = readObjectFixture("client_requests.json")
        val encoded =
            tabAndMessageClientRequests() +
                skillsClientRequests() +
                daemonDumpAndPtyClientRequests()
        assertEquals(expected.keys, encoded.keys)
        for ((key, rawJson) in encoded) {
            assertEquals("client request '$key' drifted", expected[key], parseJsonObject(rawJson))
        }
    }
}
