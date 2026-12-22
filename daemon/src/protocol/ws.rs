//! WebSocket messages: `/ws` server events and client messages, and the PTY socket's control
//! frames. The handlers are in `server/ws.rs` and `server/pty_ws.rs`.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{
    ChatMessage, ClosedTabSummary, DaemonUpdateStatus, DesktopStatus, HostHealth, HtmlArtifact,
    ModelThroughput, PinnedMessageSummary, ReminderNote, ServerInfo, TabRecord, TabStatus,
    TabSyncMode, ToolCallItem,
};

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WsServerEvent {
    #[serde(rename_all = "camelCase")]
    Snapshot {
        #[serde(default)]
        server: ServerInfo,
        #[serde(default)]
        tabs: Vec<TabRecord>,
        #[serde(default)]
        active_tab_id: Option<String>,
        #[serde(default)]
        closed_tabs: Vec<ClosedTabSummary>,
        #[serde(default)]
        throughput: Vec<ModelThroughput>,
        #[serde(default)]
        stream_epoch: String,
        #[serde(default)]
        desktop: DesktopStatus,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        host_health: Option<HostHealth>,
        #[serde(default)]
        reminders: Vec<ReminderNote>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        pending_deleted_reminder_ids: Vec<String>,
        #[serde(default)]
        ts: i64,
    },
    #[serde(rename_all = "camelCase")]
    TabCreated { tab: TabRecord },
    #[serde(rename_all = "camelCase")]
    TabUpdated { tab: TabRecord },
    #[serde(rename_all = "camelCase")]
    TabStatus {
        tab_id: String,
        status: TabStatus,
        #[serde(default)]
        status_detail: Option<String>,
        #[serde(default)]
        updated_at: i64,
    },
    #[serde(rename_all = "camelCase")]
    TabDeleted {
        tab_id: String,
        #[serde(default)]
        closed_tab: Option<ClosedTabSummary>,
        #[serde(default)]
        pruned_tab_ids: Vec<String>,
    },
    /// Atomic response to `WsClientMessage::TabSubscribe`, enqueued on the client's WS FIFO
    /// strictly before any subsequent live frames for `tab_id`.
    #[serde(rename_all = "camelCase")]
    TabSync {
        tab_id: String,
        mode: TabSyncMode,
        #[serde(default)]
        sync_id: u64,
        tab: TabRecord,
        #[serde(default)]
        messages: Vec<ChatMessage>,
        #[serde(default)]
        artifacts: Vec<HtmlArtifact>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        pinned_messages: Vec<PinnedMessageSummary>,
        #[serde(default)]
        has_more: bool,
        #[serde(default)]
        total_count: usize,
        #[serde(default)]
        seq: u64,
        #[serde(default)]
        stream_epoch: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        prev_message_id: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    MessageCreated {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        message: ChatMessage,
    },
    #[serde(rename_all = "camelCase")]
    MessageDelta {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        message_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        text_delta: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        thinking_delta: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    ToolUpdate {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        message_id: String,
        tool_call: ToolCallItem,
    },
    #[serde(rename_all = "camelCase")]
    MessageUpdated {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        message: ChatMessage,
    },
    /// Emitted when a tab's message history is truncated from `from_message_id` onward
    /// (for example when editing an earlier user message to restart from that point).
    #[serde(rename_all = "camelCase")]
    MessagesTruncated {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        from_message_id: String,
        #[serde(default)]
        remaining_count: usize,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        pinned_messages: Vec<PinnedMessageSummary>,
    },
    #[serde(rename_all = "camelCase")]
    ArtifactCreated {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        artifact: HtmlArtifact,
    },
    #[serde(rename_all = "camelCase")]
    ArtifactUpdated {
        tab_id: String,
        #[serde(default)]
        seq: u64,
        artifact: HtmlArtifact,
    },
    #[serde(rename_all = "camelCase")]
    ModelThroughput { throughput: Vec<ModelThroughput> },
    #[serde(rename_all = "camelCase")]
    DaemonUpdateStatus {
        #[serde(default)]
        update: DaemonUpdateStatus,
        #[serde(default)]
        ts: i64,
    },
    #[serde(rename_all = "camelCase")]
    DesktopStatus {
        desktop: DesktopStatus,
        #[serde(default)]
        ts: i64,
    },
    #[serde(rename_all = "camelCase")]
    HostHealth {
        health: HostHealth,
        #[serde(default)]
        ts: i64,
    },
    #[serde(rename_all = "camelCase")]
    ReminderCreated { reminder: ReminderNote },
    #[serde(rename_all = "camelCase")]
    ReminderUpdated { reminder: ReminderNote },
    #[serde(rename_all = "camelCase")]
    ReminderDeleted { reminder_id: String },
    #[serde(rename_all = "camelCase")]
    AppStateRequest {
        request_id: String,
        command: String,
        #[serde(default)]
        args: Value,
    },
    /// Daemon-to-phone live RPC requesting the phone's current permanent notes snapshot
    /// for agent read/search/upcoming/conflict queries.
    #[serde(rename_all = "camelCase")]
    PhoneNotesRequest { request_id: String },
}

impl WsServerEvent {
    /// Returns the tab ID when this event belongs to the active-tab live-tail plane and should
    /// only be delivered to WebSocket clients currently subscribed to that tab.
    pub fn subscribed_tab_filter(&self) -> Option<&str> {
        match self {
            Self::MessageCreated { tab_id, .. }
            | Self::MessageDelta { tab_id, .. }
            | Self::ToolUpdate { tab_id, .. }
            | Self::MessageUpdated { tab_id, .. }
            | Self::MessagesTruncated { tab_id, .. }
            | Self::ArtifactCreated { tab_id, .. }
            | Self::ArtifactUpdated { tab_id, .. } => Some(tab_id.as_str()),
            _ => None,
        }
    }
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppHelloReporter {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub app_version: Option<String>,
    #[serde(default)]
    pub device: Option<String>,
    #[serde(default)]
    pub commands: Vec<String>,
    #[serde(default)]
    pub control_enabled: bool,
    #[serde(default)]
    pub control_commands: Vec<String>,
    #[serde(default)]
    pub recording_enabled: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WsClientMessage {
    #[serde(rename_all = "camelCase")]
    AppHello {
        #[serde(default)]
        reporter: Option<AppHelloReporter>,
    },
    #[serde(rename_all = "camelCase")]
    AppStateResponse {
        request_id: String,
        #[serde(default)]
        ok: bool,
        #[serde(default)]
        result: Option<Value>,
        #[serde(default)]
        error: Option<String>,
        #[serde(default)]
        code: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    SendStdin {
        tab_id: String,
        #[serde(default)]
        data: Option<String>,
        #[serde(default)]
        eof: bool,
    },
    /// Atomically subscribes this socket to `tab_id`'s live tail (replacing any prior tab
    /// subscription) and requests an in-order `tab_sync` response on the same WS FIFO queue.
    #[serde(rename_all = "camelCase")]
    TabSubscribe {
        tab_id: String,
        #[serde(default)]
        sync_id: u64,
        #[serde(default)]
        stream_epoch: Option<String>,
        #[serde(default)]
        after_seq: Option<u64>,
        #[serde(default)]
        limit: Option<usize>,
    },
    /// Clears this socket's active-tab live-tail subscription (for example on app background).
    #[serde(rename_all = "camelCase")]
    TabUnsubscribe {
        #[serde(default)]
        tab_id: Option<String>,
    },
    /// Enables or disables live `host_health` pushes for this socket while the drawer is visible.
    #[serde(rename_all = "camelCase")]
    HostHealthSubscribe {
        #[serde(default)]
        enabled: bool,
    },
    /// Phone response to `WsServerEvent::PhoneNotesRequest`.
    #[serde(rename_all = "camelCase")]
    PhoneNotesResponse {
        request_id: String,
        #[serde(default)]
        reminders: Vec<ReminderNote>,
    },
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum PtyServerControl {
    #[serde(rename_all = "camelCase")]
    Ready {
        session_id: String,
        cols: u16,
        rows: u16,
        base_seq: u64,
        next_seq: u64,
        replay_from: u64,
        truncated: bool,
        running: bool,
        exit_code: Option<i32>,
        signal: Option<i32>,
    },
    #[serde(rename_all = "camelCase")]
    ReplayEnd { seq: u64 },
    #[serde(rename_all = "camelCase")]
    Exit {
        exit_code: Option<i32>,
        signal: Option<i32>,
    },
    #[serde(rename_all = "camelCase")]
    Error { error: String },
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum PtyClientCommand {
    #[serde(rename_all = "camelCase")]
    Resize { cols: u16, rows: u16 },
    #[serde(rename_all = "camelCase")]
    Restart {
        #[serde(default)]
        cols: Option<u16>,
        #[serde(default)]
        rows: Option<u16>,
    },
}
