package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AckReminderHandoffRequest
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.AppHelloReporter
import com.appevol.agentsterm.data.ArtifactsResponse
import com.appevol.agentsterm.data.AttachReminderHtmlArtifactRequest
import com.appevol.agentsterm.data.AttachTabNotesRequest
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.CheckConflictsRequest
import com.appevol.agentsterm.data.CheckConflictsResponse
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.ConflictKind
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonRollbackRequest
import com.appevol.agentsterm.data.DaemonUpdatePhase
import com.appevol.agentsterm.data.DaemonUpdateRequest
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteReminderResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.EditMessageRequest
import com.appevol.agentsterm.data.ErrorResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PtyClientCommand
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.PublishArtifactGistRequest
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.RawJson
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderMediaResponse
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.RemindersResponse
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.SendStdinRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.SingleArtifactResponse
import com.appevol.agentsterm.data.SingleMessageResponse
import com.appevol.agentsterm.data.SingleReminderResponse
import com.appevol.agentsterm.data.SingleTabResponse
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.TabsResponse
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.UpcomingRemindersResponse
import com.appevol.agentsterm.data.UpdateMessageRequest
import com.appevol.agentsterm.data.UpdateQueuedMessageRequest
import com.appevol.agentsterm.data.UpdateReminderRequest
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.Weekday
import com.appevol.agentsterm.data.WhenBusy
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.decodePtyServerControl
import com.appevol.agentsterm.data.decodeWsServerEvent
import com.appevol.agentsterm.data.effectiveActiveTurnCount
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isPendingRestart
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import com.appevol.agentsterm.data.supportsGistPublish
import com.appevol.agentsterm.data.supportsSelfUpdate
import com.appevol.agentsterm.desktop.DESKTOP_STREAM_ACK
import com.appevol.agentsterm.desktop.DESKTOP_TILE_HEADER_BYTES
import com.appevol.agentsterm.desktop.DesktopTile
import com.appevol.agentsterm.desktop.desktopKeyMessage
import com.appevol.agentsterm.desktop.desktopPointerMessage
import com.appevol.agentsterm.desktop.parseDesktopTile
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.Types
import java.io.File
import okio.ByteString.Companion.decodeHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
        assertEquals(AgentKind.Claude, info.agents[0].type)
        assertEquals("Claude", info.agents[0].label)
        assertEquals(AgentKind.Shell, info.agents[1].type)
        assertEquals("Shell", info.agents[1].label)
        assertTrue(info.supportsSelfUpdate)
        assertEquals(5, info.skills.maxPerMessage)
        assertEquals(16_384, info.skills.maxInstructionBytes)
        assertTrue(info.supportsGistPublish)
        assertEquals(25 * 1024 * 1024L, info.attachments.maxBytes)
        assertTrue(info.attachments.allowAnyFile)
        assertEquals(1000, info.reminders.maxNotes)
        assertEquals(16, info.reminders.maxMediaPerNote)
        assertEquals(8 * 1024 * 1024L, info.reminders.maxImageBytes)
        assertEquals(2 * 1024 * 1024L, info.reminders.maxHtmlBytes)

        val update =
            decodeAgentsTermJson<DaemonUpdateStatus>(readFixture("daemon_update_status.json"))
        assertEquals(DaemonUpdatePhase.PendingRestart, update.state)
        assertEquals(WhenBusy.DEFER, update.whenBusy)
        assertEquals(listOf("tab_abc123"), update.activeTabIds)
        assertEquals(1, update.effectiveActiveTurnCount)
        assertTrue(update.isPendingRestart)

        val models =
            decodeAgentsTermJson<AgentModelsResponse>(readFixture("agent_models_response.json"))
        assertEquals(AgentKind.Claude, models.agent)
        assertEquals("sonnet", models.defaultModel)
        assertEquals(1, models.models.size)

        val usage =
            decodeAgentsTermJson<AgentUsageResponse>(readFixture("agent_usage_response.json"))
        assertEquals(AgentKind.Claude, usage.agent)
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
        assertEquals(listOf("note_0123456789abcdef"), single.tab.attachedNoteIds)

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
        assertEquals("msg_a1", revived.pinnedMessages.single().id)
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
        assertEquals("msg_a0", userMsg.replyTo?.messageId)
        assertEquals(MessageRole.ASSISTANT, userMsg.replyTo?.role)
        assertEquals("Earlier summary to follow up on.", userMsg.replyTo?.preview)

        val assistantMsg = transcript.messages[1]
        assertTrue(assistantMsg.pinned)
        assertEquals(1_700_000_007_000L, assistantMsg.pinnedAt)
        assertEquals("msg_a1", transcript.pinnedMessages.single().id)
        assertEquals(1_700_000_007_000L, transcript.pinnedMessages.single().pinnedAt)
        assertEquals(MessageSegmentType.TOOL, assistantMsg.segments[1].type)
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
        assertEquals(false, fsList.truncated)
        assertEquals(1, fsList.totalCount)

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

        val singleMessage =
            decodeAgentsTermJson<SingleMessageResponse>(readFixture("single_message_response.json"))
        assertEquals("msg_a1", singleMessage.message.id)
        assertTrue(singleMessage.message.pinned)
        assertEquals(1_700_000_007_000L, singleMessage.message.pinnedAt)

        val published =
            decodeAgentsTermJson<PublishArtifactGistResponse>(
                readFixture("publish_artifact_gist_response.json"),
            )
        assertEquals("a1b2c3d4e5f60718", published.gistId)
        assertFalse(published.alreadyPublished)
    }

    @Test
    fun decodesReminderAndScheduleFixtures() {
        val list = decodeAgentsTermJson<RemindersResponse>(readFixture("reminders_response.json"))
        assertEquals(2, list.reminders.size)
        val camp = list.reminders[0]
        assertEquals("note_0123456789abcdef", camp.id)
        assertEquals(NoteStatus.ACTIVE, camp.status)
        assertTrue(camp.pinned)
        assertEquals(AlertType.ALARM, camp.alert.alertType)
        assertEquals(listOf(15), camp.alert.leadMinutes)
        assertEquals(2, camp.media.size)
        assertEquals(NoteMediaKind.IMAGE, camp.media[0].kind)
        assertEquals(NoteMediaKind.HTML_ARTIFACT, camp.media[1].kind)
        assertEquals("tab_abc123", camp.lockedByTabId)
        assertEquals(2, camp.schedule?.rules?.size)
        val firstRule = camp.schedule?.rules?.first() as ScheduleRule.Weekly
        assertEquals(listOf(Weekday.TUE, Weekday.THU), firstRule.days)

        val allRules = list.reminders[1].schedule?.rules.orEmpty()
        assertEquals(6, allRules.size)
        assertTrue(allRules[0] is ScheduleRule.Once)
        assertTrue(allRules[1] is ScheduleRule.Dates)
        assertTrue(allRules[2] is ScheduleRule.Daily)
        assertTrue(allRules[3] is ScheduleRule.MonthlyDay)
        assertTrue(allRules[4] is ScheduleRule.MonthlyNthWeekday)
        assertTrue(allRules[5] is ScheduleRule.Yearly)

        val single =
            decodeAgentsTermJson<SingleReminderResponse>(
                readFixture("single_reminder_response.json"),
            )
        assertEquals("note_0123456789abcdef", single.reminder.id)
        assertEquals(ConflictKind.OVERLAP, single.conflicts.single().kind)

        val deleted =
            decodeAgentsTermJson<DeleteReminderResponse>(
                readFixture("delete_reminder_response.json"),
            )
        assertTrue(deleted.ok)
        assertEquals("note_0123456789abcdef", deleted.deletedId)

        val mediaResp =
            decodeAgentsTermJson<ReminderMediaResponse>(readFixture("reminder_media_response.json"))
        assertEquals("med_0123456789abcdef", mediaResp.media.id)

        val upcoming =
            decodeAgentsTermJson<UpcomingRemindersResponse>(
                readFixture("upcoming_reminders_response.json"),
            )
        assertEquals(1, upcoming.occurrences.size)
        assertEquals(AlertType.ALARM, upcoming.occurrences.single().alertType)

        val conflicts =
            decodeAgentsTermJson<CheckConflictsResponse>(
                readFixture("check_conflicts_response.json"),
            )
        assertEquals("note_fedcba9876543210", conflicts.conflicts.single().otherNoteId)

        val tabNotes =
            decodeAgentsTermJson<TabNotesMutationResponse>(
                readFixture("tab_notes_mutation_response.json"),
            )
        assertEquals("tab_abc123", tabNotes.tab.id)
        assertEquals("note_0123456789abcdef", tabNotes.reminders.single().id)
    }

    @Test
    fun decodesDesktopStatusFixturesAndParsesTheStreamFixture() {
        val running = decodeAgentsTermJson<DesktopStatus>(readFixture("desktop_status.json"))
        assertEquals(DesktopState.RUNNING, running.state)
        assertEquals(1280 to 720, running.width to running.height)
        assertEquals(":1", running.display)
        assertEquals("http://127.0.0.1:9222", running.browserDebugUrl)
        val unavailable =
            decodeAgentsTermJson<DesktopStatus>(readFixture("desktop_status_unavailable.json"))
        assertEquals(DesktopState.UNAVAILABLE, unavailable.state)
        assertEquals("The desktop needs TigerVNC on the VM.", unavailable.detail)
        assertEquals(0, unavailable.width)

        val hostHealthDetails =
            decodeAgentsTermJson<HostHealthDetailsResponse>(readFixture("host_health_details.json"))
        assertEquals(8, hostHealthDetails.health.cpuCores)
        assertEquals(HostHealthLevel.NORMAL, hostHealthDetails.health.cpuLevel)
        assertEquals(3, hostHealthDetails.health.history?.size)
        assertEquals(3_408_486_047_744L, hostHealthDetails.diskTotalBytes)
        assertEquals(2_968_681_394_176L, hostHealthDetails.diskAvailableBytes)
        assertEquals(2, hostHealthDetails.topCpuProcesses.size)
        assertEquals(2, hostHealthDetails.topMemoryProcesses.size)
        assertEquals("cargo", hostHealthDetails.topCpuProcesses.first().name)
        assertEquals("node", hostHealthDetails.topMemoryProcesses.first().name)

        // The stream is binary, so its fixture holds the bytes the daemon writes as hex.
        val stream = readObjectFixture("desktop_stream.json")
        val expected = stream["tile"] as Map<*, *>
        fun field(name: String) = (expected[name] as Number).toInt()
        val header = (expected["headerHex"] as String).decodeHex()
        val message = okio.Buffer().write(header).writeByte(0xFF).writeByte(0xD8).readByteString()
        assertEquals(DESKTOP_TILE_HEADER_BYTES, header.size)
        assertEquals(
            DesktopTile(
                screenWidth = field("screenWidth"),
                screenHeight = field("screenHeight"),
                x = field("x"),
                y = field("y"),
                width = field("width"),
                height = field("height"),
                isLastOfUpdate = expected["lastOfUpdate"] as Boolean,
            ),
            parseDesktopTile(message),
        )
        assertEquals(stream["ackHex"], DESKTOP_STREAM_ACK.hex())
        // Input goes the other way: the app writes these bytes and the daemon parses them.
        val pointer = stream["pointer"] as Map<*, *>
        fun Map<*, *>.int(name: String) = (this[name] as Number).toInt()
        assertEquals(
            pointer["hex"],
            desktopPointerMessage(pointer.int("buttons"), pointer.int("x"), pointer.int("y")).hex(),
        )
        val key = stream["key"] as Map<*, *>
        assertEquals(key["hex"], desktopKeyMessage(key["down"] as Boolean, key.int("keysym")).hex())
    }

    @Test
    fun decodesAllWsServerEventsAndPtyControlFixturesAsSealedSubtypes() {
        val wsEvents = readObjectFixture("ws_events.json")
        val expectedSubtypes: Map<String, Class<out WsServerEvent>> =
            mapOf(
                "snapshot" to WsServerEvent.Snapshot::class.java,
                "tab_created" to WsServerEvent.TabCreated::class.java,
                "tab_updated" to WsServerEvent.TabUpdated::class.java,
                "tab_status" to WsServerEvent.TabStatus::class.java,
                "tab_deleted" to WsServerEvent.TabDeleted::class.java,
                "tab_sync" to WsServerEvent.TabSync::class.java,
                "message_created" to WsServerEvent.MessageCreated::class.java,
                "message_delta" to WsServerEvent.MessageDelta::class.java,
                "tool_update" to WsServerEvent.ToolUpdate::class.java,
                "message_updated" to WsServerEvent.MessageUpdated::class.java,
                "messages_truncated" to WsServerEvent.MessagesTruncated::class.java,
                "artifact_created" to WsServerEvent.ArtifactCreated::class.java,
                "artifact_updated" to WsServerEvent.ArtifactUpdated::class.java,
                "model_throughput" to WsServerEvent.ModelThroughput::class.java,
                "daemon_update_status" to WsServerEvent.DaemonUpdateStatus::class.java,
                "desktop_status" to WsServerEvent.DesktopStatus::class.java,
                "host_health" to WsServerEvent.HostHealth::class.java,
                "reminder_created" to WsServerEvent.ReminderCreated::class.java,
                "reminder_updated" to WsServerEvent.ReminderUpdated::class.java,
                "reminder_deleted" to WsServerEvent.ReminderDeleted::class.java,
                "app_state_request" to WsServerEvent.AppStateRequest::class.java,
                "phone_notes_request" to WsServerEvent.PhoneNotesRequest::class.java,
            )
        assertEquals(expectedSubtypes.keys, wsEvents.keys)

        val decoded = expectedSubtypes.mapValues { (name, expectedClass) ->
            val event = decodeWsServerEvent(encodeMapValue(wsEvents[name]))
            assertEquals(
                "event '$name' decoded to unexpected subtype",
                expectedClass,
                event::class.java,
            )
            event
        }

        val snapshot = decoded["snapshot"] as WsServerEvent.Snapshot
        assertEquals("0.3.0", snapshot.server.version)
        assertEquals("epoch_0123456789ab", snapshot.streamEpoch)
        assertEquals(84.5, snapshot.throughput.single().tokensPerSecond, 0.001)
        assertEquals("note_0123456789abcdef", snapshot.reminders.single().id)

        val tabCreated = decoded["tab_created"] as WsServerEvent.TabCreated
        assertEquals("tab_abc123", tabCreated.tab.id)

        val tabUpdated = decoded["tab_updated"] as WsServerEvent.TabUpdated
        assertEquals("tab_abc123", tabUpdated.tab.id)

        val tabDeleted = decoded["tab_deleted"] as WsServerEvent.TabDeleted
        assertEquals("tab_closed1", tabDeleted.tabId)
        assertEquals("tab_closed1", tabDeleted.closedTab?.id)

        val tabSync = decoded["tab_sync"] as WsServerEvent.TabSync
        assertEquals("tab_abc123", tabSync.tabId)
        assertEquals(TabSyncMode.DELTA, tabSync.mode)
        assertEquals(7L, tabSync.syncId)
        assertEquals(5L, tabSync.seq)
        assertEquals("epoch_0123456789ab", tabSync.streamEpoch)
        assertEquals("msg_u1", tabSync.prevMessageId)
        assertTrue(tabSync.hasMore)
        assertEquals(2, tabSync.totalCount)
        assertEquals(1, tabSync.messages.size)
        assertEquals(1, tabSync.artifacts.size)
        assertEquals("msg_a1", tabSync.pinnedMessages.single().id)

        val messageCreated = decoded["message_created"] as WsServerEvent.MessageCreated
        assertEquals("msg_u1", messageCreated.message.id)

        val delta = decoded["message_delta"] as WsServerEvent.MessageDelta
        assertEquals("All checks ", delta.textDelta)
        assertEquals("Checking...", delta.thinkingDelta)

        val toolUpdate = decoded["tool_update"] as WsServerEvent.ToolUpdate
        assertEquals("tool_1", toolUpdate.toolCall.id)

        val messageUpdated = decoded["message_updated"] as WsServerEvent.MessageUpdated
        assertEquals("msg_a1", messageUpdated.message.id)

        val messagesTruncated = decoded["messages_truncated"] as WsServerEvent.MessagesTruncated
        assertEquals("tab_abc123", messagesTruncated.tabId)
        assertEquals("msg_u1", messagesTruncated.fromMessageId)
        assertEquals(2, messagesTruncated.remainingCount)
        assertEquals("msg_a1", messagesTruncated.pinnedMessages.single().id)

        val artifactCreated = decoded["artifact_created"] as WsServerEvent.ArtifactCreated
        assertEquals("art_0123456789abcdef", artifactCreated.artifact.id)

        val artifactUpdated = decoded["artifact_updated"] as WsServerEvent.ArtifactUpdated
        assertEquals("art_0123456789abcdef", artifactUpdated.artifact.id)

        val throughput = decoded["model_throughput"] as WsServerEvent.ModelThroughput
        assertEquals(AgentKind.Claude, throughput.throughput.single().agent)

        val updateStatus = decoded["daemon_update_status"] as WsServerEvent.DaemonUpdateStatus
        assertEquals(DaemonUpdatePhase.PendingRestart, updateStatus.update.state)

        val reminderCreated = decoded["reminder_created"] as WsServerEvent.ReminderCreated
        assertEquals("note_0123456789abcdef", reminderCreated.reminder.id)

        val reminderUpdated = decoded["reminder_updated"] as WsServerEvent.ReminderUpdated
        assertEquals("note_0123456789abcdef", reminderUpdated.reminder.id)

        val reminderDeleted = decoded["reminder_deleted"] as WsServerEvent.ReminderDeleted
        assertEquals("note_0123456789abcdef", reminderDeleted.reminderId)

        val appStateReq = decoded["app_state_request"] as WsServerEvent.AppStateRequest
        assertEquals("req_1234abcd", appStateReq.requestId)
        assertEquals("state", appStateReq.command)

        val phoneNotesReq = decoded["phone_notes_request"] as WsServerEvent.PhoneNotesRequest
        assertEquals("nreq_1234abcd", phoneNotesReq.requestId)

        val tabStatus = decoded["tab_status"] as WsServerEvent.TabStatus
        assertEquals("tab_abc123", tabStatus.tabId)
        assertEquals(TabStatus.WORKING, tabStatus.status)
        assertEquals("Running Bash: cargo test", tabStatus.statusDetail)
        assertEquals(1_700_000_010_500L, tabStatus.updatedAt)

        val ptyEvents = readObjectFixture("pty_server_control.json")
        assertEquals(setOf("ready", "replay_end", "exit", "error"), ptyEvents.keys)

        val ready = decodePtyServerControl(encodeMapValue(ptyEvents["ready"]))
        assertTrue(ready is PtyServerControl.Ready)
        ready as PtyServerControl.Ready
        assertEquals("pty_sess_1", ready.sessionId)
        assertEquals(120, ready.cols)
        assertEquals(512L, ready.nextSeq)
        assertTrue(ready.running)

        val replayEnd = decodePtyServerControl(encodeMapValue(ptyEvents["replay_end"]))
        assertTrue(replayEnd is PtyServerControl.ReplayEnd)
        assertEquals(512L, (replayEnd as PtyServerControl.ReplayEnd).seq)

        val exit = decodePtyServerControl(encodeMapValue(ptyEvents["exit"]))
        assertTrue(exit is PtyServerControl.Exit)
        exit as PtyServerControl.Exit
        assertEquals(0, exit.exitCode)
        assertNull(exit.signal)

        val ptyErr = decodePtyServerControl(encodeMapValue(ptyEvents["error"]))
        assertTrue(ptyErr is PtyServerControl.Error)
        assertEquals("Tab not found", (ptyErr as PtyServerControl.Error).error)
    }

    private fun tabAndMessageClientRequests(): Map<String, String> {
        val updateTabNullsAdapter =
            AgentsTermMoshi.adapter(UpdateTabRequest::class.java).serializeNulls()
        return mapOf(
            "createTab" to
                encodeAgentsTermJson(
                    CreateTabRequest(
                        agent = AgentKind.Claude,
                        title = "Refactor API",
                        cwd = "/home/dev/repo",
                        permissionMode = PermissionMode.FULL_ACCESS,
                        model = "sonnet",
                        systemPrompt = "Be concise",
                        shellMode = null,
                    ),
                ),
            "createPtyTab" to
                encodeAgentsTermJson(
                    CreateTabRequest(
                        agent = AgentKind.Shell,
                        cwd = "/home/dev/repo",
                        permissionMode = PermissionMode.FULL_ACCESS,
                        shellMode = ShellMode.PTY,
                    ),
                ),
            "updateTab" to
                encodeAgentsTermJson(
                    UpdateTabRequest(
                        title = "Renamed Tab",
                        cwd = "/home/dev/repo2",
                        permissionMode = PermissionMode.PLAN,
                        model = "opus",
                        systemPrompt = "Updated prompt",
                        status = TabStatus.DONE,
                        pinned = true,
                        interruptedByRestart = false,
                    ),
                ),
            "updateTabPartial" to encodeAgentsTermJson(UpdateTabRequest(title = "Only Title")),
            "updateTabClearNulls" to updateTabNullsAdapter.toJson(UpdateTabRequest()),
            "sendMessage" to
                encodeAgentsTermJson(
                    SendMessageRequest(
                        text = "Check this screenshot",
                        overridePermissionMode = PermissionMode.PLAN,
                        attachments = listOf("att_0123456789abcdef"),
                        replyToMessageId = "msg_a0",
                        clientMutationId = "550e8400-e29b-41d4-a716-446655440000",
                    ),
                ),
            "updateMessage" to encodeAgentsTermJson(UpdateMessageRequest(pinned = true)),
            "editMessage" to
                encodeAgentsTermJson(
                    EditMessageRequest(
                        text = "Updated prompt",
                        overridePermissionMode = PermissionMode.PLAN,
                        attachments = listOf("att_0123456789abcdef"),
                        replyToMessageId = "msg_a0",
                        clientMutationId = "550e8400-e29b-41d4-a716-446655440009",
                    ),
                ),
            "updateQueuedMessage" to
                encodeAgentsTermJson(
                    UpdateQueuedMessageRequest(
                        text = "Updated queued prompt",
                        attachments = listOf("att_0123456789abcdef"),
                        replyToMessageId = "msg_a0",
                    ),
                ),
            "sendStdin" to encodeAgentsTermJson(SendStdinRequest(data = "yes\n", eof = false)),
            "interruptTab" to
                encodeAgentsTermJson(
                    InterruptTabRequest(
                        processQueue = true,
                        text = "Stop and run tests",
                        overridePermissionMode = PermissionMode.FULL_ACCESS,
                        attachments = listOf("att_0123456789abcdef"),
                        clientMutationId = "550e8400-e29b-41d4-a716-446655440001",
                    ),
                ),
        )
    }

    private fun daemonDumpAndWsClientRequests(): Map<String, String> =
        mapOf(
            "daemonUpdate" to
                encodeAgentsTermJson(
                    DaemonUpdateRequest(
                        version = "v0.3.42",
                        expectedHash = "0123456789abcdef0123456789abcdef01234567",
                        whenBusy = WhenBusy.DEFER,
                    ),
                ),
            "daemonRollback" to
                encodeAgentsTermJson(DaemonRollbackRequest(whenBusy = WhenBusy.FORCE)),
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
            // Encode concrete sealed subtypes directly (without widening) to verify
            // encodeAgentsTermJson always emits the polymorphic "type" discriminator.
            "ptyResize" to encodeAgentsTermJson(PtyClientCommand.Resize(cols = 120, rows = 40)),
            "ptyRestart" to encodeAgentsTermJson(PtyClientCommand.Restart(cols = 100, rows = 30)),
            "tabSubscribe" to
                encodeAgentsTermJson(
                    WsClientMessage.TabSubscribe(
                        tabId = "tab_abc123",
                        syncId = 7L,
                        streamEpoch = "epoch_0123456789ab",
                        afterSeq = 5L,
                        limit = 20,
                    ),
                ),
            "tabUnsubscribe" to
                encodeAgentsTermJson(WsClientMessage.TabUnsubscribe(tabId = "tab_abc123")),
            "hostHealthSubscribe" to
                encodeAgentsTermJson(WsClientMessage.HostHealthSubscribe(enabled = true)),
            "appHello" to
                encodeAgentsTermJson(
                    WsClientMessage.AppHello(
                        reporter =
                            AppHelloReporter(
                                enabled = true,
                                appVersion = "0.3.1",
                                device = "Pixel 9",
                                commands = listOf("state", "logs"),
                                controlEnabled = true,
                                controlCommands = listOf("tap", "type"),
                                recordingEnabled = false,
                            ),
                    ),
                ),
            "appStateResponse" to
                encodeAgentsTermJson(
                    WsClientMessage.AppStateResponse(
                        requestId = "req_1234abcd",
                        ok = true,
                        result = RawJson("""{"ready":true}"""),
                    ),
                ),
            "appStateResponseError" to
                encodeAgentsTermJson(
                    WsClientMessage.AppStateResponse(
                        requestId = "req_1234abcd",
                        ok = false,
                        error = "Control disabled",
                        code = "control_disabled",
                    ),
                ),
            "wsSendStdin" to
                encodeAgentsTermJson(
                    WsClientMessage.SendStdin(
                        tabId = "tab_abc123",
                        data = "yes\n",
                        eof = false,
                    ),
                ),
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
                        overridePermissionMode = PermissionMode.PLAN,
                        skills = listOf(sampleSkill),
                    ),
                ),
            "interruptTabWithSkills" to
                encodeAgentsTermJson(
                    InterruptTabRequest(
                        processQueue = false,
                        text = "Switch to an interactive chart",
                        overridePermissionMode = PermissionMode.FULL_ACCESS,
                        skills = listOf(sampleSkill),
                    ),
                ),
        )
    }

    private fun reminderClientRequests(): Map<String, String> {
        val updateReminderNullsAdapter =
            AgentsTermMoshi.adapter(UpdateReminderRequest::class.java).serializeNulls()
        val campSchedule =
            ReminderSchedule(
                timezone = "America/Denver",
                rules =
                    listOf(
                        ScheduleRule.Weekly(
                            interval = 1,
                            days = listOf(Weekday.TUE, Weekday.THU),
                            times = listOf("15:00"),
                        ),
                        ScheduleRule.Weekly(
                            interval = 1,
                            days = listOf(Weekday.FRI),
                            times = listOf("17:00"),
                        ),
                    ),
                startDate = "2026-06-15",
                endDate = "2026-08-14",
                excludeDates = listOf("2026-07-04"),
            )
        return mapOf(
            "createReminder" to
                encodeAgentsTermJson(
                    CreateReminderRequest(
                        title = "Summer camp pickup",
                        body = "Pick up at North Entrance.",
                        tags = listOf("camp", "kids"),
                        location = "Boulder Community Park",
                        durationMinutes = 30,
                        schedule = campSchedule,
                        alert =
                            AlertConfig(
                                alertType = AlertType.ALARM,
                                snoozeMinutes = 10,
                                autoSilenceMinutes = 10,
                                vibrate = true,
                                leadMinutes = listOf(15),
                            ),
                        sourceTabId = "tab_abc123",
                        sourceMessageId = "msg_a1",
                    ),
                ),
            "updateReminder" to
                encodeAgentsTermJson(
                    UpdateReminderRequest(
                        title = "Updated pickup",
                        location = "South Entrance",
                        actorTabId = "tab_abc123",
                    ),
                ),
            "updateReminderClearNulls" to
                updateReminderNullsAdapter.toJson(UpdateReminderRequest()),
            "ackReminder" to
                encodeAgentsTermJson(
                    AckReminderRequest(
                        action = ReminderAckAction.SNOOZE,
                        snoozeMinutes = 15,
                    ),
                ),
            "attachReminderHtmlArtifact" to
                encodeAgentsTermJson(
                    AttachReminderHtmlArtifactRequest(
                        tabId = "tab_abc123",
                        artifactId = "art_0123456789abcdef",
                        actorTabId = "tab_abc123",
                    ),
                ),
            "checkConflicts" to
                encodeAgentsTermJson(
                    CheckConflictsRequest(
                        schedule = campSchedule,
                        durationMinutes = 30,
                        bufferMinutes = 15,
                    ),
                ),
            "attachTabNotes" to
                encodeAgentsTermJson(
                    AttachTabNotesRequest(noteIds = listOf("note_0123456789abcdef")),
                ),
            "ackReminderHandoff" to
                encodeAgentsTermJson(
                    AckReminderHandoffRequest(
                        updatedAt = 1_781_500_000_000L,
                        deleted = false,
                    ),
                ),
            "phoneNotesResponse" to
                encodeAgentsTermJson(
                    WsClientMessage.PhoneNotesResponse(
                        requestId = "nreq_1234abcd",
                        reminders =
                            listOf(
                                ReminderNote(
                                    id = "note_0123456789abcdef",
                                    title = "Groceries",
                                    body = "- Milk",
                                    createdAt = 1_700_000_010_000L,
                                    updatedAt = 1_700_000_020_000L,
                                ),
                            ),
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
                daemonDumpAndWsClientRequests() +
                reminderClientRequests()
        assertEquals(expected.keys, encoded.keys)
        for ((key, rawJson) in encoded) {
            assertEquals("client request '$key' drifted", expected[key], parseJsonObject(rawJson))
        }
    }

    @Test
    fun openEnumsSerializeAsPlainStringsDirectlyAndInsideMaps() {
        val gemini = AgentKind.fromWireValue("gemini")
        val futurePhase = DaemonUpdatePhase.fromWireValue("future_phase")

        assertEquals("\"claude\"", encodeAgentsTermJson(AgentKind.Claude))
        assertEquals("\"gemini\"", encodeAgentsTermJson(gemini))
        assertEquals("\"idle\"", encodeAgentsTermJson(DaemonUpdatePhase.Idle))
        assertEquals("\"future_phase\"", encodeAgentsTermJson(futurePhase))

        val mapJson =
            encodeAgentsTermJson<Map<String, Any?>>(
                mapOf(
                    "knownAgent" to AgentKind.Claude,
                    "otherAgent" to gemini,
                    "knownPhase" to DaemonUpdatePhase.Idle,
                    "unknownPhase" to futurePhase,
                ),
            )
        val parsed = parseJsonObject(mapJson)
        assertEquals("claude", parsed["knownAgent"])
        assertEquals("gemini", parsed["otherAgent"])
        assertEquals("idle", parsed["knownPhase"])
        assertEquals("future_phase", parsed["unknownPhase"])
    }

    @Test
    fun openEnumsPreserveCanonicalSingletonsAndLabelResolution() {
        assertSame(AgentKind.Shell, AgentKind.fromWireValue("shell"))
        assertSame(AgentKind.Claude, AgentKind.fromWireValue("claude"))
        assertSame(DaemonUpdatePhase.Idle, DaemonUpdatePhase.fromWireValue("idle"))
        assertSame(
            DaemonUpdatePhase.PendingRestart,
            DaemonUpdatePhase.fromWireValue("pending_restart"),
        )

        val gemini = AgentKind.fromWireValue("gemini")
        assertTrue(gemini is AgentKind.Other)
        assertEquals("gemini", gemini.wireValue)

        val tab = TabRecord(id = "t1", title = "Gemini", agent = gemini, cwd = "/tmp")
        val agents =
            listOf(
                AvailableAgentInfo(
                    type = gemini,
                    name = "Gemini CLI",
                    label = "Gemini",
                    available = true,
                ),
            )
        assertEquals("Gemini", tab.agentLabel(agents))
        assertEquals("gemini", tab.agentLabel(emptyList()))
    }

    @Test
    fun wsServerEventHandlesUnknownVariantsInAnyKeyOrderAndRejectsMalformedFrames() {
        val unknownFirst =
            decodeWsServerEvent(
                """{"type":"future_event","count":3,"nested":{"k":[1,{"a":true}]}}""",
            )
        assertEquals(WsServerEvent.Unknown("future_event"), unknownFirst)

        val unknownMiddle =
            decodeWsServerEvent(
                """{"nested":{"x":[1,2]},"type":"future_middle","flag":false}""",
            )
        assertEquals(WsServerEvent.Unknown("future_middle"), unknownMiddle)

        val unknownLast =
            decodeWsServerEvent(
                """{"items":[{"a":1},{"b":[true,null]}],"type":"future_last"}""",
            )
        assertEquals(WsServerEvent.Unknown("future_last"), unknownLast)

        val state = WorkspaceState(selectedTabId = "tab-1")
        assertSame(state, reduceWorkspaceEvent(state, unknownFirst))

        val malformedFrames =
            listOf(
                "{}",
                """{"type":null}""",
                """{"type":123}""",
                """{"type":true}""",
                """{"type":["snapshot"]}""",
                "[]",
                "\"snapshot\"",
                "42",
            )
        for (raw in malformedFrames) {
            try {
                decodeWsServerEvent(raw)
                fail("Expected JsonDataException for malformed WS frame: $raw")
            } catch (_: JsonDataException) {
                // Expected.
            }
        }
    }

    @Test
    fun ptyServerControlHandlesUnknownVariantsAndRejectsMalformedFrames() {
        val unknown =
            decodePtyServerControl(
                """{"payload":{"metrics":[1,2,3]},"type":"future_pty_notice","seq":9}""",
            )
        assertEquals(PtyServerControl.Unknown("future_pty_notice"), unknown)

        val malformedFrames =
            listOf(
                "{}",
                """{"type":null}""",
                """{"type":123}""",
                "[]",
                "\"ready\"",
            )
        for (raw in malformedFrames) {
            try {
                decodePtyServerControl(raw)
                fail("Expected JsonDataException for malformed PTY frame: $raw")
            } catch (_: JsonDataException) {
                // Expected.
            }
        }
    }

    @Test
    fun daemonUpdateStatusDecodesUnknownStateAndUnknownWhenBusyGracefully() {
        val status =
            decodeAgentsTermJson<DaemonUpdateStatus>(
                """{"state":"rolling_canary","whenBusy":"unknown_policy","detail":"New phase"}""",
            )
        assertEquals(DaemonUpdatePhase.fromWireValue("rolling_canary"), status.state)
        assertTrue(status.state is DaemonUpdatePhase.Unknown)
        assertNull(status.whenBusy)
        assertEquals("New phase", status.detail)
    }
}
