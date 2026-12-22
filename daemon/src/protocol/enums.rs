//! Wire enums and extensible identifier types shared across the daemon and Android app.
//!
//! Closed enums (`TabStatus`, `MessageRole`, `MessageStatus`, `ToolCallStatus`, `PermissionMode`,
//! `ShellMode`, `TabSyncMode`, `MessageSegmentType`, `WhenBusy`) represent fixed matching-version
//! contracts. Open wire types (`DaemonUpdatePhase`, `AgentKind`) tolerate unrecognized wire values
//! because `ServerInfo` and `DaemonUpdateStatus` cross daemon versions during self-update and the
//! harness registry is extensible.

use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::borrow::Borrow;
use std::convert::Infallible;
use std::fmt;
use std::ops::Deref;
use std::str::FromStr;

/// Error returned when parsing a closed protocol enum from an unrecognized wire string.
#[derive(Clone, Debug, PartialEq, Eq, thiserror::Error)]
#[error("invalid {type_name} value '{value}': expected {expected}")]
pub struct ParseWireEnumError {
    pub type_name: &'static str,
    pub value: String,
    pub expected: &'static str,
}

impl ParseWireEnumError {
    fn new(type_name: &'static str, value: &str, expected: &'static str) -> Self {
        Self {
            type_name,
            value: value.to_string(),
            expected,
        }
    }
}

/// Lifecycle status of an agent or shell tab.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TabStatus {
    #[default]
    Idle,
    Working,
    Blocked,
    Done,
    Error,
}

impl TabStatus {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Working => "working",
            Self::Blocked => "blocked",
            Self::Done => "done",
            Self::Error => "error",
        }
    }
}

impl AsRef<str> for TabStatus {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for TabStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for TabStatus {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "idle" => Ok(Self::Idle),
            "working" => Ok(Self::Working),
            "blocked" => Ok(Self::Blocked),
            "done" => Ok(Self::Done),
            "error" => Ok(Self::Error),
            other => Err(ParseWireEnumError::new(
                "TabStatus",
                other,
                "'idle', 'working', 'blocked', 'done', or 'error'",
            )),
        }
    }
}

/// Author role of a chat message.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageRole {
    User,
    #[default]
    Assistant,
}

impl MessageRole {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::User => "user",
            Self::Assistant => "assistant",
        }
    }
}

impl AsRef<str> for MessageRole {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for MessageRole {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for MessageRole {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "user" => Ok(Self::User),
            "assistant" => Ok(Self::Assistant),
            other => Err(ParseWireEnumError::new(
                "MessageRole",
                other,
                "'user' or 'assistant'",
            )),
        }
    }
}

/// Completion state of a chat message.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageStatus {
    Streaming,
    #[default]
    Complete,
    Error,
    Interrupted,
}

impl MessageStatus {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Streaming => "streaming",
            Self::Complete => "complete",
            Self::Error => "error",
            Self::Interrupted => "interrupted",
        }
    }
}

impl AsRef<str> for MessageStatus {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for MessageStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for MessageStatus {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "streaming" => Ok(Self::Streaming),
            "complete" => Ok(Self::Complete),
            "error" => Ok(Self::Error),
            "interrupted" => Ok(Self::Interrupted),
            other => Err(ParseWireEnumError::new(
                "MessageStatus",
                other,
                "'streaming', 'complete', 'error', or 'interrupted'",
            )),
        }
    }
}

/// Execution state of a tool invocation inside an assistant message.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ToolCallStatus {
    #[default]
    Running,
    Done,
    Error,
    Denied,
    Stopped,
}

impl ToolCallStatus {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Running => "running",
            Self::Done => "done",
            Self::Error => "error",
            Self::Denied => "denied",
            Self::Stopped => "stopped",
        }
    }
}

