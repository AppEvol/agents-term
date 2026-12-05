//! Typed wire and domain models shared across the daemon's HTTP routes, WebSocket events,
//! PTY control frames, on-disk store, and coding-agent harnesses.
//!
//! Keep all serialized field names and nullability backward compatible with released Android
//! builds (`app/src/main/java/com/appevol/agentsterm/data/Models.kt`):
//! - Never emit explicit JSON `null` for non-nullable Kotlin fields with defaults (Moshi KSP
//!   rejects `null` on non-null parameters even when a default value exists).
//! - Persisted structs (`TabRecord`, `ChatMessage`, `QueuedMessage`) use `#[serde(default)]`
//!   and allow unknown fields so older on-disk state files continue to load cleanly.

use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;

fn default_permission_mode() -> String {
    "full-access".to_string()
}

fn default_tab_status() -> String {
    "idle".to_string()
}

fn default_tool_status() -> String {
    "running".to_string()
}

fn default_msg_status() -> String {
    "complete".to_string()
}

fn default_true() -> bool {
    true
}

/// Tri-state field for PATCH endpoints (`Absent` = keep current value, `Null` = clear, `Value` = set).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum PatchOption<T> {
    #[default]
    Absent,
    Null,
    Value(T),
}

impl<'de, T> Deserialize<'de> for PatchOption<T>
where
    T: Deserialize<'de>,
{
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: Deserializer<'de>,
    {
        match Option::<T>::deserialize(deserializer)? {
            Some(v) => Ok(Self::Value(v)),
            None => Ok(Self::Null),
        }
    }
}

