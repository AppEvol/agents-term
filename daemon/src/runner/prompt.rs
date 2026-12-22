//! The system prompt and attachment folder passed to a harness turn.
//!
//! User prompt context (attachments, skills, replies, notes) is added in `lifecycle.rs`.

use crate::protocol::TabRecord;
use crate::sys::config::{
    agents_debugging_tips_path, tab_attachments_dir, WORK_DONE_SYSTEM_INSTRUCTION,
};

/// The tab's image attachment folder, once the app has uploaded something into it.
pub(super) fn existing_attachments_dir(tab_id: &str) -> Option<String> {
    tab_attachments_dir(tab_id)
        .filter(|dir| dir.is_dir())
        .map(|dir| dir.to_string_lossy().into_owned())
}

pub(super) fn tab_system_prompt(tab: &TabRecord) -> Option<String> {
    tab.system_prompt
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

/// Standing guardrail injected into Antigravity (`agy`) turns so the agent does not leave a
/// background `run_command` waiting on an interactive user action (login URL, 2FA, approval).
pub(super) const AGY_BACKGROUND_TASK_INSTRUCTION: &str = "Interactive commands waiting on the user: never leave a background `run_command` waiting on an action the user must perform (such as a login link, OAuth/Tailscale approval, 2FA prompt, or manual confirmation). If a command needs user action, detach it on the host or capture its URL/output with a short timeout, report the link or instructions, and end your turn so the user is notified and can reply once done.";

pub(super) fn effective_system_prompt(tab: &TabRecord) -> String {
    let prompt = match tab_system_prompt(tab) {
        Some(sp) if sp.contains(WORK_DONE_SYSTEM_INSTRUCTION) => sp,
        Some(sp) => format!("{sp}\n\n{WORK_DONE_SYSTEM_INSTRUCTION}"),
        None => WORK_DONE_SYSTEM_INSTRUCTION.to_string(),
    };
    let mut prompt = format!(
        "{prompt}\n\nFor help debugging a tab from its on-screen ID, read `{}`.",
        agents_debugging_tips_path().display()
    );
    if tab.agent == "agy" && !prompt.contains(AGY_BACKGROUND_TASK_INSTRUCTION) {
        prompt.push_str("\n\n");
        prompt.push_str(AGY_BACKGROUND_TASK_INSTRUCTION);
    }
    prompt
}