impl AsRef<str> for ToolCallStatus {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for ToolCallStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for ToolCallStatus {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "running" => Ok(Self::Running),
            "done" => Ok(Self::Done),
            "error" => Ok(Self::Error),
            "denied" => Ok(Self::Denied),
            "stopped" => Ok(Self::Stopped),
            other => Err(ParseWireEnumError::new(
                "ToolCallStatus",
                other,
                "'running', 'done', 'error', 'denied', or 'stopped'",
            )),
        }
    }
}

/// Tool-execution permission policy for an agent tab or single turn override.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum PermissionMode {
    #[default]
    FullAccess,
    AcceptEdits,
    Plan,
    Default,
}

impl PermissionMode {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::FullAccess => "full-access",
            Self::AcceptEdits => "accept-edits",
            Self::Plan => "plan",
            Self::Default => "default",
        }
    }
}

impl AsRef<str> for PermissionMode {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for PermissionMode {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for PermissionMode {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "full-access" => Ok(Self::FullAccess),
            "accept-edits" => Ok(Self::AcceptEdits),
            "plan" => Ok(Self::Plan),
            "default" => Ok(Self::Default),
            other => Err(ParseWireEnumError::new(
                "PermissionMode",
                other,
                "'full-access', 'accept-edits', 'plan', or 'default'",
            )),
        }
    }
}

/// Execution mode of a shell tab (`command` request/response or interactive `pty`).
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ShellMode {
    Command,
    Pty,
}

impl ShellMode {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Command => "command",
            Self::Pty => "pty",
        }
    }
}

impl AsRef<str> for ShellMode {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for ShellMode {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for ShellMode {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "command" => Ok(Self::Command),
            "pty" => Ok(Self::Pty),
            other => Err(ParseWireEnumError::new(
                "ShellMode",
                other,
                "'command' or 'pty'",
            )),
        }
    }
}

/// Synchronization strategy reported by `WsServerEvent::TabSync`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TabSyncMode {
    UpToDate,
    Delta,
    Reset,
}

impl TabSyncMode {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::UpToDate => "up_to_date",
            Self::Delta => "delta",
            Self::Reset => "reset",
        }
    }
}

impl AsRef<str> for TabSyncMode {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for TabSyncMode {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for TabSyncMode {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "up_to_date" => Ok(Self::UpToDate),
            "delta" => Ok(Self::Delta),
            "reset" => Ok(Self::Reset),
            other => Err(ParseWireEnumError::new(
                "TabSyncMode",
                other,
                "'up_to_date', 'delta', or 'reset'",
            )),
        }
    }
}

/// Kind of segment inside an ordered `ChatMessage.segments` list.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageSegmentType {
    Text,
    Tool,
}

impl MessageSegmentType {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Text => "text",
            Self::Tool => "tool",
        }
    }
}

impl AsRef<str> for MessageSegmentType {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for MessageSegmentType {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for MessageSegmentType {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "text" => Ok(Self::Text),
            "tool" => Ok(Self::Tool),
            other => Err(ParseWireEnumError::new(
                "MessageSegmentType",
                other,
                "'text' or 'tool'",
            )),
        }
    }
}

/// Policy for daemon self-update or rollback when agent turns are currently running.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WhenBusy {
    Defer,
    Reject,
    Force,
}

impl WhenBusy {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Defer => "defer",
            Self::Reject => "reject",
            Self::Force => "force",
        }
    }
}

impl AsRef<str> for WhenBusy {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for WhenBusy {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for WhenBusy {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "defer" => Ok(Self::Defer),
            "reject" => Ok(Self::Reject),
            "force" => Ok(Self::Force),
            other => Err(ParseWireEnumError::new(
                "WhenBusy",
                other,
                "'defer', 'reject', or 'force'",
            )),
        }
    }
}

