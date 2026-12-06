//! Typed wire and domain models shared across the daemon's HTTP routes, WebSocket events,
//! PTY control frames, on-disk store, and coding-agent harnesses.
//!
//! Keep all serialized field names and nullability backward compatible with released Android
//! builds (`app/src/main/java/com/appevol/agentsterm/data/Models.kt`):
//! - Never emit explicit JSON `null` for non-nullable Kotlin fields with defaults (Moshi KSP
//!   rejects `null` on non-null parameters even when a default value exists).
//! - Persisted structs (`TabRecord`, `ChatMessage`, `QueuedMessage`) use `#[serde(default)]`
//!   and allow unknown fields so older on-disk state files continue to load cleanly.

mod http;
mod server_info;
mod tabs;
mod ws;

#[cfg(test)]
mod contract_tests;

pub use http::*;
pub use server_info::*;
pub use tabs::*;
pub use ws::*;

use serde::{Deserialize, Deserializer};

pub(super) fn default_permission_mode() -> String {
    "full-access".to_string()
}

pub(super) fn default_tab_status() -> String {
    "idle".to_string()
}

pub(super) fn default_tool_status() -> String {
    "running".to_string()
}

pub(super) fn default_msg_status() -> String {
    "complete".to_string()
}

pub(super) fn default_true() -> bool {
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
