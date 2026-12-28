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

/// Official remote installer for a coding-agent harness.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HarnessInstallSpec {
    /// Canonical shell command displayed to the user before running the installer.
    pub display_command: &'static str,
    /// Official HTTPS installer script URL.
    pub script_url: &'static str,
    /// Shell interpreter used to run the downloaded script (`"bash"` or `"sh"`).
    pub shell: &'static str,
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
    /// Official remote installer specification for this harness.
    fn install_spec(&self) -> HarnessInstallSpec;
}

fn shell_single_quote(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() + 2);
    out.push('\'');
    for ch in raw.chars() {
        if ch == '\'' {
            out.push_str("'\\''");
        } else {
            out.push(ch);
        }
    }
    out.push('\'');
    out
}

/// Builds the PTY startup command that downloads and runs a harness's official installer,
/// verifies the installed binary, and prints a sign-in hint before leaving an interactive shell.
///
/// Downloading to a temporary file instead of piping directly into the shell preserves both
/// download exit status in POSIX `sh` and interactive TTY stdin for installers with TUIs or prompts.
pub fn install_startup_command(harness: &dyn Harness) -> String {
    let spec = harness.install_spec();
    let name_q = shell_single_quote(harness.name());
    let display_q = shell_single_quote(spec.display_command);
    let url_q = shell_single_quote(spec.script_url);
    let binary_q = shell_single_quote(harness.binary());
    let sign_in_q = shell_single_quote(harness.sign_in_command());
    let shell = spec.shell;
    format!(
        "printf 'Installing %s...\\n  %s\\n\\n' {name_q} {display_q}; \
_at_tmp=\"$(mktemp)\" && {{ \
if command -v curl >/dev/null 2>&1; then \
curl -fsSL {url_q} -o \"$_at_tmp\"; \
elif command -v wget >/dev/null 2>&1; then \
wget -qO \"$_at_tmp\" {url_q}; \
else \
printf 'Error: curl or wget is required to install %s.\\n' {name_q} >&2; false; \
fi && {shell} \"$_at_tmp\"; \
_at_rc=$?; rm -f \"$_at_tmp\"; [ \"$_at_rc\" -eq 0 ]; \
}} && {{ \
printf '\\n'; \
hash -r 2>/dev/null || true; \
if command -v {binary_q} >/dev/null 2>&1; then \
{binary_q} --version 2>/dev/null || true; \
printf '\\n%s installed. Run %s to sign in, or close this tab and create a new %s tab.\\n\\n' {name_q} {sign_in_q} {name_q}; \
else \
printf '%s installer finished, but %s was not found on PATH yet.\\n\\n' {name_q} {binary_q}; \
fi; \
}}"
    )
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
            let spec = harness.install_spec();
            assert!(
                spec.script_url.starts_with("https://"),
                "install script_url must use https for {}",
                harness.kind()
            );
            assert!(
                matches!(spec.shell, "bash" | "sh"),
                "install shell must be bash or sh for {}",
                harness.kind()
            );
            assert!(
                spec.display_command.contains(spec.script_url),
                "display_command must reference script_url for {}",
                harness.kind()
            );
            let startup = install_startup_command(*harness);
            assert!(startup.contains(spec.script_url));
            assert!(startup.contains(harness.binary()));
            assert!(startup.contains(harness.sign_in_command()));
            let status = std::process::Command::new("sh")
                .args(["-n", "-c", &startup])
                .status()
                .expect("run sh -n");
            assert!(
                status.success(),
                "install_startup_command must be valid POSIX shell syntax for {}: {startup}",
                harness.kind()
            );
        }
    }
}