/// Lifecycle phase of a daemon self-update.
///
/// Tolerates unknown wire strings because `DaemonUpdateStatus` crosses daemon versions during
/// self-update.
#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
pub enum DaemonUpdatePhase {
    #[default]
    Idle,
    Checking,
    Downloading,
    Verifying,
    PendingRestart,
    Restarting,
    UpToDate,
    Error,
    Unknown(String),
}

impl DaemonUpdatePhase {
    #[cfg(test)]
    pub const KNOWN_WIRE_VALUES: &'static [&'static str] = &[
        "idle",
        "checking",
        "downloading",
        "verifying",
        "pending_restart",
        "restarting",
        "up_to_date",
        "error",
    ];

    pub fn from_wire_value(raw: &str) -> Self {
        match raw {
            "idle" => Self::Idle,
            "checking" => Self::Checking,
            "downloading" => Self::Downloading,
            "verifying" => Self::Verifying,
            "pending_restart" => Self::PendingRestart,
            "restarting" => Self::Restarting,
            "up_to_date" => Self::UpToDate,
            "error" => Self::Error,
            other => Self::Unknown(other.to_string()),
        }
    }

    pub fn as_str(&self) -> &str {
        match self {
            Self::Idle => "idle",
            Self::Checking => "checking",
            Self::Downloading => "downloading",
            Self::Verifying => "verifying",
            Self::PendingRestart => "pending_restart",
            Self::Restarting => "restarting",
            Self::UpToDate => "up_to_date",
            Self::Error => "error",
            Self::Unknown(raw) => raw.as_str(),
        }
    }

    pub fn is_in_flight(&self) -> bool {
        matches!(
            self,
            Self::Checking | Self::Downloading | Self::Verifying | Self::Restarting
        )
    }
}

impl AsRef<str> for DaemonUpdatePhase {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for DaemonUpdatePhase {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for DaemonUpdatePhase {
    type Err = Infallible;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        Ok(Self::from_wire_value(s))
    }
}

impl Serialize for DaemonUpdatePhase {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(self.as_str())
    }
}

impl<'de> Deserialize<'de> for DaemonUpdatePhase {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let raw = String::deserialize(deserializer)?;
        Ok(Self::from_wire_value(&raw))
    }
}

#[cfg(test)]
impl schemars::JsonSchema for DaemonUpdatePhase {
    fn schema_name() -> std::borrow::Cow<'static, str> {
        std::borrow::Cow::Borrowed("DaemonUpdatePhase")
    }

    fn json_schema(_generator: &mut schemars::SchemaGenerator) -> schemars::Schema {
        schemars::json_schema!({
            "type": "string",
            "description": "Lifecycle phase of a daemon self-update. Tolerates unrecognized phase strings across daemon versions.",
            "x-open-enum": {
                "values": Self::KNOWN_WIRE_VALUES,
                "unknownVariant": "Unknown"
            }
        })
    }
}

/// Identifier of a coding-agent harness (`"agy"`, `"claude"`, `"codex"`) or the built-in shell
/// (`"shell"`).
///
/// Kept open as a transparent string newtype so new harnesses registered on the VM daemon work
/// cleanly across versions.
#[derive(Clone, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct AgentKind(pub String);

impl AgentKind {
    pub const AGY: &'static str = "agy";
    pub const CLAUDE: &'static str = "claude";
    pub const CODEX: &'static str = "codex";
    pub const SHELL: &'static str = "shell";
    #[cfg(test)]
    pub const KNOWN_WIRE_VALUES: &'static [&'static str] =
        &[Self::AGY, Self::CLAUDE, Self::CODEX, Self::SHELL];

    pub fn new(kind: impl Into<String>) -> Self {
        Self(kind.into())
    }

    /// Default tab label for an agent kind; unknown kinds are shown as they are. Lives here rather
    /// than in `harnesses` because the store needs it and may not depend on them; a test in
    /// `harnesses` keeps it equal to each `Harness::label`.
    pub fn default_label(agent: &str) -> &str {
        match agent {
            Self::CLAUDE => "Claude",
            Self::CODEX => "Codex",
            Self::AGY => "Antigravity",
            Self::SHELL => "Shell",
            other => other,
        }
    }

    pub fn agy() -> Self {
        Self(Self::AGY.to_string())
    }

    pub fn claude() -> Self {
        Self(Self::CLAUDE.to_string())
    }

    pub fn codex() -> Self {
        Self(Self::CODEX.to_string())
    }

    pub fn shell() -> Self {
        Self(Self::SHELL.to_string())
    }

    pub fn as_str(&self) -> &str {
        self.0.as_str()
    }

    pub fn is_shell(&self) -> bool {
        self.0 == Self::SHELL
    }
}

