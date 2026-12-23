//! Keeps `claude -p` from cutting off background subagents and workflows.
//!
//! By default `claude -p` waits 10 minutes after its last turn for background work, then stops
//! the work, discards its partial results and still exits with code 0.

/// `0` makes the CLI wait until the background work finishes.
pub(super) const TURN_ENV: &[(&str, &str)] = &[("CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS", "0")];

/// The cap can still apply, for example when the user's Claude settings set the variable, so the
/// CLI's notice about it is shown instead of letting the turn look complete.
pub(super) fn stopped_warning(line: &str) -> Option<&'static str> {
    line.trim_start()
        .starts_with("Background tasks still running")
        .then_some(
            "Claude Code stopped background tasks that were still running, so their results are \
             missing. Check CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS in your Claude settings.",
        )
}
