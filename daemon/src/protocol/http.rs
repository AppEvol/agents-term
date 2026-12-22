//! Request and response bodies of the REST API that have no topic file of their own. WebSocket
//! messages are in `ws.rs`, and the tab and message records in `tabs.rs`.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{
    deserialize_opt_trimmed_enum, AgentKind, ChatMessage, ClosedTabSummary, HtmlArtifact,
    MessageAttachment, MessageSkillInput, PatchOption, PermissionMode, PinnedMessageSummary,
    QueuedMessage, ReminderNote, ShellMode, TabRecord, TabStatus, ToolCallItem, WhenBusy,
};

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OkResponse {
    pub ok: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonUpdateRequest {
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub expected_hash: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub when_busy: Option<WhenBusy>,
    #[serde(default)]
    pub force: Option<bool>,
    // The three custom-URL fields are for the CLI and are not part of the app's wire models.
    #[serde(default)]
    #[cfg_attr(test, schemars(skip))]
    pub release_base_url: PatchOption<Value>,
    #[serde(default, rename = "release_base_url")]
    #[cfg_attr(test, schemars(skip))]
    pub release_base_url_snake: PatchOption<Value>,
    #[serde(default)]
    #[cfg_attr(test, schemars(skip))]
    pub url: PatchOption<Value>,
}

impl DaemonUpdateRequest {
    pub fn has_custom_url(&self) -> bool {
        !matches!(self.release_base_url, PatchOption::Absent)
            || !matches!(self.release_base_url_snake, PatchOption::Absent)
            || !matches!(self.url, PatchOption::Absent)
    }
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonRollbackRequest {
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub when_busy: Option<WhenBusy>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateTabRequest {
    #[serde(default)]
    pub agent: Option<AgentKind>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub system_prompt: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub shell_mode: Option<ShellMode>,
    #[serde(default)]
    pub attached_note_ids: Option<Vec<String>>,
    /// Full note snapshots checked out from the phone when creating a tab with attached notes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub attached_notes: Option<Vec<ReminderNote>>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateTabRequest {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub model: PatchOption<String>,
    #[serde(default)]
    pub system_prompt: PatchOption<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub status: Option<TabStatus>,
    #[serde(default)]
    pub pinned: Option<bool>,
    #[serde(default)]
    pub interrupted_by_restart: Option<bool>,
}

/// Maximum byte length accepted for a `clientMutationId` token.
pub const MAX_CLIENT_MUTATION_ID_LEN: usize = 128;

/// Normalizes and validates an optional `clientMutationId`.
///
/// Blank or missing values normalize to `Ok(None)`. Non-empty values must be at most
/// [`MAX_CLIENT_MUTATION_ID_LEN`] ASCII characters from `[A-Za-z0-9_.:-]`.
pub fn normalize_client_mutation_id(raw: Option<&str>) -> Result<Option<String>, &'static str> {
    let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    if trimmed.len() > MAX_CLIENT_MUTATION_ID_LEN {
        return Err("clientMutationId exceeds 128 characters");
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b':'))
    {
        return Err("clientMutationId contains invalid characters");
    }
    Ok(Some(trimmed.to_string()))
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendMessageRequest {
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub override_permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub skills: Option<Vec<MessageSkillInput>>,
    #[serde(default)]
    pub reply_to_message_id: Option<String>,
    #[serde(default)]
    pub client_mutation_id: Option<String>,
}

/// Body of `PATCH /api/tabs/:id/messages/:message`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateMessageRequest {
    #[serde(default)]
    pub pinned: Option<bool>,
}

/// Body of `POST /api/tabs/:id/messages/:message/edit`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditMessageRequest {
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub override_permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub skills: Option<Vec<MessageSkillInput>>,
    #[serde(default)]
    pub reply_to_message_id: Option<String>,
    #[serde(default)]
    pub client_mutation_id: Option<String>,
}

/// Body of `PATCH /api/tabs/:id/queue/:item`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateQueuedMessageRequest {
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub reply_to_message_id: Option<String>,
}

