use regex::Regex;
use std::sync::OnceLock;

use crate::protocol::TabRecord;
use crate::sys::config::{
    agents_debugging_tips_path, tab_attachments_dir, WORK_DONE_SYSTEM_INSTRUCTION,
};

pub(crate) const MAX_SHELL_OUTPUT_BYTES: usize = 512 * 1024;
/// Maximum trailing stderr bytes retained for error summaries on turn exit.
pub(crate) const MAX_STDERR_SUMMARY_BYTES: usize = 64 * 1024;
/// Maximum bytes buffered for a single unterminated JSONL stdout line from a harness CLI.
pub(crate) const MAX_HARNESS_STDOUT_LINE_BYTES: usize = 8 * 1024 * 1024;
/// Maximum bytes buffered for a single unterminated stderr line from a harness CLI.
pub(crate) const MAX_HARNESS_STDERR_LINE_BYTES: usize = 64 * 1024;

/// Appends `chunk` to `buf` while retaining at most the trailing `max_bytes` (aligned to UTF-8).
pub(crate) fn push_capped_tail(buf: &mut String, chunk: &str, max_bytes: usize) {
    if chunk.is_empty() || max_bytes == 0 {
        return;
    }
    if chunk.len() >= max_bytes {
        buf.clear();
        let mut start = chunk.len() - max_bytes;
        while start < chunk.len() && !chunk.is_char_boundary(start) {
            start += 1;
        }
        buf.push_str(&chunk[start..]);
        return;
    }
    buf.push_str(chunk);
    if buf.len() > max_bytes {
        let mut drop_len = buf.len() - max_bytes;
        while drop_len < buf.len() && !buf.is_char_boundary(drop_len) {
            drop_len += 1;
        }
        buf.drain(..drop_len);
    }
}

/// Splits a stream of UTF-8 chunks into `\n`-delimited lines while enforcing a hard per-line byte
/// cap. Lines exceeding `max_bytes` are discarded up to the next newline instead of growing RAM.
pub(crate) struct BoundedLineSplitter {
    buf: String,
    max_bytes: usize,
    discarding: bool,
    dropped_lines: usize,
}

impl BoundedLineSplitter {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            buf: String::new(),
            max_bytes,
            discarding: false,
            dropped_lines: 0,
        }
    }

    pub(crate) fn push_chunk(&mut self, chunk: &str, mut on_line: impl FnMut(&str)) {
        let mut rest = chunk;
        while let Some(idx) = rest.find('\n') {
            let segment = &rest[..idx];
            rest = &rest[idx + 1..];
            if self.discarding {
                self.discarding = false;
                self.buf.clear();
                continue;
            }
            if self.buf.len().saturating_add(segment.len()) > self.max_bytes {
                self.buf.clear();
                self.dropped_lines += 1;
                continue;
            }
            self.buf.push_str(segment);
            if self.buf.ends_with('\r') {
                self.buf.pop();
            }
            let line = std::mem::take(&mut self.buf);
            on_line(&line);
        }
        if rest.is_empty() || self.discarding {
            return;
        }
        if self.buf.len().saturating_add(rest.len()) > self.max_bytes {
            self.buf.clear();
            self.discarding = true;
            self.dropped_lines += 1;
        } else {
            self.buf.push_str(rest);
        }
    }

    pub(crate) fn finish(&mut self, mut on_line: impl FnMut(&str)) {
        if self.discarding {
            self.discarding = false;
            self.buf.clear();
            return;
        }
        let tail = std::mem::take(&mut self.buf);
        if !tail.trim().is_empty() {
            on_line(tail.trim_end_matches('\r'));
        }
    }

    pub(crate) fn dropped_lines(&self) -> usize {
        self.dropped_lines
    }
}

fn floor_char_boundary(s: &str, mut idx: usize) -> usize {
    idx = idx.min(s.len());
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    idx
}

/// Bounds streamed command-mode shell output so runaway commands cannot OOM the daemon.
pub(crate) struct ShellOutputTracker {
    max_bytes: usize,
    pub(super) emitted_bytes: usize,
    pub(super) fence_open: bool,
    truncated: bool,
    last_ended_with_newline: bool,
}

impl ShellOutputTracker {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            max_bytes,
            emitted_bytes: 0,
            fence_open: false,
            truncated: false,
            last_ended_with_newline: false,
        }
    }

    /// Consumes a stdout/stderr chunk and returns the Markdown delta to emit (if any).
    pub(crate) fn push_chunk(&mut self, chunk: &str) -> Option<String> {
        if chunk.is_empty() || self.truncated {
            return None;
        }
        let remaining = self.max_bytes.saturating_sub(self.emitted_bytes);
        let mut out = String::new();
        if chunk.len() <= remaining {
            if !self.fence_open {
                self.fence_open = true;
                out.push_str("```text\n");
            }
            out.push_str(chunk);
            self.emitted_bytes += chunk.len();
            self.last_ended_with_newline = chunk.ends_with('\n');
            return Some(out);
        }

        let cut = floor_char_boundary(chunk, remaining);
        let prefix = &chunk[..cut];
        if !prefix.is_empty() {
            if !self.fence_open {
                self.fence_open = true;
                out.push_str("```text\n");
            }
            out.push_str(prefix);
            self.emitted_bytes += prefix.len();
            self.last_ended_with_newline = prefix.ends_with('\n');
        }
        if self.fence_open {
            if !self.last_ended_with_newline {
                out.push('\n');
            }
            out.push_str("```\n\n");
            self.fence_open = false;
        }
        self.truncated = true;
        let limit_kib = self.max_bytes / 1024;
        out.push_str(&format!(
            "*Output truncated at {limit_kib} KiB. Use an interactive terminal tab for high-volume output.*"
        ));
        Some(out)
    }

    pub(crate) fn close_fence(&mut self) -> Option<&'static str> {
        if !self.fence_open {
            return None;
        }
        self.fence_open = false;
        Some(if self.last_ended_with_newline {
            "```"
        } else {
            "\n```"
        })
    }
}

pub(super) fn model_cmd_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| crate::sys::util::compile_static_regex(r"(?i)^/model(?:\s+(.*))?$"))
}

pub(super) fn model_reset_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| crate::sys::util::compile_static_regex(r"(?i)^(?:default|reset|auto)$"))
}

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
