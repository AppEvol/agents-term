//! Tab and chat message records, used both on the wire and in the files `crate::store` writes.

use serde::{Deserialize, Serialize};

use super::{
    default_true, deserialize_opt_trimmed_enum, is_false, AgentKind, HtmlArtifact, MessageRole,
    MessageSegmentType, MessageSkill, MessageStatus, PermissionMode, ShellMode, TabStatus,
    ToolCallStatus,
};

/// Compact snapshot of the earlier message a user prompt is replying to.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageReplyRef {
    pub message_id: String,
    #[serde(default)]
    pub role: MessageRole,
    #[serde(default)]
    pub preview: String,
}

/// Compact summary of a pinned message so the tab's pinned banner stays complete even when
/// the pinned message lives on an older, not-yet-loaded history page.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PinnedMessageSummary {
    pub id: String,
    #[serde(default)]
    pub role: MessageRole,
    #[serde(default)]
    pub preview: String,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub pinned_at: i64,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentSessionRef {
    pub kind: String,
    pub value: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueuedMessage {
    pub id: String,
    pub text: String,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub override_permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attachments: Vec<MessageAttachment>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub skills: Vec<MessageSkill>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<MessageReplyRef>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub client_mutation_id: Option<String>,
}

/// Persisted cumulative usage counters for harnesses whose CLI reports session-cumulative
/// totals across resumed turns (e.g. Codex token counters, Claude `total_cost_usd` and
/// `duration_api_ms`).
#[cfg_attr(test, derive(schemars::JsonSchema))]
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
    /// Cumulative Claude CLI `duration_api_ms` across the session (`cost-state.totalAPIDuration`)
    /// so consecutive resumed turns compute per-turn API generation duration for throughput.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_api_ms: Option<u64>,
    /// False when an intervening turn on this session ended without reporting usage, so the
    /// next cumulative report includes unattributed tokens/cost/API time and must not emit a
    /// throughput sample or per-message cost delta.
    #[serde(default = "default_true")]
    pub valid: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabRecord {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub agent: AgentKind,
    #[serde(default)]
    pub cwd: String,
    #[serde(default)]
    pub permission_mode: PermissionMode,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub system_prompt: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "deserialize_opt_trimmed_enum"
    )]
    pub shell_mode: Option<ShellMode>,
    #[serde(default)]
    pub status: TabStatus,
    #[serde(default)]
    pub status_detail: Option<String>,
    #[serde(default)]
    pub session_ref: Option<AgentSessionRef>,
    #[serde(default)]
    pub unread: bool,
    #[serde(default)]
    pub pinned: bool,
    /// True when an active non-shell turn on this tab was interrupted by a daemon restart or crash
    /// and has not yet been resumed or dismissed.
    #[serde(default)]
    pub interrupted_by_restart: bool,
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
    // Daemon bookkeeping the app does not read, so it is left out of the app's wire models.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, schemars(skip))]
    pub session_usage: Option<SessionUsageBaseline>,
    /// Exact number of messages stored for this tab (derived from message storage).
    #[serde(default)]
    pub message_count: usize,
    /// ID of the newest stored message for this tab, if any.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_message_id: Option<String>,
    /// Monotonic in-memory per-tab history sequence counter (incremented on every message or
    /// artifact mutation within the current daemon `stream_epoch`).
    #[serde(default)]
    pub seq: u64,
    /// Persistent note/reminder IDs currently attached to and exclusively locked by this open tab.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attached_note_ids: Vec<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosedTabSummary {
    pub id: String,
    pub title: String,
    pub agent: AgentKind,
    pub cwd: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "deserialize_opt_trimmed_enum"
    )]
    pub shell_mode: Option<ShellMode>,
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
            shell_mode: tab.shell_mode,
            last_message_preview: tab.last_message_preview.clone(),
            task_summary: tab.task_summary.clone(),
            closed_at: tab.closed_at,
        }
    }
}

impl TabRecord {
    pub fn is_shell(&self) -> bool {
        self.agent.is_shell()
    }

    pub fn is_pty_shell(&self) -> bool {
        self.agent.is_shell() && self.shell_mode == Some(ShellMode::Pty)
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
    pub permission_mode: Option<PermissionMode>,
    pub model: Option<Option<String>>,
    pub system_prompt: Option<Option<String>>,
    pub status: Option<TabStatus>,
    pub status_detail: Option<Option<String>>,
    pub session_ref: Option<Option<AgentSessionRef>>,
    pub session_usage: Option<Option<SessionUsageBaseline>>,
    pub unread: Option<bool>,
    pub pinned: Option<bool>,
    pub interrupted_by_restart: Option<bool>,
    pub last_message_preview: Option<Option<String>>,
    pub task_summary: Option<Option<String>>,
    pub attached_note_ids: Option<Vec<String>>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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
    #[serde(default)]
    pub status: ToolCallStatus,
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
            status: self.status,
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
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
#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSegment {
    #[serde(rename = "type")]
    pub seg_type: MessageSegmentType,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool_call_id: Option<String>,
}

impl MessageSegment {
    pub fn text(text: impl Into<String>) -> Self {
        Self {
            seg_type: MessageSegmentType::Text,
            text: Some(text.into()),
            tool_call_id: None,
        }
    }

    pub fn tool(tool_call_id: impl Into<String>) -> Self {
        Self {
            seg_type: MessageSegmentType::Tool,
            text: None,
            tool_call_id: Some(tool_call_id.into()),
        }
    }
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatMessage {
    pub id: String,
    #[serde(default)]
    pub tab_id: String,
    #[serde(default)]
    pub role: MessageRole,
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
    #[serde(
        default,
        skip_serializing_if = "Option::is_none",
        deserialize_with = "deserialize_opt_trimmed_enum"
    )]
    pub permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub status: MessageStatus,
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub client_mutation_id: Option<String>,
    /// Additional client mutation IDs when multiple queued prompts were combined into one user message.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub merged_client_mutation_ids: Vec<String>,
    /// True when the user pinned this message in the tab for quick reference.
    #[serde(default, skip_serializing_if = "is_false")]
    pub pinned: bool,
    /// Epoch milliseconds when this message was pinned, used to order pinned messages newest-first.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pinned_at: Option<i64>,
    /// Compact snapshot of the earlier message this user prompt replies to, if any.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<MessageReplyRef>,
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelThroughput {
    pub agent: AgentKind,
    pub model: String,
    pub tokens_per_second: f64,
    pub expires_at: i64,
}