impl Deref for AgentKind {
    type Target = str;

    fn deref(&self) -> &Self::Target {
        self.as_str()
    }
}

impl AsRef<str> for AgentKind {
    fn as_ref(&self) -> &str {
        self.as_str()
    }
}

impl Borrow<str> for AgentKind {
    fn borrow(&self) -> &str {
        self.as_str()
    }
}

impl fmt::Display for AgentKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for AgentKind {
    type Err = Infallible;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        Ok(Self(s.to_string()))
    }
}

impl From<String> for AgentKind {
    fn from(value: String) -> Self {
        Self(value)
    }
}

impl From<&str> for AgentKind {
    fn from(value: &str) -> Self {
        Self(value.to_string())
    }
}

impl From<&String> for AgentKind {
    fn from(value: &String) -> Self {
        Self(value.clone())
    }
}

impl From<AgentKind> for String {
    fn from(value: AgentKind) -> Self {
        value.0
    }
}

impl PartialEq<str> for AgentKind {
    fn eq(&self, other: &str) -> bool {
        self.0 == other
    }
}

impl PartialEq<&str> for AgentKind {
    fn eq(&self, other: &&str) -> bool {
        self.0 == *other
    }
}

impl PartialEq<String> for AgentKind {
    fn eq(&self, other: &String) -> bool {
        self.0 == *other
    }
}

#[cfg(test)]
impl schemars::JsonSchema for AgentKind {
    fn schema_name() -> std::borrow::Cow<'static, str> {
        std::borrow::Cow::Borrowed("AgentKind")
    }

    fn json_schema(_generator: &mut schemars::SchemaGenerator) -> schemars::Schema {
        schemars::json_schema!({
            "type": "string",
            "description": "Identifier of a coding-agent harness or the built-in shell. Tolerates unrecognized harness identifiers so new VM harnesses work across versions.",
            "x-open-enum": {
                "values": Self::KNOWN_WIRE_VALUES,
                "unknownVariant": "Other"
            }
        })
    }
}

/// Deserializes an optional enum string while trimming whitespace and treating blank strings as
/// `None`. Non-empty unrecognized values still fail deserialization (HTTP 400 on request bodies).
pub(super) fn deserialize_opt_trimmed_enum<'de, D, T>(
    deserializer: D,
) -> Result<Option<T>, D::Error>
where
    D: Deserializer<'de>,
    T: FromStr,
    T::Err: fmt::Display,
{
    let raw = Option::<String>::deserialize(deserializer)?;
    let Some(trimmed) = raw.as_deref().map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    T::from_str(trimmed)
        .map(Some)
        .map_err(serde::de::Error::custom)
}

/// Deserializes an optional enum string on cross-version responses (`DaemonUpdateStatus`),
/// treating blank or unrecognized wire strings as `None` instead of failing to parse the response.
pub(super) fn deserialize_opt_lenient_enum<'de, D, T>(
    deserializer: D,
) -> Result<Option<T>, D::Error>
where
    D: Deserializer<'de>,
    T: FromStr,
{
    let raw = Option::<String>::deserialize(deserializer)?;
    let Some(trimmed) = raw.as_deref().map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    Ok(T::from_str(trimmed).ok())
}
