//! Typed wire and domain models shared across the daemon's HTTP routes, WebSocket events,
//! PTY control frames, on-disk store, and coding-agent harnesses.
//!
//! These types are the single definition of the app ↔ daemon JSON contract. The Android app's
//! Kotlin wire models (`WireModels.kt`) are generated from them by `kotlin_codegen.rs`, and a
//! test fails when the generated file is out of date. After changing a wire type, run:
//!
//! ```sh
//! UPDATE_CONTRACT_FIXTURES=1 cargo test --manifest-path daemon/Cargo.toml protocol::
//! ```
//!
//! See "Wire Contract" in `docs/testing.md`. Two rules still need care by hand:
//! - Persisted structs (`TabRecord`, `ChatMessage`, `QueuedMessage`) use `#[serde(default)]`
//!   and allow unknown fields so older on-disk state files continue to load cleanly.
//! - The app reads `ServerInfo` and `DaemonUpdateStatus` from an older daemon in order to update
//!   it, so every field of those stays optional when read (see `ServerInfo`).

mod desktop;
mod enums;
mod health;
mod http;
mod reminders;
mod server_info;
mod tabs;
mod ws;

#[cfg(test)]
mod contract_tests;
#[cfg(test)]
mod kotlin_codegen;

pub use desktop::*;
pub use enums::{
    AgentKind, DaemonUpdatePhase, MessageRole, MessageSegmentType, MessageStatus, PermissionMode,
    ShellMode, TabStatus, TabSyncMode, ToolCallStatus, WhenBusy,
};
pub use health::*;
pub use http::*;
pub use reminders::*;
pub use server_info::*;
pub use tabs::*;
pub use ws::*;

use enums::{deserialize_opt_lenient_enum, deserialize_opt_trimmed_enum};
use serde::{Deserialize, Deserializer};

pub(super) fn default_true() -> bool {
    true
}

pub(super) fn is_false(value: &bool) -> bool {
    !*value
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

/// On the wire a patch field is the value or `null`; leaving it out keeps the current value.
#[cfg(test)]
impl<T: schemars::JsonSchema> schemars::JsonSchema for PatchOption<T> {
    fn schema_name() -> std::borrow::Cow<'static, str> {
        <Option<T>>::schema_name()
    }

    fn json_schema(generator: &mut schemars::SchemaGenerator) -> schemars::Schema {
        <Option<T>>::json_schema(generator)
    }
}
