package com.appevol.agentsterm.data

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class DebugEvent(
    val ts: Long,
    val isoTime: String,
    val category: String,
    val event: String,
    val detail: String,
    val payload: String? = null,
    val requestId: String? = null,
)

@JsonClass(generateAdapter = true)
data class AvailableAgentCapability(
    val type: String,
    val name: String,
    val available: Boolean,
)

@JsonClass(generateAdapter = true)
data class ServerCapabilitiesSnapshot(
    val supportsPtyShell: Boolean = false,
    val pty: PtyCapabilities = PtyCapabilities(),
    val attachments: AttachmentLimits = AttachmentLimits(),
    val artifacts: ArtifactCapabilities = ArtifactCapabilities(),
    val skills: SkillsCapabilities = SkillsCapabilities(),
    val agents: List<AvailableAgentCapability> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class PtyScrollbarTelemetry(
    val offset: Int = 0,
    val len: Int = 0,
    val total: Int = 0,
)

/** Privacy-safe PTY session metadata exposed in `state.workspace.ptySessions` (zero raw bytes). */
@JsonClass(generateAdapter = true)
data class PtySessionTelemetry(
    val connectionState: String,
    val cols: Int = 0,
    val rows: Int = 0,
    val isAlternateScreen: Boolean = false,
    val isReplaying: Boolean = false,
    val exitCode: Int? = null,
    val exitSignal: Int? = null,
    val isPasswordInput: Boolean = false,
    val scrollbar: PtyScrollbarTelemetry? = null,
    val appliedSeq: Long = 0L,
)

@JsonClass(generateAdapter = true)
data class SanitizedWorkspaceSnapshot(
    val host: String,
    val port: Int,
    val hasToken: Boolean,
    val connectionState: String,
    val connectionError: String? = null,
    val bannerMessage: String? = null,
    val serverHostname: String? = null,
    val serverVersion: String? = null,
    val serverProtocolVersion: Int? = null,
    val selectedTabId: String? = null,
    val loadingTabIds: List<String> = emptyList(),
    val syncedTabIds: List<String> = emptyList(),
    val historyErrorsByTab: Map<String, String> = emptyMap(),
    val hasMoreBeforeByTab: Map<String, Boolean> = emptyMap(),
    val tabs: List<TabRecord> = emptyList(),
    val activeTabMessages: List<ChatMessage> = emptyList(),
    val messageCountsByTab: Map<String, Int> = emptyMap(),
    val serverCapabilities: ServerCapabilitiesSnapshot? = null,
    val ptySessions: Map<String, PtySessionTelemetry>? = null,
)