/// Response for single-message mutations such as `PATCH /api/tabs/:id/messages/:message`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleMessageResponse {
    pub message: ChatMessage,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InterruptTabRequest {
    #[serde(default)]
    pub process_queue: Option<bool>,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_trimmed_enum")]
    pub override_permission_mode: Option<PermissionMode>,
    #[serde(default)]
    pub attachments: Option<Vec<String>>,
    #[serde(default)]
    pub skills: Option<Vec<MessageSkillInput>>,
    #[serde(default)]
    pub reply_to_message_id: Option<String>,
    #[serde(default)]
    pub client_mutation_id: Option<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendStdinRequest {
    #[serde(default)]
    pub data: Option<String>,
    #[serde(default)]
    pub eof: Option<bool>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabsResponse {
    pub tabs: Vec<TabRecord>,
    #[serde(default)]
    pub active_tab_id: Option<String>,
    #[serde(default)]
    pub closed_tabs: Vec<ClosedTabSummary>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosedTabsResponse {
    pub closed_tabs: Vec<ClosedTabSummary>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleTabResponse {
    pub tab: TabRecord,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteTabResponse {
    pub ok: bool,
    pub closed_tab: Option<ClosedTabSummary>,
    pub pruned_tab_ids: Vec<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviveTabResponse {
    pub tab: TabRecord,
    pub messages: Vec<ChatMessage>,
    #[serde(default)]
    pub artifacts: Vec<HtmlArtifact>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pinned_messages: Vec<PinnedMessageSummary>,
    #[serde(default)]
    pub has_more: bool,
    #[serde(default)]
    pub total_count: usize,
    #[serde(default)]
    pub seq: u64,
    #[serde(default)]
    pub stream_epoch: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabMessagesResponse {
    pub tab: TabRecord,
    pub messages: Vec<ChatMessage>,
    #[serde(default)]
    pub artifacts: Vec<HtmlArtifact>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pinned_messages: Vec<PinnedMessageSummary>,
    #[serde(default)]
    pub has_more: bool,
    #[serde(default)]
    pub total_count: usize,
    /// True when the response is an incremental catch-up after the requested `afterSeq`.
    #[serde(default)]
    pub incremental: bool,
    /// Tab sequence number captured atomically with `messages`.
    #[serde(default)]
    pub seq: u64,
    /// Daemon process stream epoch matching `WsServerEvent::Snapshot.stream_epoch`.
    #[serde(default)]
    pub stream_epoch: String,
    /// ID of the message immediately preceding `messages[0]` when `incremental == true`
    /// (or the newest message when `messages` is empty), used as an exact splice anchor.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub prev_message_id: Option<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolCallResponse {
    pub tool_call: ToolCallItem,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtifactsResponse {
    pub artifacts: Vec<HtmlArtifact>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleArtifactResponse {
    pub artifact: HtmlArtifact,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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
#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishArtifactGistRequest {
    #[serde(default)]
    pub force: Option<bool>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueActionResponse {
    pub ok: bool,
    pub tab: Option<TabRecord>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadAttachmentResponse {
    pub attachment: MessageAttachment,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FsDirectoryEntry {
    pub name: String,
    pub path: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FsListResponse {
    pub path: String,
    #[serde(default)]
    pub parent: Option<String>,
    #[serde(default)]
    pub directories: Vec<FsDirectoryEntry>,
    pub exists: bool,
    #[serde(default)]
    pub truncated: bool,
    #[serde(default)]
    pub total_count: usize,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpSummary {
    pub dir_name: String,
    pub remote_dir: String,
    pub files: Vec<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DebugDumpsListResponse {
    pub root: String,
    pub dumps: Vec<DebugDumpSummary>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppCommandSuccessResponse {
    pub ok: bool,
    pub client_id: String,
    pub command: String,
    pub elapsed_ms: i64,
    pub result: Value,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppCommandErrorResponse {
    pub ok: bool,
    pub code: String,
    pub error: String,
}

/// Body of `POST /api/debug/trace`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartTraceRequest {
    /// Absolute folder for the trace file. Defaults to the daemon's `traces` folder.
    #[serde(default)]
    pub dir: Option<String>,
}