// ------------------------------------------------------------------ models, agents & server info

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentModelOption {
    pub id: String,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(default)]
    pub is_default: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AvailableAgentInfo {
    #[serde(rename = "type")]
    pub agent_type: String,
    pub name: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub binary: String,
    #[serde(default = "default_true")]
    pub available: bool,
    #[serde(default)]
    pub binary_path: Option<String>,
    #[serde(default)]
    pub default_model: Option<String>,
    #[serde(default)]
    pub models: Vec<AgentModelOption>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentModelsResponse {
    pub agent: String,
    #[serde(default)]
    pub default_model: Option<String>,
    #[serde(default)]
    pub models: Vec<AgentModelOption>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentUsageItem {
    pub id: String,
    pub label: String,
    #[serde(default)]
    pub subtitle: Option<String>,
    pub remaining_percent: f64,
    pub used_percent: f64,
    #[serde(default)]
    pub resets_at: Option<String>,
    #[serde(default)]
    pub resets_at_ms: Option<i64>,
    #[serde(default)]
    pub model_ids: Vec<String>,
    #[serde(default)]
    pub model_prefixes: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentUsageResponse {
    pub agent: String,
    #[serde(default)]
    pub fetched_at: i64,
    #[serde(default)]
    pub plan: Option<String>,
    #[serde(default)]
    pub items: Vec<AgentUsageItem>,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentLimits {
    pub max_bytes: u64,
    pub max_per_message: usize,
    #[serde(default)]
    pub mime_types: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtifactCapabilities {
    pub max_bytes: u64,
    pub max_per_tab: usize,
    #[serde(default)]
    pub mime_types: Vec<String>,
    #[serde(default)]
    pub gist_publish_available: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SkillsCapabilities {
    pub max_per_message: usize,
    pub max_instruction_bytes: usize,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSkill {
    pub id: String,
    #[serde(default)]
    pub name: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSkillInput {
    pub id: String,
    pub name: String,
    pub instructions: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HtmlArtifact {
    pub id: String,
    #[serde(default)]
    pub tab_id: String,
    #[serde(default)]
    pub message_id: Option<String>,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub mime_type: String,
    #[serde(default)]
    pub bytes: u64,
    #[serde(default)]
    pub sha256: Option<String>,
    #[serde(default)]
    pub created_at: i64,
    /// Set when the HTML was replaced after creation (`artifact update`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub updated_at: Option<i64>,
    #[serde(default)]
    pub gist_id: Option<String>,
    #[serde(default)]
    pub gist_url: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PtyCapabilities {
    pub version: u32,
    pub max_cols: u16,
    pub max_rows: u16,
    pub buffer_bytes: usize,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonSelfUpdateInfo {
    pub supported: bool,
    pub rollback_available: bool,
    #[serde(default)]
    pub previous_build_hash: Option<String>,
    #[serde(default)]
    pub last_error: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonUpdateStatus {
    pub state: String,
    #[serde(default)]
    pub target_version: Option<String>,
    #[serde(default)]
    pub target_build_hash: Option<String>,
    pub current_build_hash: String,
    #[serde(default)]
    pub active_tab_ids: Vec<String>,
    pub active_turns_count: usize,
    #[serde(default)]
    pub when_busy: Option<String>,
    #[serde(default)]
    pub detail: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
    pub rollback_available: bool,
    #[serde(default)]
    pub previous_build_hash: Option<String>,
    #[serde(default)]
    pub last_error: Option<String>,
    pub updated_at: i64,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerInfo {
    pub version: String,
    pub protocol_version: u32,
    pub commit: String,
    pub build_hash: String,
    pub runtime: String,
    pub hostname: String,
    #[serde(default)]
    pub tailscale_ip: Option<String>,
    pub default_cwd: String,
    pub default_system_prompt: String,
    pub default_system_prompt_full_access: String,
    #[serde(default)]
    pub agents: Vec<AvailableAgentInfo>,
    pub attachments: AttachmentLimits,
    pub artifacts: ArtifactCapabilities,
    pub skills: SkillsCapabilities,
    pub pty: PtyCapabilities,
    pub self_update: DaemonSelfUpdateInfo,
}

// ------------------------------------------------------------------ tabs, messages & throughput

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageAttachment {
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub mime_type: String,
    #[serde(default)]
    pub bytes: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentSessionRef {
    pub kind: String,
    pub value: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueuedMessage {
    pub id: String,
    pub text: String,
    #[serde(default)]
    pub override_permission_mode: Option<String>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attachments: Vec<MessageAttachment>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub skills: Vec<MessageSkill>,
}

/// Persisted cumulative usage counters for harnesses whose CLI reports session-cumulative
/// totals across resumed turns (e.g. Codex token counters, Claude `total_cost_usd`).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionUsageBaseline {
    pub session_id: String,
    #[serde(default)]
    pub input_tokens: Option<u64>,
    #[serde(default)]
    pub output_tokens: Option<u64>,
    #[serde(default)]
    pub thinking_tokens: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cached_input_tokens: Option<u64>,
    /// Cumulative session cost in integer nanodollars (1 USD = 1_000_000_000) so this struct
    /// remains `Eq` while computing exact per-message cost deltas.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cost_usd_nanos: Option<u64>,
    /// False when an intervening turn on this session ended without reporting usage, so the
    /// next cumulative report includes unattributed tokens/cost and must not emit a throughput
    /// sample or per-message cost delta.
    #[serde(default = "default_true")]
    pub valid: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabRecord {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub agent: String,
    #[serde(default)]
    pub cwd: String,
    #[serde(default = "default_permission_mode")]
    pub permission_mode: String,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub system_prompt: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shell_mode: Option<String>,
    #[serde(default = "default_tab_status")]
    pub status: String,
    #[serde(default)]
    pub status_detail: Option<String>,
    #[serde(default)]
    pub session_ref: Option<AgentSessionRef>,
    #[serde(default)]
    pub unread: bool,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default)]
    pub last_message_preview: Option<String>,
    #[serde(default)]
    pub task_summary: Option<String>,
    #[serde(default)]
    pub queued_messages: Vec<QueuedMessage>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub closed_at: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_usage: Option<SessionUsageBaseline>,
    /// Exact number of messages stored for this tab (derived from message storage).
    #[serde(default)]
    pub message_count: usize,
    /// ID of the newest stored message for this tab, if any.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_message_id: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosedTabSummary {
    pub id: String,
    pub title: String,
    pub agent: String,
    pub cwd: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub shell_mode: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_message_preview: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub task_summary: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub closed_at: Option<i64>,
}

impl From<&TabRecord> for ClosedTabSummary {
    fn from(tab: &TabRecord) -> Self {
        Self {
            id: tab.id.clone(),
            title: tab.title.clone(),
            agent: tab.agent.clone(),
            cwd: tab.cwd.clone(),
            model: tab.model.clone(),
            shell_mode: tab.shell_mode.clone(),
            last_message_preview: tab.last_message_preview.clone(),
            task_summary: tab.task_summary.clone(),
            closed_at: tab.closed_at,
        }
    }
}

impl TabRecord {
    pub fn is_shell(&self) -> bool {
        self.agent == "shell"
    }

    pub fn is_pty_shell(&self) -> bool {
        self.agent == "shell" && self.shell_mode.as_deref() == Some("pty")
    }
}

/// NDJSON persistence wrapper that adds `"state": "open" | "closed"` on disk without
/// polluting the wire `TabRecord` shape.
#[derive(Clone, Debug, Serialize)]
pub struct PersistedTab<'a> {
    pub state: &'static str,
    #[serde(flatten)]
    pub tab: &'a TabRecord,
}

/// Typed mutation patch for `StateStore::update_tab`.
#[derive(Clone, Debug, Default)]
pub struct TabPatch {
    pub title: Option<String>,
    pub cwd: Option<String>,
    pub permission_mode: Option<String>,
    pub model: Option<Option<String>>,
    pub system_prompt: Option<Option<String>>,
    pub status: Option<String>,
    pub status_detail: Option<Option<String>>,
    pub session_ref: Option<Option<AgentSessionRef>>,
    pub session_usage: Option<Option<SessionUsageBaseline>>,
    pub unread: Option<bool>,
    pub pinned: Option<bool>,
    pub last_message_preview: Option<Option<String>>,
    pub task_summary: Option<Option<String>>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolCallItem {
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub input_summary: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input_json: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub output: Option<String>,
    #[serde(default = "default_tool_status")]
    pub status: String,
    #[serde(default)]
    pub duration_ms: Option<i64>,
    /// True when the daemon stores non-empty `input_json` or `output` that can be loaded on expand.
    #[serde(default)]
    pub has_details: bool,
}

impl ToolCallItem {
    pub fn compute_has_details(&self) -> bool {
        self.has_details
            || self
                .input_json
                .as_deref()
                .is_some_and(|s| !s.trim().is_empty())
            || self.output.as_deref().is_some_and(|s| !s.trim().is_empty())
    }

    /// Returns a wire summary without `input_json`/`output`, ensuring `input_summary` and
    /// `has_details` are populated so collapsed rows render without downloading tool payloads.
    pub fn to_wire_summary(&self) -> Self {
        let input_summary = if self.input_summary.trim().is_empty() {
            self.input_json
                .as_deref()
                .and_then(|raw| serde_json::from_str::<serde_json::Value>(raw).ok())
                .map(|val| crate::sys::util::summarize_tool_input(Some(&val)))
                .unwrap_or_default()
        } else {
            self.input_summary.clone()
        };
        Self {
            id: self.id.clone(),
            name: self.name.clone(),
            input_summary,
            input_json: None,
            output: None,
            status: self.status.clone(),
            duration_ms: self.duration_ms,
            has_details: self.compute_has_details(),
        }
    }

    /// Returns a full copy for the tool-detail endpoint with `has_details` resolved.
    pub fn with_resolved_has_details(&self) -> Self {
        let mut cloned = self.clone();
        cloned.has_details = self.compute_has_details();
        cloned
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeniedAction {
    #[serde(default)]
    pub action: String,
    #[serde(default)]
    pub display_name: String,
    #[serde(default)]
    pub detail: Option<String>,
}

/// Per-message usage statistics.
///
/// - `input_tokens` holds uncached input tokens; `cached_input_tokens` holds cached input tokens
///   (cache read + cache creation where reported separately).
/// - `cost_usd` is strictly the cost of this message/turn; `session_cost_usd` is the running
///   session total when reported by the harness.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UsageStats {
    #[serde(default)]
    pub input_tokens: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cached_input_tokens: Option<u64>,
    #[serde(default)]
    pub output_tokens: Option<u64>,
    #[serde(default)]
    pub thinking_tokens: Option<u64>,
    #[serde(default)]
    pub cost_usd: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_cost_usd: Option<f64>,
    #[serde(default)]
    pub duration_ms: Option<i64>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSegment {
    #[serde(rename = "type")]
    pub seg_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_call_id: Option<String>,
}

impl MessageSegment {
    pub fn text(text: impl Into<String>) -> Self {
        Self {
            seg_type: "text".to_string(),
            text: Some(text.into()),
            tool_call_id: None,
        }
    }

    pub fn tool(tool_call_id: impl Into<String>) -> Self {
        Self {
            seg_type: "tool".to_string(),
            text: None,
            tool_call_id: Some(tool_call_id.into()),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatMessage {
    pub id: String,
    #[serde(default)]
    pub tab_id: String,
    #[serde(default)]
    pub role: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub thinking: Option<String>,
    #[serde(default)]
    pub tool_calls: Vec<ToolCallItem>,
    #[serde(default)]
    pub segments: Vec<MessageSegment>,
    #[serde(default)]
    pub denied_actions: Vec<DeniedAction>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub permission_mode: Option<String>,
    #[serde(default = "default_msg_status")]
    pub status: String,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default)]
    pub usage: Option<UsageStats>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attachments: Vec<MessageAttachment>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub skills: Vec<MessageSkill>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub artifacts: Vec<HtmlArtifact>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_code: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    /// Set when the turn failed because the agent's CLI is not signed in: the shell command
    /// that signs it in, which the app offers to run in a terminal tab.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sign_in_command: Option<String>,
}

impl ChatMessage {
    /// Returns a copy with all tool call `input_json`/`output` payloads stripped for wire transport.
    pub fn to_wire_summary(&self) -> Self {
        let mut cloned = self.clone();
        cloned.tool_calls = cloned
            .tool_calls
            .iter()
            .map(ToolCallItem::to_wire_summary)
            .collect();
        cloned
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelThroughput {
    pub agent: String,
    pub model: String,
    pub tokens_per_second: f64,
    pub expires_at: i64,
}

// ------------------------------------------------------------------ HTTP requests & responses

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ErrorResponse {
    pub error: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<String>,
}

impl ErrorResponse {
    pub fn new(error: impl Into<String>) -> Self {
        Self {
            error: error.into(),
            code: None,
        }
    }

    pub fn with_code(error: impl Into<String>, code: impl Into<String>) -> Self {
        Self {
            error: error.into(),
            code: Some(code.into()),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OkResponse {
    pub ok: bool,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonUpdateRequest {
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub expected_hash: Option<String>,
    #[serde(default)]
    pub when_busy: Option<String>,
    #[serde(default)]
    pub force: Option<bool>,
    #[serde(default)]
    pub release_base_url: PatchOption<Value>,
    #[serde(default, rename = "release_base_url")]
    pub release_base_url_snake: PatchOption<Value>,
    #[serde(default)]
    pub url: PatchOption<Value>,
}

impl DaemonUpdateRequest {
    pub fn has_custom_url(&self) -> bool {
        !matches!(self.release_base_url, PatchOption::Absent)
            || !matches!(self.release_base_url_snake, PatchOption::Absent)
            || !matches!(self.url, PatchOption::Absent)
    }
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonRollbackRequest {
    #[serde(default)]
    pub when_busy: Option<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateTabRequest {
    #[serde(default)]
    pub agent: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub permission_mode: Option<String>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub system_prompt: Option<String>,
    #[serde(default)]
    pub shell_mode: Option<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateTabRequest {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub permission_mode: Option<String>,
    #[serde(default)]
    pub model: PatchOption<String>,
    #[serde(default)]
    pub system_prompt: PatchOption<String>,
    #[serde(default)]
    pub status: Option<String>,
    #[serde(default)]
    pub pinned: Option<bool>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendMessageRequest {
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub override_permission_mode: Option<String>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub skills: Option<Vec<MessageSkillInput>>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum SendMessageResponse {
    Immediate {
        #[serde(rename = "userMessage")]
        user_message: Box<ChatMessage>,
        #[serde(rename = "assistantMessage")]
        assistant_message: Box<ChatMessage>,
    },
    Queued {
        queued: bool,
        #[serde(rename = "queuedMessage")]
        queued_message: Box<QueuedMessage>,
        tab: Box<TabRecord>,
    },
    NotQueued {
        queued: bool,
    },
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InterruptTabRequest {
    #[serde(default)]
    pub process_queue: Option<bool>,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub override_permission_mode: Option<String>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub skills: Option<Vec<MessageSkillInput>>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendStdinRequest {
    #[serde(default)]
    pub data: Option<String>,
    #[serde(default)]
    pub eof: Option<bool>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabsResponse {
    pub tabs: Vec<TabRecord>,
    #[serde(default)]
    pub active_tab_id: Option<String>,
    #[serde(default)]
    pub closed_tabs: Vec<ClosedTabSummary>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosedTabsResponse {
    pub closed_tabs: Vec<ClosedTabSummary>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleTabResponse {
    pub tab: TabRecord,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteTabResponse {
    pub ok: bool,
    pub closed_tab: Option<ClosedTabSummary>,
    pub pruned_tab_ids: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviveTabResponse {
    pub tab: TabRecord,
    pub messages: Vec<ChatMessage>,
    #[serde(default)]
    pub artifacts: Vec<HtmlArtifact>,
    #[serde(default)]
    pub has_more: bool,
    #[serde(default)]
    pub total_count: usize,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabMessagesResponse {
    pub tab: TabRecord,
    pub messages: Vec<ChatMessage>,
    #[serde(default)]
    pub artifacts: Vec<HtmlArtifact>,
    #[serde(default)]
    pub has_more: bool,
    #[serde(default)]
    pub total_count: usize,
    /// True when the response is an incremental delta strictly after the requested `after` ID.
    #[serde(default)]
    pub incremental: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolCallResponse {
    pub tool_call: ToolCallItem,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtifactsResponse {
    pub artifacts: Vec<HtmlArtifact>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleArtifactResponse {
    pub artifact: HtmlArtifact,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateArtifactRequest {
    #[serde(default)]
    pub html: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub message_id: Option<String>,
}

/// Body of `PUT /api/tabs/:id/artifacts/:artifactId`.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateArtifactRequest {
    #[serde(default)]
    pub html: Option<String>,
    /// Blank or missing keeps the current title.
    #[serde(default)]
    pub title: Option<String>,
    /// Reply to show the updated artifact on, in addition to the message that created it.
    #[serde(default)]
    pub message_id: Option<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishArtifactGistRequest {
    #[serde(default)]
    pub force: Option<bool>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishArtifactGistResponse {
    pub artifact: HtmlArtifact,
    #[serde(default)]
    pub gist_id: Option<String>,
    #[serde(default)]
    pub gist_url: Option<String>,
    pub already_published: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueActionResponse {
    pub ok: bool,
    pub tab: Option<TabRecord>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadAttachmentResponse {
    pub attachment: MessageAttachment,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FsDirectoryEntry {
    pub name: String,
    pub path: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FsListResponse {
    pub path: String,
    #[serde(default)]
    pub parent: Option<String>,
    #[serde(default)]
    pub directories: Vec<FsDirectoryEntry>,
    pub exists: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpSummary {
    pub dir_name: String,
    pub remote_dir: String,
    pub files: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpsListResponse {
    pub root: String,
    pub dumps: Vec<DebugDumpSummary>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpUploadRequest {
    #[serde(default)]
    pub dump_id: Option<String>,
    #[serde(default)]
    pub created_at: Option<i64>,
    #[serde(default)]
    pub note: Option<String>,
    #[serde(default)]
    pub app_version: Option<String>,
    #[serde(default)]
    pub device_info: Option<String>,
    #[serde(default)]
    pub connection_summary: Option<String>,
    #[serde(default)]
    pub workspace_state_json: Option<String>,
    #[serde(default)]
    pub events_ndjson: Option<String>,
    #[serde(default)]
    pub logcat: Option<String>,
    #[serde(default)]
    pub last_crash: Option<String>,
    #[serde(default)]
    pub screenshot_png_base64: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpUploadResponse {
    pub ok: bool,
    pub dump_id: String,
    pub remote_dir: String,
    #[serde(default)]
    pub latest_symlink: Option<String>,
    pub files: Vec<String>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppCommandRequest {
    #[serde(default)]
    pub command: Option<String>,
    #[serde(default)]
    pub args: Option<Value>,
    #[serde(default)]
    pub timeout_ms: Option<u64>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppClientSummary {
    pub client_id: String,
    pub connected_at: i64,
    pub hello_at: Option<i64>,
    pub enabled: bool,
    pub supports_reporter: bool,
    pub app_version: Option<String>,
    pub device: Option<String>,
    pub commands: Vec<String>,
    pub supports_control: bool,
    pub control_enabled: bool,
    pub recording_enabled: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppStatusResponse {
    pub connected_clients: usize,
    pub ready: bool,
    pub reason: Option<String>,
    pub active_client: Option<AppClientSummary>,
    pub control_ready: bool,
    pub control_reason: Option<String>,
    pub clients: Vec<AppClientSummary>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppCommandSuccessResponse {
    pub ok: bool,
    pub client_id: String,
    pub command: String,
    pub elapsed_ms: i64,
    pub result: Value,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppCommandErrorResponse {
    pub ok: bool,
    pub code: String,
    pub error: String,
}

// ------------------------------------------------------------------ WebSocket & PTY wire frames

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

#[cfg(test)]
mod contract_tests {
    use super::*;
    use serde::de::DeserializeOwned;
    use serde_json::{json, Map};
    use std::fs;
    use std::path::PathBuf;

    fn fixtures_dir() -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("contracts")
            .join("wire-v1")
    }

    fn verify_or_update_fixture<T>(filename: &str, sample: &T)
    where
        T: Serialize + DeserializeOwned + PartialEq + std::fmt::Debug,
    {
        let dir = fixtures_dir();
        let path = dir.join(filename);
        let actual_value = serde_json::to_value(sample).expect("serialize sample");

        if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
            fs::create_dir_all(&dir).expect("create contracts/wire-v1 dir");
            let pretty = format!(
                "{}\n",
                serde_json::to_string_pretty(&actual_value).expect("pretty json")
            );
            fs::write(&path, pretty).expect("write contract fixture");
        }

        let raw = fs::read_to_string(&path).unwrap_or_else(|e| {
            panic!(
                "missing contract fixture {}: {e} (run with UPDATE_CONTRACT_FIXTURES=1 to generate)",
                path.display()
            )
        });
        let expected_value: Value = serde_json::from_str(&raw)
            .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
        assert_eq!(
            actual_value,
            expected_value,
            "Rust wire serialization drifted from {}",
            path.display()
        );

        let round_tripped: T = serde_json::from_value(expected_value)
            .unwrap_or_else(|e| panic!("Rust failed to deserialize {}: {e}", path.display()));
        assert_eq!(
            &round_tripped,
            sample,
            "Rust round-trip mismatch for {}",
            path.display()
        );
    }

    fn verify_or_update_value_fixture(filename: &str, actual_value: &Value) {
        let dir = fixtures_dir();
        let path = dir.join(filename);
        if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
            fs::create_dir_all(&dir).expect("create contracts/wire-v1 dir");
            let pretty = format!(
                "{}\n",
                serde_json::to_string_pretty(actual_value).expect("pretty json")
            );
            fs::write(&path, pretty).expect("write contract fixture");
        }
        let raw = fs::read_to_string(&path).unwrap_or_else(|e| {
            panic!(
                "missing contract fixture {}: {e} (run with UPDATE_CONTRACT_FIXTURES=1 to generate)",
                path.display()
            )
        });
        let expected_value: Value = serde_json::from_str(&raw)
            .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
        assert_eq!(
            actual_value,
            &expected_value,
            "Rust wire serialization drifted from {}",
            path.display()
        );
    }

    fn sample_model_option() -> AgentModelOption {
        AgentModelOption {
            id: "sonnet".to_string(),
            name: "Sonnet".to_string(),
            description: Some("Balanced Claude model alias".to_string()),
            is_default: true,
        }
    }

    fn sample_server_info() -> ServerInfo {
        ServerInfo {
            version: "0.3.0".to_string(),
            protocol_version: 2,
            commit: "abcdef123456".to_string(),
            build_hash: "0123456789abcdef0123456789abcdef01234567".to_string(),
            runtime: "rust".to_string(),
            hostname: "dev-vm".to_string(),
            tailscale_ip: Some("100.64.0.10".to_string()),
            default_cwd: "/home/dev".to_string(),
            default_system_prompt: "Mobile-friendly prompt".to_string(),
            default_system_prompt_full_access: "Mobile-friendly prompt\n\nFull access addendum"
                .to_string(),
            agents: vec![
                AvailableAgentInfo {
                    agent_type: "claude".to_string(),
                    name: "Claude".to_string(),
                    description: "Claude Code CLI".to_string(),
                    binary: "claude".to_string(),
                    available: true,
                    binary_path: Some("/usr/local/bin/claude".to_string()),
                    default_model: Some("sonnet".to_string()),
                    models: vec![sample_model_option()],
                },
                AvailableAgentInfo {
                    agent_type: "shell".to_string(),
                    name: "Shell".to_string(),
                    description: "Persistent bash shell".to_string(),
                    binary: "bash".to_string(),
                    available: true,
                    binary_path: Some("/bin/bash".to_string()),
                    default_model: None,
                    models: Vec::new(),
                },
            ],
            attachments: AttachmentLimits {
                max_bytes: 8 * 1024 * 1024,
                max_per_message: 8,
                mime_types: vec![
                    "image/png".to_string(),
                    "image/jpeg".to_string(),
                    "image/gif".to_string(),
                    "image/webp".to_string(),
                    "image/bmp".to_string(),
                ],
            },
            artifacts: ArtifactCapabilities {
                max_bytes: 2 * 1024 * 1024,
                max_per_tab: 50,
                mime_types: vec!["text/html".to_string()],
                gist_publish_available: true,
            },
            skills: SkillsCapabilities {
                max_per_message: 5,
                max_instruction_bytes: 16 * 1024,
            },
            pty: PtyCapabilities {
                version: 1,
                max_cols: 512,
                max_rows: 256,
                buffer_bytes: 2 * 1024 * 1024,
            },
            self_update: DaemonSelfUpdateInfo {
                supported: true,
                rollback_available: true,
                previous_build_hash: Some("fedcba9876543210fedcba9876543210fedcba98".to_string()),
                last_error: None,
            },
        }
    }

    fn sample_attachment() -> MessageAttachment {
        MessageAttachment {
            id: "att_0123456789abcdef".to_string(),
            name: "att_0123456789abcdef.png".to_string(),
            mime_type: "image/png".to_string(),
            bytes: 4096,
            path: Some("/home/dev/.agents-term/agents_tabs/tab_abc123/attachments/att_0123456789abcdef.png".to_string()),
        }
    }

    fn sample_skill() -> MessageSkill {
        MessageSkill {
            id: "html-artifacts".to_string(),
            name: "HTML Artifacts".to_string(),
        }
    }

    fn sample_queued_message() -> QueuedMessage {
        QueuedMessage {
            id: "q_001".to_string(),
            text: "Follow up after tests".to_string(),
            override_permission_mode: Some("plan".to_string()),
            created_at: 1_700_000_005_000,
            attachments: vec![sample_attachment()],
            skills: vec![sample_skill()],
        }
    }

    fn sample_open_tab() -> TabRecord {
        TabRecord {
            id: "tab_abc123".to_string(),
            title: "Claude · repo".to_string(),
            agent: "claude".to_string(),
            cwd: "/home/dev/repo".to_string(),
            permission_mode: "full-access".to_string(),
            model: Some("sonnet".to_string()),
            system_prompt: Some("Keep replies concise".to_string()),
            shell_mode: None,
            status: "idle".to_string(),
            status_detail: None,
            session_ref: Some(AgentSessionRef {
                kind: "claude".to_string(),
                value: "sess-claude-42".to_string(),
            }),
            unread: true,
            pinned: true,
            last_message_preview: Some("All checks passed.".to_string()),
            task_summary: Some("Add typed wire models".to_string()),
            queued_messages: vec![sample_queued_message()],
            created_at: 1_700_000_000_000,
            updated_at: 1_700_000_010_000,
            closed_at: None,
            session_usage: None,
            message_count: 2,
            last_message_id: Some("msg_a1".to_string()),
        }
    }

    fn sample_pty_tab() -> TabRecord {
        TabRecord {
            id: "tab_pty999".to_string(),
            title: "Terminal · repo".to_string(),
            agent: "shell".to_string(),
            cwd: "/home/dev/repo".to_string(),
            permission_mode: "full-access".to_string(),
            model: None,
            system_prompt: None,
            shell_mode: Some("pty".to_string()),
            status: "idle".to_string(),
            status_detail: None,
            session_ref: None,
            unread: false,
            pinned: false,
            last_message_preview: None,
            task_summary: None,
            queued_messages: Vec::new(),
            created_at: 1_700_000_002_000,
            updated_at: 1_700_000_002_000,
            closed_at: None,
            session_usage: None,
            message_count: 0,
            last_message_id: None,
        }
    }

    fn sample_closed_tab() -> ClosedTabSummary {
        ClosedTabSummary::from(&TabRecord {
            id: "tab_closed1".to_string(),
            title: "Codex · old".to_string(),
            agent: "codex".to_string(),
            cwd: "/home/dev/old".to_string(),
            permission_mode: "plan".to_string(),
            model: Some("gpt-6.2-sol".to_string()),
            system_prompt: None,
            shell_mode: None,
            status: "done".to_string(),
            status_detail: Some("Task finished".to_string()),
            session_ref: Some(AgentSessionRef {
                kind: "codex".to_string(),
                value: "thread-99".to_string(),
            }),
            unread: false,
            pinned: false,
            last_message_preview: Some("Done".to_string()),
            task_summary: Some("Clean up build scripts".to_string()),
            queued_messages: Vec::new(),
            created_at: 1_699_999_000_000,
            updated_at: 1_699_999_500_000,
            closed_at: Some(1_699_999_600_000),
            session_usage: None,
            message_count: 0,
            last_message_id: None,
        })
    }

    fn sample_tool_call() -> ToolCallItem {
        ToolCallItem {
            id: "tool_1".to_string(),
            name: "Bash".to_string(),
            input_summary: "cargo test".to_string(),
            input_json: Some(r#"{"command":"cargo test"}"#.to_string()),
            output: Some("test result: ok".to_string()),
            status: "complete".to_string(),
            duration_ms: Some(1420),
            has_details: true,
        }
    }

    fn sample_artifact() -> HtmlArtifact {
        HtmlArtifact {
            id: "art_0123456789abcdef".to_string(),
            tab_id: "tab_abc123".to_string(),
            message_id: Some("msg_a1".to_string()),
            title: "Build Metrics Dashboard".to_string(),
            mime_type: "text/html".to_string(),
            bytes: 12_345,
            sha256: Some(
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string(),
            ),
            created_at: 1_700_000_004_000,
            updated_at: Some(1_700_000_009_000),
            gist_id: Some("a1b2c3d4e5f60718".to_string()),
            gist_url: Some("https://gist.github.com/octocat/a1b2c3d4e5f60718".to_string()),
        }
    }

    fn sample_user_message() -> ChatMessage {
        ChatMessage {
            id: "msg_u1".to_string(),
            tab_id: "tab_abc123".to_string(),
            role: "user".to_string(),
            text: "Please check this screenshot".to_string(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: Some("full-access".to_string()),
            status: "complete".to_string(),
            error: None,
            usage: None,
            created_at: 1_700_000_003_000,
            updated_at: 1_700_000_003_000,
            attachments: vec![sample_attachment()],
            skills: vec![sample_skill()],
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
        }
    }

    fn sample_assistant_message() -> ChatMessage {
        ChatMessage {
            id: "msg_a1".to_string(),
            tab_id: "tab_abc123".to_string(),
            role: "assistant".to_string(),
            text: "Ran the suite. All checks passed.".to_string(),
            thinking: Some("Let me run cargo test first.".to_string()),
            tool_calls: vec![sample_tool_call()],
            segments: vec![
                MessageSegment::text("Ran the suite. "),
                MessageSegment::tool("tool_1"),
                MessageSegment::text("All checks passed."),
            ],
            denied_actions: vec![DeniedAction {
                action: "Write".to_string(),
                display_name: "Write file".to_string(),
                detail: Some("/etc/hosts".to_string()),
            }],
            permission_mode: Some("full-access".to_string()),
            status: "complete".to_string(),
            error: None,
            // Deliberately exceed i32::MAX to lock down 64-bit token counters across Rust and Kotlin.
            usage: Some(UsageStats {
                input_tokens: Some(2_500_000_000),
                cached_input_tokens: Some(2_300_000_000),
                output_tokens: Some(2_200_000_000),
                thinking_tokens: Some(2_150_000_000),
                cost_usd: Some(0.1234),
                session_cost_usd: Some(1.5678),
                duration_ms: Some(3_450),
            }),
            created_at: 1_700_000_003_100,
            updated_at: 1_700_000_006_550,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: vec![sample_artifact()],
            exit_code: Some(0),
            model: Some("sonnet".to_string()),
            sign_in_command: None,
        }
    }

    fn sample_throughput() -> ModelThroughput {
        ModelThroughput {
            agent: "claude".to_string(),
            model: "sonnet".to_string(),
            tokens_per_second: 84.5,
            expires_at: 1_700_172_800_000,
        }
    }

    fn sample_update_status() -> DaemonUpdateStatus {
        DaemonUpdateStatus {
            state: "pending_restart".to_string(),
            target_version: Some("v0.3.42".to_string()),
            target_build_hash: Some("1111222233334444555566667777888899990000".to_string()),
            current_build_hash: "0123456789abcdef0123456789abcdef01234567".to_string(),
            active_tab_ids: vec!["tab_abc123".to_string()],
            active_turns_count: 1,
            when_busy: Some("defer".to_string()),
            detail: Some("Waiting for 1 active turn".to_string()),
            error: None,
            rollback_available: true,
            previous_build_hash: Some("fedcba9876543210fedcba9876543210fedcba98".to_string()),
            last_error: None,
            updated_at: 1_700_000_020_000,
        }
    }

    #[test]
    fn server_http_contract_fixtures_match_rust_serialization() {
        verify_or_update_fixture("server_info.json", &sample_server_info());
        verify_or_update_fixture("daemon_update_status.json", &sample_update_status());
        verify_or_update_fixture(
            "agent_models_response.json",
            &AgentModelsResponse {
                agent: "claude".to_string(),
                default_model: Some("sonnet".to_string()),
                models: vec![sample_model_option()],
            },
        );
        verify_or_update_fixture(
            "agent_usage_response.json",
            &AgentUsageResponse {
                agent: "claude".to_string(),
                fetched_at: 1_700_000_015_000,
                plan: Some("Max".to_string()),
                items: vec![AgentUsageItem {
                    id: "5h".to_string(),
                    label: "5-hour window".to_string(),
                    subtitle: Some("All models".to_string()),
                    remaining_percent: 76.5,
                    used_percent: 23.5,
                    resets_at: Some("2026-11-29T05:00:00Z".to_string()),
                    resets_at_ms: Some(1_700_018_000_000),
                    model_ids: vec!["sonnet".to_string()],
                    model_prefixes: vec!["claude-".to_string()],
                }],
                error: None,
            },
        );
        verify_or_update_fixture(
            "tabs_response.json",
            &TabsResponse {
                tabs: vec![sample_open_tab(), sample_pty_tab()],
                active_tab_id: Some("tab_abc123".to_string()),
                closed_tabs: vec![sample_closed_tab()],
            },
        );
        verify_or_update_fixture(
            "single_tab_response.json",
            &SingleTabResponse {
                tab: sample_open_tab(),
            },
        );
        verify_or_update_fixture(
            "closed_tabs_response.json",
            &ClosedTabsResponse {
                closed_tabs: vec![sample_closed_tab()],
            },
        );
        verify_or_update_fixture(
            "delete_tab_response.json",
            &DeleteTabResponse {
                ok: true,
                closed_tab: Some(sample_closed_tab()),
                pruned_tab_ids: vec!["tab_pruned".into()],
            },
        );
        verify_or_update_fixture(
            "revive_tab_response.json",
            &ReviveTabResponse {
                tab: sample_open_tab(),
                messages: vec![
                    sample_user_message(),
                    sample_assistant_message().to_wire_summary(),
                ],
                artifacts: vec![sample_artifact()],
                has_more: false,
                total_count: 2,
            },
        );
        verify_or_update_fixture(
            "tab_messages_response.json",
            &TabMessagesResponse {
                tab: sample_open_tab(),
                messages: vec![
                    sample_user_message(),
                    sample_assistant_message().to_wire_summary(),
                ],
                artifacts: vec![sample_artifact()],
                has_more: false,
                total_count: 2,
                incremental: false,
            },
        );
        verify_or_update_fixture(
            "tool_call_response.json",
            &ToolCallResponse {
                tool_call: sample_tool_call(),
            },
        );
        verify_or_update_fixture(
            "artifacts_response.json",
            &ArtifactsResponse {
                artifacts: vec![sample_artifact()],
            },
        );
        verify_or_update_fixture(
            "single_artifact_response.json",
            &SingleArtifactResponse {
                artifact: sample_artifact(),
            },
        );
        verify_or_update_fixture(
            "publish_artifact_gist_response.json",
            &PublishArtifactGistResponse {
                artifact: sample_artifact(),
                gist_id: Some("a1b2c3d4e5f60718".to_string()),
                gist_url: Some("https://gist.github.com/octocat/a1b2c3d4e5f60718".to_string()),
                already_published: false,
            },
        );
        verify_or_update_fixture(
            "send_message_immediate_response.json",
            &SendMessageResponse::Immediate {
                user_message: Box::new(sample_user_message()),
                assistant_message: Box::new(sample_assistant_message()),
            },
        );
        verify_or_update_fixture(
            "send_message_queued_response.json",
            &SendMessageResponse::Queued {
                queued: true,
                queued_message: Box::new(sample_queued_message()),
                tab: Box::new(sample_open_tab()),
            },
        );
        verify_or_update_fixture(
            "queue_action_response.json",
            &QueueActionResponse {
                ok: true,
                tab: Some(sample_open_tab()),
            },
        );
        verify_or_update_fixture(
            "upload_attachment_response.json",
            &UploadAttachmentResponse {
                attachment: sample_attachment(),
            },
        );
        verify_or_update_fixture(
            "fs_list_response.json",
            &FsListResponse {
                path: "/home/dev".to_string(),
                parent: Some("/home".to_string()),
                directories: vec![FsDirectoryEntry {
                    name: "repo".to_string(),
                    path: "/home/dev/repo".to_string(),
                }],
                exists: true,
            },
        );
        verify_or_update_fixture(
            "debug_dump_upload_response.json",
            &DebugDumpUploadResponse {
                ok: true,
                dump_id: "dump-1".to_string(),
                remote_dir: "/home/dev/.agents-term/debug-dumps/20261129-000000Z_dump-1"
                    .to_string(),
                latest_symlink: Some("/home/dev/.agents-term/debug-dumps/latest".to_string()),
                files: vec!["meta.json".to_string(), "summary.md".to_string()],
            },
        );
        verify_or_update_fixture(
            "error_response.json",
            &ErrorResponse::with_code(
                "Custom release URLs are not allowed via HTTP",
                "custom_url_not_allowed",
            ),
        );
    }

    #[test]
    fn ws_and_pty_server_contract_fixtures_match_rust_serialization() {
        let mut ws_map = Map::new();
        let ws_cases: [(&str, WsServerEvent); 14] = [
            (
                "snapshot",
                WsServerEvent::Snapshot {
                    server: sample_server_info(),
                    tabs: vec![sample_open_tab(), sample_pty_tab()],
                    active_tab_id: Some("tab_abc123".to_string()),
                    closed_tabs: vec![sample_closed_tab()],
                    throughput: vec![sample_throughput()],
                    ts: 1_700_000_025_000,
                },
            ),
            (
                "tab_created",
                WsServerEvent::TabCreated {
                    tab: sample_open_tab(),
                },
            ),
            (
                "tab_updated",
                WsServerEvent::TabUpdated {
                    tab: sample_open_tab(),
                },
            ),
            (
                "tab_status",
                WsServerEvent::TabStatus {
                    tab_id: "tab_abc123".to_string(),
                    status: "working".to_string(),
                    status_detail: Some("Running Bash: cargo test".to_string()),
                    updated_at: 1_700_000_010_500,
                },
            ),
            (
                "tab_deleted",
                WsServerEvent::TabDeleted {
                    tab_id: "tab_closed1".to_string(),
                    closed_tab: Some(sample_closed_tab()),
                    pruned_tab_ids: vec!["tab_pruned".into()],
                },
            ),
            (
                "message_created",
                WsServerEvent::MessageCreated {
                    tab_id: "tab_abc123".to_string(),
                    message: sample_user_message(),
                },
            ),
            (
                "message_delta",
                WsServerEvent::MessageDelta {
                    tab_id: "tab_abc123".to_string(),
                    message_id: "msg_a1".to_string(),
                    text_delta: Some("All checks ".to_string()),
                    thinking_delta: Some("Checking...".to_string()),
                },
            ),
            (
                "tool_update",
                WsServerEvent::ToolUpdate {
                    tab_id: "tab_abc123".to_string(),
                    message_id: "msg_a1".to_string(),
                    tool_call: sample_tool_call().to_wire_summary(),
                },
            ),
            (
                "message_updated",
                WsServerEvent::MessageUpdated {
                    tab_id: "tab_abc123".to_string(),
                    message: sample_assistant_message().to_wire_summary(),
                },
            ),
            (
                "artifact_created",
                WsServerEvent::ArtifactCreated {
                    tab_id: "tab_abc123".to_string(),
                    artifact: sample_artifact(),
                },
            ),
            (
                "artifact_updated",
                WsServerEvent::ArtifactUpdated {
                    tab_id: "tab_abc123".to_string(),
                    artifact: sample_artifact(),
                },
            ),
            (
                "model_throughput",
                WsServerEvent::ModelThroughput {
                    throughput: vec![sample_throughput()],
                },
            ),
            (
                "daemon_update_status",
                WsServerEvent::DaemonUpdateStatus {
                    update: sample_update_status(),
                    ts: 1_700_000_026_000,
                },
            ),
            (
                "app_state_request",
                WsServerEvent::AppStateRequest {
                    request_id: "req_1234abcd".to_string(),
                    command: "state".to_string(),
                    args: json!({ "includeLogs": false }),
                },
            ),
        ];
        for (name, ev) in &ws_cases {
            let val = serde_json::to_value(ev).expect("serialize ws event");
            let round_tripped: WsServerEvent =
                serde_json::from_value(val.clone()).expect("round-trip ws event");
            assert_eq!(&round_tripped, ev);
            ws_map.insert((*name).to_string(), val);
        }
        verify_or_update_value_fixture("ws_events.json", &Value::Object(ws_map));

        let mut pty_map = Map::new();
        let pty_cases: [(&str, PtyServerControl); 4] = [
            (
                "ready",
                PtyServerControl::Ready {
                    session_id: "pty_sess_1".to_string(),
                    cols: 120,
                    rows: 40,
                    base_seq: 0,
                    next_seq: 512,
                    replay_from: 0,
                    truncated: false,
                    running: true,
                    exit_code: None,
                    signal: None,
                },
            ),
            ("replay_end", PtyServerControl::ReplayEnd { seq: 512 }),
            (
                "exit",
                PtyServerControl::Exit {
                    exit_code: Some(0),
                    signal: None,
                },
            ),
            (
                "error",
                PtyServerControl::Error {
                    error: "Tab not found".to_string(),
                },
            ),
        ];
        for (name, ev) in &pty_cases {
            let val = serde_json::to_value(ev).expect("serialize pty event");
            let round_tripped: PtyServerControl =
                serde_json::from_value(val.clone()).expect("round-trip pty event");
            assert_eq!(&round_tripped, ev);
            pty_map.insert((*name).to_string(), val);
        }
        verify_or_update_value_fixture("pty_server_control.json", &Value::Object(pty_map));
    }

    #[test]
    fn client_request_contract_fixtures_deserialize_in_rust() {
        let path = fixtures_dir().join("client_requests.json");
        let raw =
            fs::read_to_string(&path).unwrap_or_else(|e| panic!("missing {}: {e}", path.display()));
        let root: Map<String, Value> = serde_json::from_str(&raw).expect("parse client_requests");

        let create_tab: CreateTabRequest =
            serde_json::from_value(root["createTab"].clone()).expect("createTab");
        assert_eq!(create_tab.agent.as_deref(), Some("claude"));
        assert_eq!(create_tab.title.as_deref(), Some("Refactor API"));
        assert_eq!(create_tab.cwd.as_deref(), Some("/home/dev/repo"));
        assert_eq!(create_tab.permission_mode.as_deref(), Some("full-access"));
        assert_eq!(create_tab.model.as_deref(), Some("sonnet"));
        assert_eq!(create_tab.system_prompt.as_deref(), Some("Be concise"));
        assert_eq!(create_tab.shell_mode, None);

        let create_pty: CreateTabRequest =
            serde_json::from_value(root["createPtyTab"].clone()).expect("createPtyTab");
        assert_eq!(create_pty.agent.as_deref(), Some("shell"));
        assert_eq!(create_pty.shell_mode.as_deref(), Some("pty"));

        let update_tab: UpdateTabRequest =
            serde_json::from_value(root["updateTab"].clone()).expect("updateTab");
        assert_eq!(update_tab.title.as_deref(), Some("Renamed Tab"));
        assert_eq!(update_tab.cwd.as_deref(), Some("/home/dev/repo2"));
        assert_eq!(update_tab.permission_mode.as_deref(), Some("plan"));
        assert_eq!(update_tab.model, PatchOption::Value("opus".to_string()));
        assert_eq!(
            update_tab.system_prompt,
            PatchOption::Value("Updated prompt".to_string())
        );
        assert_eq!(update_tab.status.as_deref(), Some("done"));
        assert_eq!(update_tab.pinned, Some(true));

        let update_partial: UpdateTabRequest =
            serde_json::from_value(root["updateTabPartial"].clone()).expect("updateTabPartial");
        assert_eq!(update_partial.title.as_deref(), Some("Only Title"));
        assert_eq!(update_partial.model, PatchOption::Absent);
        assert_eq!(update_partial.system_prompt, PatchOption::Absent);
        assert_eq!(update_partial.pinned, None);

        let update_clear: UpdateTabRequest =
            serde_json::from_value(root["updateTabClearNulls"].clone())
                .expect("updateTabClearNulls");
        assert_eq!(update_clear.title, None);
        assert_eq!(update_clear.model, PatchOption::Null);
        assert_eq!(update_clear.system_prompt, PatchOption::Null);
        assert_eq!(update_clear.pinned, None);

        let send_msg: SendMessageRequest =
            serde_json::from_value(root["sendMessage"].clone()).expect("sendMessage");
        assert_eq!(send_msg.text.as_deref(), Some("Check this screenshot"));
        assert_eq!(send_msg.override_permission_mode.as_deref(), Some("plan"));
        assert_eq!(
            send_msg.attachments,
            Some(vec!["att_0123456789abcdef".to_string()])
        );
        assert_eq!(send_msg.skills, None);

        let send_msg_skills: SendMessageRequest =
            serde_json::from_value(root["sendMessageWithSkills"].clone())
                .expect("sendMessageWithSkills");
        assert_eq!(
            send_msg_skills.text.as_deref(),
            Some("Build a metrics dashboard")
        );
        assert_eq!(
            send_msg_skills.override_permission_mode.as_deref(),
            Some("plan")
        );
        assert_eq!(send_msg_skills.attachments, None);
        assert_eq!(
            send_msg_skills.skills,
            Some(vec![MessageSkillInput {
                id: "html-artifacts".to_string(),
                name: "HTML Artifacts".to_string(),
                instructions:
                    "Create a self-contained HTML artifact via agentsterm-daemon artifact create."
                        .to_string(),
            }])
        );

        let send_stdin: SendStdinRequest =
            serde_json::from_value(root["sendStdin"].clone()).expect("sendStdin");
        assert_eq!(send_stdin.data.as_deref(), Some("yes\n"));
        assert_eq!(send_stdin.eof, Some(false));

        let interrupt: InterruptTabRequest =
            serde_json::from_value(root["interruptTab"].clone()).expect("interruptTab");
        assert_eq!(interrupt.process_queue, Some(true));
        assert_eq!(interrupt.text.as_deref(), Some("Stop and run tests"));
        assert_eq!(
            interrupt.override_permission_mode.as_deref(),
            Some("full-access")
        );
        assert_eq!(
            interrupt.attachments,
            Some(vec!["att_0123456789abcdef".to_string()])
        );
        assert_eq!(interrupt.skills, None);

        let interrupt_skills: InterruptTabRequest =
            serde_json::from_value(root["interruptTabWithSkills"].clone())
                .expect("interruptTabWithSkills");
        assert_eq!(interrupt_skills.process_queue, Some(false));
        assert_eq!(
            interrupt_skills.text.as_deref(),
            Some("Switch to an interactive chart")
        );
        assert_eq!(
            interrupt_skills.override_permission_mode.as_deref(),
            Some("full-access")
        );
        assert_eq!(interrupt_skills.attachments, None);
        assert_eq!(
            interrupt_skills.skills,
            Some(vec![MessageSkillInput {
                id: "html-artifacts".to_string(),
                name: "HTML Artifacts".to_string(),
                instructions:
                    "Create a self-contained HTML artifact via agentsterm-daemon artifact create."
                        .to_string(),
            }])
        );

        let daemon_update: DaemonUpdateRequest =
            serde_json::from_value(root["daemonUpdate"].clone()).expect("daemonUpdate");
        assert_eq!(daemon_update.version.as_deref(), Some("v0.3.42"));
        assert_eq!(
            daemon_update.expected_hash.as_deref(),
            Some("0123456789abcdef0123456789abcdef01234567")
        );
        assert_eq!(daemon_update.when_busy.as_deref(), Some("defer"));
        assert!(!daemon_update.has_custom_url());

        let daemon_rollback: DaemonRollbackRequest =
            serde_json::from_value(root["daemonRollback"].clone()).expect("daemonRollback");
        assert_eq!(daemon_rollback.when_busy.as_deref(), Some("force"));

        let publish_gist: PublishArtifactGistRequest =
            serde_json::from_value(root["publishArtifactGist"].clone())
                .expect("publishArtifactGist");
        assert_eq!(publish_gist.force, Some(true));

        let debug_dump: DebugDumpUploadRequest =
            serde_json::from_value(root["debugDumpUpload"].clone()).expect("debugDumpUpload");
        assert_eq!(debug_dump.dump_id.as_deref(), Some("dump-1"));
        assert_eq!(debug_dump.created_at, Some(1_700_000_001_000));
        assert_eq!(debug_dump.note.as_deref(), Some("Repro note"));
        assert_eq!(debug_dump.app_version.as_deref(), Some("0.3.1"));
        assert_eq!(debug_dump.device_info.as_deref(), Some("Pixel 9"));
        assert_eq!(
            debug_dump.connection_summary.as_deref(),
            Some("100.64.0.10:7501")
        );
        assert_eq!(
            debug_dump.workspace_state_json.as_deref(),
            Some(r#"{"tabs":[]}"#)
        );
        assert_eq!(
            debug_dump.events_ndjson.as_deref(),
            Some("{\"event\":\"open\"}\n")
        );
        assert_eq!(debug_dump.logcat.as_deref(), Some("I/App: ok"));
        assert_eq!(debug_dump.last_crash, None);
        assert_eq!(
            debug_dump.screenshot_png_base64.as_deref(),
            Some("iVBORw0KGgo=")
        );

        let pty_resize: PtyClientCommand =
            serde_json::from_value(root["ptyResize"].clone()).expect("ptyResize");
        assert_eq!(
            pty_resize,
            PtyClientCommand::Resize {
                cols: 120,
                rows: 40
            }
        );

        let pty_restart: PtyClientCommand =
            serde_json::from_value(root["ptyRestart"].clone()).expect("ptyRestart");
        assert_eq!(
            pty_restart,
            PtyClientCommand::Restart {
                cols: Some(100),
                rows: Some(30),
            }
        );
    }

    #[test]
    fn skills_field_omitted_when_empty_and_defaults_on_legacy_json() {
        let mut msg = sample_user_message();
        msg.skills.clear();
        let val = serde_json::to_value(&msg).expect("serialize message without skills");
        assert!(val.get("skills").is_none(), "empty skills must be omitted");

        let legacy_msg: ChatMessage = serde_json::from_value(val).expect("deserialize legacy msg");
        assert!(legacy_msg.skills.is_empty());

        let mut queued = sample_queued_message();
        queued.skills.clear();
        let qval = serde_json::to_value(&queued).expect("serialize queued without skills");
        assert!(
            qval.get("skills").is_none(),
            "empty queued skills must be omitted"
        );

        let legacy_q: QueuedMessage =
            serde_json::from_value(qval).expect("deserialize legacy queued");
        assert!(legacy_q.skills.is_empty());

        let req: SendMessageRequest = serde_json::from_value(json!({
            "text": "Build a page",
            "skills": [
                { "id": "html-artifacts", "name": "HTML Artifacts", "instructions": "Build HTML" }
            ]
        }))
        .expect("deserialize SendMessageRequest with skills");
        assert_eq!(req.skills.as_ref().map(Vec::len), Some(1));

        let interrupt: InterruptTabRequest = serde_json::from_value(json!({
            "processQueue": true,
            "text": "Switch to chart",
            "skills": [
                { "id": "html-artifacts", "name": "HTML Artifacts", "instructions": "Build HTML" }
            ]
        }))
        .expect("deserialize InterruptTabRequest with skills");
        assert_eq!(interrupt.skills.as_ref().map(Vec::len), Some(1));
    }

    #[test]
    fn usage_and_session_baseline_handle_legacy_json_and_omit_none_new_fields() {
        let legacy_baseline: SessionUsageBaseline = serde_json::from_value(json!({
            "sessionId": "sess-old",
            "inputTokens": 1000,
            "outputTokens": 200,
            "thinkingTokens": null,
            "valid": true
        }))
        .expect("deserialize legacy SessionUsageBaseline");
        assert_eq!(legacy_baseline.session_id, "sess-old");
        assert_eq!(legacy_baseline.cached_input_tokens, None);
        assert_eq!(legacy_baseline.cost_usd_nanos, None);
        let serialized_baseline =
            serde_json::to_value(&legacy_baseline).expect("serialize baseline");
        assert!(serialized_baseline.get("cachedInputTokens").is_none());
        assert!(serialized_baseline.get("costUsdNanos").is_none());

        let legacy_usage: UsageStats = serde_json::from_value(json!({
            "inputTokens": 12,
            "outputTokens": 34,
            "costUsd": 0.01,
            "durationMs": 500
        }))
        .expect("deserialize legacy UsageStats");
        assert_eq!(legacy_usage.cached_input_tokens, None);
        assert_eq!(legacy_usage.session_cost_usd, None);
        let serialized_usage = serde_json::to_value(&legacy_usage).expect("serialize usage");
        assert!(serialized_usage.get("cachedInputTokens").is_none());
        assert!(serialized_usage.get("sessionCostUsd").is_none());
    }
}

/// Body of `POST /api/debug/trace`.
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartTraceRequest {
    /// Absolute folder for the trace file. Defaults to the daemon's `traces` folder.
    #[serde(default)]
    pub dir: Option<String>,
}
