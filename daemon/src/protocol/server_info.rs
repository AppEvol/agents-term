//! Wire types for `/api/info` (`ServerInfo`, capabilities, self-update status), agent models and
//! usage, plus the skill and HTML artifact records. The app reads `ServerInfo` and
//! `DaemonUpdateStatus` from older daemons, so those two must stay compatible.

use serde::{Deserialize, Serialize};

use super::{default_true, deserialize_opt_lenient_enum, AgentKind, DaemonUpdatePhase, WhenBusy};

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AvailableAgentInfo {
    #[serde(rename = "type")]
    pub agent_type: AgentKind,
    pub name: String,
    /// Short display label used on tab badges (falls back to `name` on older daemons).
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub binary: String,
    #[serde(default = "default_true")]
    pub available: bool,
    #[serde(default)]
    pub binary_path: Option<String>,
    /// Official shell command to install this harness when missing (`None` for shell or older daemons).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub install_command: Option<String>,
    #[serde(default)]
    pub default_model: Option<String>,
    #[serde(default)]
    pub models: Vec<AgentModelOption>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentModelsResponse {
    pub agent: AgentKind,
    #[serde(default)]
    pub default_model: Option<String>,
    #[serde(default)]
    pub models: Vec<AgentModelOption>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentUsageResponse {
    pub agent: AgentKind,
    #[serde(default)]
    pub fetched_at: i64,
    #[serde(default)]
    pub plan: Option<String>,
    #[serde(default)]
    pub items: Vec<AgentUsageItem>,
    #[serde(default)]
    pub error: Option<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AttachmentLimits {
    pub max_bytes: u64,
    pub max_per_message: usize,
    #[serde(default)]
    pub mime_types: Vec<String>,
    #[serde(default)]
    pub allow_any_file: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct ArtifactCapabilities {
    pub max_bytes: u64,
    pub max_per_tab: usize,
    #[serde(default)]
    pub mime_types: Vec<String>,
    #[serde(default)]
    pub gist_publish_available: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct SkillsCapabilities {
    pub max_per_message: usize,
    pub max_instruction_bytes: usize,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSkill {
    pub id: String,
    #[serde(default)]
    pub name: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageSkillInput {
    pub id: String,
    pub name: String,
    pub instructions: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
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

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct PtyCapabilities {
    pub version: u32,
    pub max_cols: u16,
    pub max_rows: u16,
    pub buffer_bytes: usize,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct RemindersCapabilities {
    pub max_notes: usize,
    pub max_media_per_note: usize,
    pub max_image_bytes: u64,
    pub max_html_bytes: u64,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct DaemonSelfUpdateInfo {
    pub supported: bool,
    pub rollback_available: bool,
    #[serde(default)]
    pub previous_build_hash: Option<String>,
    #[serde(default)]
    pub last_error: Option<String>,
}

/// Progress of a daemon self-update. Like [`ServerInfo`], every field is optional when read,
/// because the app follows the update of an older daemon with it.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct DaemonUpdateStatus {
    pub state: DaemonUpdatePhase,
    #[serde(default)]
    pub target_version: Option<String>,
    #[serde(default)]
    pub target_build_hash: Option<String>,
    pub current_build_hash: String,
    #[serde(default)]
    pub active_tab_ids: Vec<String>,
    pub active_turns_count: usize,
    #[serde(default, deserialize_with = "deserialize_opt_lenient_enum")]
    pub when_busy: Option<WhenBusy>,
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

/// What the daemon reports about itself when the app connects.
///
/// Every field here and in the capability structs it holds is optional when read
/// (`#[serde(default)]` on the struct). The app reads the `ServerInfo` of an older daemon to
/// find out that it is older and offer the update, so a field added later must not make that
/// older daemon's `ServerInfo` unreadable.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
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
    pub reminders: RemindersCapabilities,
    pub self_update: DaemonSelfUpdateInfo,
}

impl Default for DaemonUpdateStatus {
    fn default() -> Self {
        Self {
            state: DaemonUpdatePhase::Idle,
            target_version: None,
            target_build_hash: None,
            current_build_hash: String::new(),
            active_tab_ids: Vec::new(),
            active_turns_count: 0,
            when_busy: None,
            detail: None,
            error: None,
            rollback_available: false,
            previous_build_hash: None,
            last_error: None,
            updated_at: 0,
        }
    }
}
