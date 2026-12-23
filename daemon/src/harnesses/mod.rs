//! Coding-agent harnesses (Antigravity, Claude Code, Codex).
//!
//! Each harness implements [`Harness`] in its own module, and the rest of the daemon looks
//! harnesses up through [`get`] and [`all`] instead of branching on the agent kind. To add a
//! harness, create a module next to `agy`, `claude` and `codex` and list it in [`REGISTRY`].
//! The shell agent is not a harness: it runs a persistent PTY and has no models or usage.

use std::path::Path;

pub(crate) type BoxFuture<'a, T> =
    std::pin::Pin<Box<dyn std::future::Future<Output = T> + Send + 'a>>;

pub(crate) mod agy;
pub(crate) mod claude;
pub(crate) mod codex;
pub(crate) mod models;
pub(crate) mod turn;
pub(crate) mod usage;

use crate::protocol::{AgentModelOption, AgentUsageResponse};
use turn::{PreparedTurn, TurnRequest};

/// The models a harness offers and the one its CLI uses by default.
#[derive(Clone, Default)]
pub struct ModelList {
    pub default_model: Option<String>,
    pub models: Vec<AgentModelOption>,
    /// Model to run when a tab has none: set when the CLI's configured default is not one the
    /// signed-in account can use, so turns don't fail on it.
    pub fallback_model: Option<String>,
}

/// Which output stream of the CLI a line came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OutputStream {
    Stdout,
    Stderr,
}

/// The strategy every coding-agent harness implements.
pub trait Harness: Send + Sync {
    /// Agent kind used on the wire and in stored tabs (`"agy"`, `"claude"`, ...).
    fn kind(&self) -> &'static str;
    /// Product name shown in the agent picker.
    fn name(&self) -> &'static str;
    /// Short name used as the default tab label.
    fn label(&self) -> &'static str;
    /// One-line description shown in the agent picker.
    fn description(&self) -> &'static str;
    /// CLI binary looked up on `PATH`.
    fn binary(&self) -> &'static str;
    /// The last known model list, without blocking; may start a background refresh.
    fn cached_models(&self) -> ModelList;
    /// The model list, re-read or re-discovered when `force_refresh` is set or the cache is stale.
    fn models(&self, force_refresh: bool) -> BoxFuture<'_, ModelList>;
    /// Builds the CLI arguments for one turn and the parser for the CLI's output.
    fn prepare_turn(&self, req: TurnRequest) -> PreparedTurn;
    /// Extra environment variables for the CLI process of a turn. Default: none.
    fn turn_env(&self) -> &'static [(&'static str, &'static str)] {
        &[]
    }
    /// The problem to show on the message when a stderr line of a turn reports one that the exit
    /// code hides. Default: none.
    fn stderr_warning(&self, _line: &str) -> Option<&'static str> {
        None
    }
    /// Fetches the signed-in account's remaining usage, as the `/api/agents/{agent}/usage` body.
    fn usage<'a>(&'a self, home: &'a Path) -> BoxFuture<'a, AgentUsageResponse>;
    /// Whether one line of a turn's output says the CLI is not signed in. Implemented in each
    /// harness's `sign_in` module; it should match the CLI's own events, not tool output.
    fn is_signed_out(&self, stream: OutputStream, line: &str) -> bool;
    /// Shell command that signs the CLI in interactively, run in a terminal tab.
    fn sign_in_command(&self) -> &'static str;
}

static REGISTRY: &[&dyn Harness] = &[&agy::Agy, &claude::Claude, &codex::Codex];

/// Every registered harness, in the order the app lists them.
pub fn all() -> &'static [&'static dyn Harness] {
    REGISTRY
}

/// The harness for an agent kind, or `None` for the shell and unknown kinds.
pub fn get(kind: &str) -> Option<&'static dyn Harness> {
    REGISTRY.iter().copied().find(|h| h.kind() == kind)
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;

    use super::*;

    #[test]
    fn registry_lists_unique_harnesses_and_resolves_by_kind() {
        let kinds: Vec<_> = all().iter().map(|h| h.kind()).collect();
        assert!(!kinds.is_empty());
        let unique: HashSet<_> = kinds.iter().copied().collect();
        assert_eq!(
            unique.len(),
            kinds.len(),
            "duplicate harness kinds in registry"
        );
        for kind in kinds {
            assert_eq!(get(kind).map(|h| h.kind()), Some(kind));
        }
        assert!(get("shell").is_none());
        assert!(get("unknown").is_none());
        for harness in all() {
            assert_eq!(
                crate::protocol::AgentKind::default_label(harness.kind()),
                harness.label(),
                "AgentKind::default_label drifted from harness label for {}",
                harness.kind()
            );
        }
    }
}
