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
)
