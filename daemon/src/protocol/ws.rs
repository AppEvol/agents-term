use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{
    ChatMessage, ClosedTabSummary, DaemonUpdateStatus, HtmlArtifact, ModelThroughput, ServerInfo,
    TabRecord, ToolCallItem,
};

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WsServerEvent {
    #[serde(rename_all = "camelCase")]
    Snapshot {
        server: ServerInfo,
        tabs: Vec<TabRecord>,
        active_tab_id: Option<String>,
        closed_tabs: Vec<ClosedTabSummary>,
        throughput: Vec<ModelThroughput>,
        ts: i64,
    },
    #[serde(rename_all = "camelCase")]
    TabCreated { tab: TabRecord },
    #[serde(rename_all = "camelCase")]
    TabUpdated { tab: TabRecord },
    #[serde(rename_all = "camelCase")]
    TabStatus {
        tab_id: String,
        status: String,
        status_detail: Option<String>,
        updated_at: i64,
    },
    #[serde(rename_all = "camelCase")]
    TabDeleted {
        tab_id: String,
        closed_tab: Option<ClosedTabSummary>,
        pruned_tab_ids: Vec<String>,
    },
    #[serde(rename_all = "camelCase")]
    MessageCreated {
        tab_id: String,
        message: ChatMessage,
    },
    #[serde(rename_all = "camelCase")]
    MessageDelta {
        tab_id: String,
        message_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        text_delta: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        thinking_delta: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    ToolUpdate {
        tab_id: String,
        message_id: String,
        tool_call: ToolCallItem,
    },
    #[serde(rename_all = "camelCase")]
    MessageUpdated {
        tab_id: String,
        message: ChatMessage,
    },
    #[serde(rename_all = "camelCase")]
    ArtifactCreated {
        tab_id: String,
        artifact: HtmlArtifact,
    },
    #[serde(rename_all = "camelCase")]
    ArtifactUpdated {
        tab_id: String,
        artifact: HtmlArtifact,
    },
    #[serde(rename_all = "camelCase")]
    ModelThroughput { throughput: Vec<ModelThroughput> },
    #[serde(rename_all = "camelCase")]
    DaemonUpdateStatus { update: DaemonUpdateStatus, ts: i64 },
    #[serde(rename_all = "camelCase")]
    AppStateRequest {
        request_id: String,
        command: String,
        args: Value,
    },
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
