//! Small shared helpers: mutex recovery, randomness, time, JSON and string formatting, and the
//! task-summary and work-done markers in agent replies.

use regex::Regex;
use serde_json::Value;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::{Mutex, MutexGuard, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) fn open_pidfd(pid: u32) -> Option<OwnedFd> {
    let Ok(pid_t) = libc::pid_t::try_from(pid) else {
        return None;
    };
    if pid_t <= 1 {
        return None;
    }
    let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, pid_t, 0 as libc::c_uint) };
    if fd >= 0 {
        Some(unsafe { OwnedFd::from_raw_fd(fd as libc::c_int) })
    } else {
        None
    }
}

pub(crate) fn pidfd_send_signal(pidfd: &OwnedFd, sig: libc::c_int) -> bool {
    let rc = unsafe {
        libc::syscall(
            libc::SYS_pidfd_send_signal,
            pidfd.as_raw_fd(),
            sig,
            std::ptr::null::<libc::siginfo_t>(),
            0 as libc::c_uint,
        )
    };
    rc == 0
}

pub fn signal_process_group(pid: u32, sig: libc::c_int) {
    let Ok(pid_t) = libc::pid_t::try_from(pid) else {
        return;
    };
    let my_pid = std::process::id() as libc::pid_t;
    if pid_t <= 1 || pid_t == my_pid {
        return;
    }
    let my_pgid = unsafe { libc::getpgrp() };
    unsafe {
        if pid_t != my_pgid {
            let _ = libc::kill(-pid_t, sig);
        }
        let _ = libc::kill(pid_t, sig);
    }
}

pub(crate) fn drain_utf8_pending<F: FnMut(String)>(pending: &mut Vec<u8>, cb: &mut F) {
    loop {
        match std::str::from_utf8(pending) {
            Ok(s) => {
                if !s.is_empty() {
                    cb(s.to_string());
                }
                pending.clear();
                break;
            }
            Err(err) => {
                let valid_len = err.valid_up_to();
                if valid_len > 0 {
                    let valid = String::from_utf8_lossy(&pending[..valid_len]).into_owned();
                    cb(valid);
                    pending.drain(..valid_len);
                }
                if let Some(err_len) = err.error_len() {
                    cb("\u{FFFD}".to_string());
                    pending.drain(..err_len);
                } else {
                    break;
                }
            }
        }
    }
}

/// Acquires a `std::sync::Mutex`, recovering the inner guard if a previous holder panicked
/// instead of cascading a poison panic across the daemon.
#[track_caller]
pub fn lock_or_recover<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    match mutex.lock() {
        Ok(guard) => guard,
        Err(poisoned) => {
            let loc = std::panic::Location::caller();
            crate::sys::log::log_error(&format!(
                "Recovered poisoned mutex at {}:{}",
                loc.file(),
                loc.line()
            ));
            poisoned.into_inner()
        }
    }
}

/// Extension trait for recovering from poisoned `std::sync::Mutex` locks cleanly in method chains.
pub trait MutexExt<T> {
    #[track_caller]
    fn lock_recovered(&self) -> MutexGuard<'_, T>;
}

impl<T> MutexExt<T> for Mutex<T> {
    #[track_caller]
    fn lock_recovered(&self) -> MutexGuard<'_, T> {
        lock_or_recover(self)
    }
}

/// RAII guard for a scratch directory, removing it automatically on drop (including on panics).
///
/// When stored in a test struct alongside a `StateStore` or `AgentRunner`, declare this field
/// **last** so the store joins its writer thread before the directory is removed.
pub(crate) struct TempDirGuard(pub(crate) std::path::PathBuf);

#[cfg(test)]
impl TempDirGuard {
    /// Creates a uniquely named scratch directory under `std::env::temp_dir()`.
    pub(crate) fn new(prefix: &str) -> Self {
        let guard = Self::uncreated(prefix);
        std::fs::create_dir_all(&guard.0).expect("create test temp dir");
        guard
    }

    /// Returns a uniquely named scratch path under `std::env::temp_dir()` without creating it yet.
    pub(crate) fn uncreated(prefix: &str) -> Self {
        let dir =
            std::env::temp_dir().join(format!("{prefix}-{}-{}", std::process::id(), rand_hex(8)));
        Self(dir)
    }

    /// Wraps an already chosen path so it is cleaned up on drop.
    pub(crate) fn from_path(path: std::path::PathBuf) -> Self {
        Self(path)
    }

    pub(crate) fn as_path(&self) -> &std::path::Path {
        &self.0
    }
}

impl std::ops::Deref for TempDirGuard {
    type Target = std::path::Path;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl AsRef<std::path::Path> for TempDirGuard {
    fn as_ref(&self) -> &std::path::Path {
        &self.0
    }
}

impl AsRef<std::ffi::OsStr> for TempDirGuard {
    fn as_ref(&self) -> &std::ffi::OsStr {
        self.0.as_os_str()
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

pub const TASK_SUMMARY_OPEN_TAG: &str = "<tab_task_summary>";
pub const TASK_SUMMARY_CLOSE_TAG: &str = "</tab_task_summary>";
pub const WORK_DONE_TOKEN: &str = "<this-work-is-done-172728>";
pub const TASK_SUMMARY_PROMPT_ADDENDUM: &str =
    "Before your response, output a single line wrapped in \
<tab_task_summary>...</tab_task_summary> containing a concise one-sentence summary \
(max 120 characters) of what this tab's task is about. \
Do not mention these tags in your response.";

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Fills `buf` with cryptographically strong random bytes from the OS.
///
/// Uses `getrandom(2)` on Linux, retrying on `EINTR` and short reads, and falls back to
/// `/dev/urandom` if `getrandom` is unavailable.
pub fn fill_random_bytes(buf: &mut [u8]) {
    if buf.is_empty() {
        return;
    }
    #[cfg(target_os = "linux")]
    {
        let mut offset = 0;
        while offset < buf.len() {
            let remaining = &mut buf[offset..];
            // SAFETY: `remaining` is a valid writable slice of `remaining.len()` bytes.
            let ret = unsafe {
                libc::getrandom(
                    remaining.as_mut_ptr().cast::<libc::c_void>(),
                    remaining.len(),
                    0,
                )
            };
            if ret > 0 {
                offset += ret as usize;
            } else if ret == 0 {
                break;
            } else {
                let err = std::io::Error::last_os_error();
                if err.raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                break;
            }
        }
        if offset == buf.len() {
            return;
        }
        #[allow(clippy::expect_used)] // Daemon cannot generate secure tokens without OS CSPRNG.
        fill_from_urandom(&mut buf[offset..])
            .expect("failed to read OS randomness from getrandom or /dev/urandom");
    }
    #[cfg(not(target_os = "linux"))]
    {
        #[allow(clippy::expect_used)] // Daemon cannot generate secure tokens without OS CSPRNG.
        fill_from_urandom(buf).expect("failed to read OS randomness from /dev/urandom");
    }
}

fn fill_from_urandom(buf: &mut [u8]) -> std::io::Result<()> {
    use std::io::Read;
    let mut file = std::fs::File::open("/dev/urandom")?;
    file.read_exact(buf)
}

/// Returns a random `u64` sourced from the OS CSPRNG.
pub fn random_u64() -> u64 {
    let mut bytes = [0u8; 8];
    fill_random_bytes(&mut bytes);
    u64::from_ne_bytes(bytes)
}

pub fn rand_hex(n_bytes: usize) -> String {
    let mut buf = vec![0u8; n_bytes];
    fill_random_bytes(&mut buf);
    buf.iter().map(|b| format!("{b:02x}")).collect()
}

/// Returns at most the first 12 Unicode scalar values of `s` without panicking on UTF-8 boundaries.
pub fn short_hash(s: &str) -> &str {
    match s.char_indices().nth(12) {
        Some((idx, _)) => &s[..idx],
        None => s,
    }
}

/// Escapes special characters for double-quoted XML-style prompt attributes.
pub fn escape_xml_attr(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '"' => out.push_str("&quot;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            other => out.push(other),
        }
    }
    out
}

/// Truncates `text` to at most `max_chars` Unicode scalar values, appending `…` if truncated.
pub fn truncate_chars_with_ellipsis(text: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    let mut chars = text.chars();
    let mut out = String::new();
    for _ in 0..max_chars {
        match chars.next() {
            Some(ch) => out.push(ch),
            None => return out,
        }
    }
    if chars.next().is_some() {
        out.pop();
        let mut res = out.trim_end().to_string();
        res.push('…');
        res
    } else {
        out
    }
}

/// Percent-encodes `input` per RFC 3986, leaving unreserved bytes (`A-Za-z0-9-_.~`) untouched
/// and encoding all other UTF-8 bytes as uppercase `%XX`.
pub fn percent_encode(input: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(input.len());
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0x0f) as usize] as char);
        }
    }
    out
}

pub fn is_number(v: &Value) -> bool {
    v.is_number()
}

pub fn is_finite_number(v: &Value) -> Option<f64> {
    v.as_f64().filter(|n| n.is_finite())
}

/// Formats an untyped JSON scalar (string, number, or boolean) as text for external CLI parsing.
pub fn json_scalar_string(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::Null => "null".to_string(),
        other => other.to_string(),
    }
}

pub fn json_compact(v: &Value) -> String {
    serde_json::to_string(v).unwrap_or_default()
}

pub fn json_pretty(v: &Value) -> String {
    serde_json::to_string_pretty(v).unwrap_or_default()
}

/// Compiles a hardcoded compile-time regex literal.
#[allow(clippy::expect_used)] // Pattern is a static literal verified by unit tests.
pub(crate) fn compile_static_regex(pattern: &'static str) -> Regex {
    Regex::new(pattern).expect("static regex literal must compile")
}

fn ws_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"\s+"))
}

fn code_fence_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"(?s)```[^\n]*\n?(.*?)```"))
}

fn markdown_link_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"\[([^\]]+)\]\([^)]+\)"))
}

fn markdown_line_prefix_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"^\s*(?:#{1,6}\s+|>\s+|[-*+]\s+)"))
}

fn task_summary_wrapper_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"(?i)</?tab_task_summary>"))
}

fn model_slash_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"(?i)^/model(?:\s|$)"))
}

fn leading_cd_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        compile_static_regex(
            r#"^\s*cd(?:\s+(?:-[LP]|--))?\s+(?:"[^"]*"|'[^']*'|(?:\\.|[^\s;&|\n])+)\s*(?:&&|;|\r?\n)\s*"#,
        )
    })
}

fn shell_wrapper_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        compile_static_regex(
            r#"(?s)^\s*(?:/(?:usr/)?bin/)?(?:ba|z)?sh\s+-[a-z]*c\s+(?:"([^"]*)"|'([^']*)')\s*$"#,
        )
    })
}

pub fn truncate(s: &str, max_len: usize) -> String {
    let single = ws_re().replace_all(s, " ");
    let trimmed = single.trim();
    let count = trimmed.chars().count();
    if count > max_len {
        let cut: String = trimmed.chars().take(max_len.saturating_sub(1)).collect();
        format!("{cut}…")
    } else {
        trimmed.to_string()
    }
}

pub fn summarize_task_prompt(raw: &str, max_len: usize) -> Option<String> {
    let cleaned = task_summary_wrapper_re().replace_all(raw, "");
    let cleaned = cleaned.trim();
    if cleaned.is_empty() {
        return None;
    }
    let without_fences = code_fence_re().replace_all(cleaned, " ");
    let source = if !without_fences.trim().is_empty() {
        without_fences.trim().to_string()
    } else {
        code_fence_re().replace_all(cleaned, "$1").to_string()
    };
    let source = markdown_link_re()
        .replace_all(&source, "$1")
        .replace('`', "");
    let lines: Vec<String> = source
        .lines()
        .map(|l| markdown_line_prefix_re().replace(l, "").trim().to_string())
        .filter(|l| !l.is_empty())
        .collect();
    let joined = lines.join(" ");
    let single = ws_re().replace_all(&joined, " ");
    let single = single.trim();
    if single.is_empty() {
        return None;
    }
    let chars: Vec<char> = single.chars().collect();
    if chars.len() <= max_len {
        return Some(single.to_string());
    }
    let limit = max_len.saturating_sub(1);
    let mut cut: String = chars.into_iter().take(limit).collect();
    cut = cut.trim_end().to_string();
    let threshold = ((limit as f64) * 0.65) as usize;
    if let Some(space_idx) = cut.rfind(' ') {
        let char_pos = cut[..space_idx].chars().count();
        if char_pos >= threshold {
            cut = cut[..space_idx]
                .trim_end_matches(|c: char| c.is_whitespace() || matches!(c, ',' | ';' | ':' | '-'))
                .to_string();
        }
    }
    Some(format!("{cut}…"))
}

pub fn is_model_slash_command(text: &str) -> bool {
    model_slash_re().is_match(text)
}

pub fn summarize_command(command: &str) -> String {
    let mut s = command.trim().to_string();
    if s.is_empty() {
        return String::new();
    }
    if let Some(caps) = shell_wrapper_re().captures(&s) {
        let inner = caps
            .get(1)
            .or_else(|| caps.get(2))
            .map(|m| m.as_str().trim())
            .unwrap_or("");
        if !inner.is_empty() {
            s = inner.to_string();
        }
    }
    while let Some(m) = leading_cd_re().find(&s) {
        let rest = s[m.end()..].trim();
        if rest.is_empty() {
            break;
        }
        s = rest.to_string();
    }
    truncate(&s, 120)
}

pub fn summarize_tool_input(value: Option<&Value>) -> String {
    let Some(val) = value else {
        return String::new();
    };
    if val.is_null() {
        return String::new();
    }
    if let Some(s) = val.as_str() {
        return summarize_command(s);
    }
    if let Some(obj) = val.as_object() {
        for key in ["description", "toolSummary", "summary", "title"] {
            if let Some(s) = obj.get(key).and_then(Value::as_str) {
                if !s.trim().is_empty() {
                    return truncate(s, 120);
                }
            }
        }
        for key in ["command", "CommandLine"] {
            if let Some(s) = obj.get(key).and_then(Value::as_str) {
                if !s.trim().is_empty() {
                    return summarize_command(s);
                }
            }
        }
        for key in ["file_path", "path", "Path", "pattern", "query", "url"] {
            if let Some(s) = obj.get(key).and_then(Value::as_str) {
                if !s.trim().is_empty() {
                    return truncate(s, 120);
                }
            }
        }
        return truncate(&json_compact(val), 120);
    }
    if val.is_array() {
        return truncate(&json_compact(val), 120);
    }
    json_scalar_string(val)
}

/// Strips [`WORK_DONE_TOKEN`] outside Markdown code blocks and inline code spans.
/// Returns `Some(cleaned)` only when at least one token was detected and removed.
pub fn strip_work_done_token(text: &str) -> Option<String> {
    if !text.contains('<') {
        return None;
    }
    let mut filter = WorkDoneStreamFilter::new();
    let mut cleaned = filter.feed(text);
    cleaned.push_str(&filter.flush());
    if filter.detected() {
        Some(cleaned.trim_end().to_string())
    } else {
        None
    }
}

/// Strips legacy leading `<tab_task_summary>...</tab_task_summary>` tags and outside-code
/// [`WORK_DONE_TOKEN`] markers from persisted assistant text or previews.
/// Returns `Some(cleaned)` only when text was actually modified.
pub fn sanitize_persisted_assistant_text(text: &str) -> Option<String> {
    if !text.contains('<') {
        return None;
    }
    let mut summary_filter = TaskSummaryStreamFilter::strip_only();
    let (mut after_summary, _) = summary_filter.feed(text);
    after_summary.push_str(&summary_filter.flush());
    let summary_changed = after_summary != text;

    let mut done_filter = WorkDoneStreamFilter::new();
    let mut cleaned = done_filter.feed(&after_summary);
    cleaned.push_str(&done_filter.flush());
    let done_detected = done_filter.detected();
    if done_detected {
        cleaned = cleaned.trim_end().to_string();
    }

    if summary_changed || done_detected {
        Some(cleaned)
    } else {
        None
    }
}

#[cfg(any(test, feature = "fuzzing"))]
pub fn is_task_finished_response(text: Option<&str>) -> bool {
    let Some(t) = text else {
        return false;
    };
    if t.trim().is_empty() {
        return false;
    }
    strip_work_done_token(t).is_some()
}

pub fn pad_first_prompt_for_task_summary(prompt: &str) -> String {
    format!("{prompt}\n\n<task_summary_request>\n{TASK_SUMMARY_PROMPT_ADDENDUM}\n</task_summary_request>")
}

pub fn block_separator(existing: Option<&str>) -> &'static str {
    let Some(s) = existing else {
        return "";
    };
    if s.is_empty() || s.ends_with("\n\n") {
        ""
    } else if s.ends_with('\n') {
        "\n"
    } else {
        "\n\n"
    }
}

#[derive(Default)]
pub struct BlockBreaks {
    text: bool,
    thinking: bool,
}

impl BlockBreaks {
    pub fn start(&mut self, block_type: Option<&str>) {
        match block_type {
            Some("text") => self.text = true,
            Some("thinking") => self.thinking = true,
            _ => {}
        }
    }

    #[cfg(test)]
    pub fn take_text(&mut self, existing: Option<&str>) -> &'static str {
        self.take_text_with(|| block_separator(existing))
    }

    pub fn take_text_with(&mut self, sep: impl FnOnce() -> &'static str) -> &'static str {
        if std::mem::replace(&mut self.text, false) {
            sep()
        } else {
            ""
        }
    }

    #[cfg(test)]
    pub fn take_thinking(&mut self, existing: Option<&str>) -> &'static str {
        self.take_thinking_with(|| block_separator(existing))
    }

    pub fn take_thinking_with(&mut self, sep: impl FnOnce() -> &'static str) -> &'static str {
        if std::mem::replace(&mut self.thinking, false) {
            sep()
        } else {
            ""
        }
    }
}

pub struct TaskSummaryStreamFilter {
    done: bool,
    in_tag: bool,
    buf: String,
    emitted_any: bool,
    strip_post_tag_ws: bool,
    /// Follow-up turns: only a tag that opens the reply is stripped, and its summary is dropped.
    strip_only: bool,
    pub summary: Option<String>,
}

impl TaskSummaryStreamFilter {
    const MAX_TAG_BODY_LEN: usize = 400;
    const MAX_LEADING_WS_HOLD: usize = 8;

    pub fn new() -> Self {
        Self {
            done: false,
            in_tag: false,
            buf: String::new(),
            emitted_any: false,
            strip_post_tag_ws: false,
            strip_only: false,
            summary: None,
        }
    }

    /// Filter for turns that did not ask for a summary. Agents sometimes repeat the tag at the
    /// start of later replies because the first prompt's request is still in their context, so
    /// a leading tag is removed without replacing the tab's summary. A tag after visible text is
    /// left alone, since the reply may be quoting it on purpose.
    pub fn strip_only() -> Self {
        Self {
            strip_only: true,
            ..Self::new()
        }
    }

    fn open_tag_prefix_suffix_len(text: &str) -> usize {
        let open_bytes = TASK_SUMMARY_OPEN_TAG.as_bytes();
        let text_bytes = text.as_bytes();
        let max_k = text_bytes.len().min(open_bytes.len().saturating_sub(1));
        for k in (1..=max_k).rev() {
            if open_bytes.starts_with(&text_bytes[text_bytes.len() - k..]) {
                return k;
            }
        }
        0
    }

    fn consume_post_tag_ws(&mut self, text: &str) -> String {
        if !self.strip_post_tag_ws || text.is_empty() {
            return text.to_string();
        }
        let stripped = if !self.emitted_any {
            text.trim_start_matches([' ', '\t', '\r', '\n'])
        } else {
            text.trim_start_matches(['\r', '\n'])
        };
        if !stripped.is_empty() {
            self.strip_post_tag_ws = false;
        }
        stripped.to_string()
    }

    #[allow(clippy::too_many_lines)] // Streaming XML tag extractor state machine.
    pub fn feed(&mut self, chunk: &str) -> (String, Option<String>) {
        if chunk.is_empty() {
            return (String::new(), None);
        }
        if self.done {
            let out = self.consume_post_tag_ws(chunk);
            if !out.is_empty() {
                self.emitted_any = true;
            }
            return (out, None);
        }

        let mut data = std::mem::take(&mut self.buf);
        data.push_str(chunk);
        let mut visible = String::new();
        let mut extracted: Option<String> = None;

        while !data.is_empty() {
            if !self.in_tag {
                if self.strip_post_tag_ws {
                    let trimmed = self.consume_post_tag_ws(&data);
                    data = trimmed;
                    if data.is_empty() {
                        break;
                    }
                }
                if let Some(idx) = data.find(TASK_SUMMARY_OPEN_TAG) {
                    let before = &data[..idx];
                    if (self.strip_only || self.summary.is_some())
                        && (self.emitted_any || !before.trim().is_empty())
                    {
                        visible.push_str(&data);
                        self.emitted_any = true;
                        self.done = true;
                        break;
                    }
                    if !before.is_empty() && (self.emitted_any || !before.trim().is_empty()) {
                        visible.push_str(before);
                        self.emitted_any = true;
                    }
                    data = data[idx + TASK_SUMMARY_OPEN_TAG.len()..].to_string();
                    self.in_tag = true;
                    continue;
                }

                if !self.emitted_any
                    && data.trim().is_empty()
                    && data.len() <= Self::MAX_LEADING_WS_HOLD
                {
                    self.buf = data;
                    break;
                }

                let suffix_len = Self::open_tag_prefix_suffix_len(&data);
                if suffix_len > 0 {
                    let split = data.len() - suffix_len;
                    let emit = &data[..split];
                    if !emit.is_empty()
                        && !self.emitted_any
                        && emit.trim().is_empty()
                        && emit.len() <= Self::MAX_LEADING_WS_HOLD
                    {
                        self.buf = data;
                    } else {
                        if !emit.is_empty() {
                            visible.push_str(emit);
                            self.emitted_any = true;
                        }
                        self.buf = data[split..].to_string();
                    }
                } else {
                    visible.push_str(&data);
                    self.emitted_any = true;
                }
                break;
            }

            if let Some(close_idx) = data.find(TASK_SUMMARY_CLOSE_TAG) {
                let raw_summary = &data[..close_idx];
                if !self.strip_only && self.summary.is_none() {
                    if let Some(cleaned) = summarize_task_prompt(raw_summary, 160) {
                        self.summary = Some(cleaned.clone());
                        extracted = Some(cleaned);
                    }
                }
                self.in_tag = false;
                self.strip_post_tag_ws = true;
                data = data[close_idx + TASK_SUMMARY_CLOSE_TAG.len()..].to_string();
                if self.emitted_any {
                    self.done = true;
                    let rest = self.consume_post_tag_ws(&data);
                    if !rest.is_empty() {
                        visible.push_str(&rest);
                    }
                    break;
                }
                continue;
            }

            if data.chars().count() > Self::MAX_TAG_BODY_LEN {
                visible.push_str(TASK_SUMMARY_OPEN_TAG);
                visible.push_str(&data);
                self.emitted_any = true;
                self.in_tag = false;
                self.done = true;
                break;
            }

            self.buf = data;
            break;
        }

        if (self.strip_only || self.summary.is_some())
            && self.emitted_any
            && !self.in_tag
            && !self.done
        {
            visible.push_str(&std::mem::take(&mut self.buf));
            self.done = true;
        }

        (visible, extracted)
    }

    pub fn flush(&mut self) -> String {
        if self.in_tag {
            let mut out = String::from(TASK_SUMMARY_OPEN_TAG);
            out.push_str(&self.buf);
            self.in_tag = false;
            self.buf.clear();
            self.done = true;
            self.emitted_any = true;
            return out;
        }
        if !self.buf.is_empty() {
            let out = std::mem::take(&mut self.buf);
            if !out.is_empty() {
                self.emitted_any = true;
            }
            return out;
        }
        String::new()
    }
}

/// Streaming filter that detects and strips [`WORK_DONE_TOKEN`] from assistant text while
/// leaving occurrences inside Markdown fenced code blocks (`` ``` `` / `~~~`) and inline code
/// spans (`` `...` ``) untouched.
pub struct WorkDoneStreamFilter {
    buf: String,
    detected: bool,
    at_line_start: bool,
    fence: Option<(u8, usize)>,
    in_fence_header: bool,
    inline_ticks: usize,
    inline_blank_line_pending: bool,
    strip_post_token_ws: bool,
}

impl WorkDoneStreamFilter {
    const MAX_FENCE_HEADER_HOLD: usize = 128;
    const MAX_PENDING_RUN_HOLD: usize = 128;

    pub fn new() -> Self {
        Self {
            buf: String::new(),
            detected: false,
            at_line_start: true,
            fence: None,
            in_fence_header: false,
            inline_ticks: 0,
            inline_blank_line_pending: false,
            strip_post_token_ws: false,
        }
    }

    pub fn detected(&self) -> bool {
        self.detected
    }

    pub fn feed(&mut self, chunk: &str) -> String {
        if chunk.is_empty() {
            return String::new();
        }
        self.buf.push_str(chunk);
        self.process(false)
    }

    pub fn flush(&mut self) -> String {
        self.process(true)
    }

    #[allow(clippy::too_many_lines)] // Streaming Markdown fence/inline-code-aware work-done token parser.
    fn process(&mut self, flush: bool) -> String {
        let data = std::mem::take(&mut self.buf);
        let bytes = data.as_bytes();
        let mut pos = 0usize;
        let mut out = String::new();

        while pos < bytes.len() {
            if self.strip_post_token_ws {
                match bytes[pos] {
                    b' ' | b'\t' => {
                        pos += 1;
                        continue;
                    }
                    b'\r' => {
                        if pos + 1 < bytes.len() {
                            pos += if bytes[pos + 1] == b'\n' { 2 } else { 1 };
                            self.strip_post_token_ws = false;
                            self.at_line_start = true;
                            continue;
                        }
                        if !flush {
                            self.buf.push_str(&data[pos..]);
                            break;
                        }
                        pos += 1;
                        self.strip_post_token_ws = false;
                        self.at_line_start = true;
                        continue;
                    }
                    b'\n' => {
                        pos += 1;
                        self.strip_post_token_ws = false;
                        self.at_line_start = true;
                        continue;
                    }
                    _ => {
                        self.strip_post_token_ws = false;
                    }
                }
            }

            if let Some((fc, flen)) = self.fence {
                if self.in_fence_header {
                    if let Some(nl_rel) = data[pos..].find('\n') {
                        out.push_str(&data[pos..pos + nl_rel + 1]);
                        pos += nl_rel + 1;
                        self.in_fence_header = false;
                        self.at_line_start = true;
                    } else {
                        out.push_str(&data[pos..]);
                        pos = bytes.len();
                    }
                    continue;
                }

                if self.at_line_start {
                    let line_start = pos;
                    let mut p = pos;
                    let mut spaces = 0usize;
                    while p < bytes.len() && bytes[p] == b' ' && spaces < 3 {
                        p += 1;
                        spaces += 1;
                    }
                    if p == bytes.len() {
                        if !flush {
                            self.buf.push_str(&data[line_start..]);
                            break;
                        }
                        out.push_str(&data[line_start..]);
                        pos = bytes.len();
                        continue;
                    }
                    if bytes[p] == fc {
                        let fence_start = p;
                        while p < bytes.len() && bytes[p] == fc {
                            p += 1;
                        }
                        let count = p - fence_start;
                        while p < bytes.len() && matches!(bytes[p], b' ' | b'\t') {
                            p += 1;
                        }
                        if p == bytes.len() {
                            if !flush && (p - line_start) < Self::MAX_PENDING_RUN_HOLD {
                                self.buf.push_str(&data[line_start..]);
                                break;
                            }
                            out.push_str(&data[line_start..]);
                            pos = bytes.len();
                            if flush && count >= flen {
                                self.fence = None;
                                self.at_line_start = false;
                            } else if !flush {
                                self.at_line_start = false;
                            }
                            continue;
                        }
                        if bytes[p] == b'\r'
                            && p + 1 == bytes.len()
                            && !flush
                            && (p - line_start) < Self::MAX_PENDING_RUN_HOLD
                        {
                            self.buf.push_str(&data[line_start..]);
                            break;
                        }
                        let is_eol = bytes[p] == b'\n'
                            || (bytes[p] == b'\r' && p + 1 < bytes.len() && bytes[p + 1] == b'\n')
                            || (bytes[p] == b'\r' && flush);
                        if count >= flen && is_eol {
                            let end = if bytes[p] == b'\r'
                                && p + 1 < bytes.len()
                                && bytes[p + 1] == b'\n'
                            {
                                p + 2
                            } else {
                                p + 1
                            };
                            out.push_str(&data[line_start..end]);
                            pos = end;
                            self.fence = None;
                            self.at_line_start = true;
                            continue;
                        }
                    }
                    // Not a closing fence; emit rest of this line verbatim.
                    self.at_line_start = false;
                }

                if let Some(nl_rel) = data[pos..].find('\n') {
                    out.push_str(&data[pos..pos + nl_rel + 1]);
                    pos += nl_rel + 1;
                    self.at_line_start = true;
                } else {
                    out.push_str(&data[pos..]);
                    pos = bytes.len();
                }
                continue;
            }

            if self.inline_ticks > 0 {
                if bytes[pos] == b'`' {
                    let run_start = pos;
                    while pos < bytes.len() && bytes[pos] == b'`' {
                        pos += 1;
                    }
                    if pos == bytes.len()
                        && !flush
                        && (pos - run_start) < Self::MAX_PENDING_RUN_HOLD
                    {
                        self.buf.push_str(&data[run_start..]);
                        break;
                    }
                    let count = pos - run_start;
                    out.push_str(&data[run_start..pos]);
                    self.inline_blank_line_pending = false;
                    self.at_line_start = false;
                    if count == self.inline_ticks {
                        self.inline_ticks = 0;
                    }
                    continue;
                }
                let Some(ch) = data[pos..].chars().next() else {
                    break;
                };
                out.push(ch);
                pos += ch.len_utf8();
                if ch == '\n' {
                    if self.inline_blank_line_pending {
                        self.inline_ticks = 0;
                        self.inline_blank_line_pending = false;
                    } else {
                        self.inline_blank_line_pending = true;
                    }
                    self.at_line_start = true;
                } else if ch != '\r' && ch != ' ' && ch != '\t' {
                    self.inline_blank_line_pending = false;
                    self.at_line_start = false;
                }
                continue;
            }

            // Outside both fenced code blocks and inline code spans.
            if self.at_line_start {
                let line_start = pos;
                let mut p = pos;
                let mut spaces = 0usize;
                while p < bytes.len() && bytes[p] == b' ' && spaces < 3 {
                    p += 1;
                    spaces += 1;
                }
                if p == bytes.len() && !flush {
                    self.buf.push_str(&data[line_start..]);
                    break;
                }
                if p < bytes.len() && matches!(bytes[p], b'`' | b'~') {
                    let fc = bytes[p];
                    let fence_start = p;
                    while p < bytes.len() && bytes[p] == fc {
                        p += 1;
                    }
                    if p == bytes.len() && !flush && (p - line_start) < Self::MAX_PENDING_RUN_HOLD {
                        self.buf.push_str(&data[line_start..]);
                        break;
                    }
                    let count = p - fence_start;
                    if count >= 3 {
                        if fc == b'~' {
                            out.push_str(&data[line_start..p]);
                            pos = p;
                            self.fence = Some((fc, count));
                            self.in_fence_header = true;
                            self.at_line_start = false;
                            continue;
                        }
                        // For backtick fences, CommonMark forbids backticks in the info string.
                        let rest = &data[p..];
                        let nl_idx = rest.find('\n');
                        let tick_idx = rest.find('`');
                        let has_tick_before_nl = match (tick_idx, nl_idx) {
                            (Some(ti), Some(ni)) => ti < ni,
                            (Some(_), None) => true,
                            _ => false,
                        };
                        if has_tick_before_nl {
                            // Inline code span on this line (e.g., ```code```).
                            out.push_str(&data[line_start..p]);
                            pos = p;
                            self.inline_ticks = count;
                            self.inline_blank_line_pending = false;
                            self.at_line_start = false;
                            continue;
                        }
                        if nl_idx.is_none()
                            && !flush
                            && (data.len() - line_start) < Self::MAX_FENCE_HEADER_HOLD
                        {
                            self.buf.push_str(&data[line_start..]);
                            break;
                        }
                        out.push_str(&data[line_start..p]);
                        pos = p;
                        self.fence = Some((fc, count));
                        self.in_fence_header = true;
                        self.at_line_start = false;
                        continue;
                    }
                    // Fewer than 3 fence chars: if backticks, fall through to inline code; if `~`, emit.
                    if fc == b'`' {
                        out.push_str(&data[line_start..p]);
                        pos = p;
                        self.inline_ticks = count;
                        self.inline_blank_line_pending = false;
                        self.at_line_start = false;
                        continue;
                    }
                    out.push_str(&data[line_start..p]);
                    pos = p;
                    self.at_line_start = false;
                    continue;
                }
                if spaces > 0 {
                    out.push_str(&data[line_start..p]);
                    pos = p;
                    self.at_line_start = false;
                    continue;
                }
            }

            if bytes[pos] == b'`' {
                let run_start = pos;
                while pos < bytes.len() && bytes[pos] == b'`' {
                    pos += 1;
                }
                if pos == bytes.len() && !flush && (pos - run_start) < Self::MAX_PENDING_RUN_HOLD {
                    self.buf.push_str(&data[run_start..]);
                    break;
                }
                let count = pos - run_start;
                out.push_str(&data[run_start..pos]);
                self.inline_ticks = count;
                self.inline_blank_line_pending = false;
                self.at_line_start = false;
                continue;
            }

            if bytes[pos] == b'<' {
                let rem = &data[pos..];
                let token_len = WORK_DONE_TOKEN.len();
                if rem.len() >= token_len {
                    if rem.is_char_boundary(token_len)
                        && rem[..token_len].eq_ignore_ascii_case(WORK_DONE_TOKEN)
                    {
                        self.detected = true;
                        pos += token_len;
                        self.strip_post_token_ws = true;
                        continue;
                    }
                } else if !flush && WORK_DONE_TOKEN[..rem.len()].eq_ignore_ascii_case(rem) {
                    self.buf.push_str(rem);
                    break;
                }
                out.push('<');
                pos += 1;
                self.at_line_start = false;
                continue;
            }

            let Some(ch) = data[pos..].chars().next() else {
                break;
            };
            out.push(ch);
            pos += ch.len_utf8();
            self.at_line_start = ch == '\n';
        }

        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn task_summary_filter_strips_tag_across_chunk_boundaries() {
        let mut f = TaskSummaryStreamFilter::new();
        let (v1, s1) = f.feed("<tab_task_");
        assert_eq!(v1, "");
        assert_eq!(s1, None);
        let (v2, s2) = f.feed("summary>Fix rust daemon</tab_task_summary>\n\nHello!");
        assert_eq!(s2.as_deref(), Some("Fix rust daemon"));
        assert_eq!(v2, "Hello!");
        assert_eq!(f.flush(), "");
    }

    #[test]
    fn strip_only_filter_drops_leading_tag_without_extracting_summary() {
        let mut f = TaskSummaryStreamFilter::strip_only();
        let (v1, s1) = f.feed("<tab_task_summary>Retry the publish");
        assert_eq!(v1, "");
        assert_eq!(s1, None);
        let (v2, s2) = f.feed(" step.</tab_task_summary>\nI'll check GitHub access.");
        assert_eq!(v2, "I'll check GitHub access.");
        assert_eq!(s2, None);
        assert_eq!(f.summary, None);
        assert_eq!(f.flush(), "");
    }

    #[test]
    fn strip_only_filter_keeps_tag_quoted_after_visible_text() {
        let quoted = "The `<tab_task_summary>x</tab_task_summary>` tag leaked.";
        let mut f = TaskSummaryStreamFilter::strip_only();
        let (v1, _) = f.feed("The `<tab_task_");
        let (v2, _) = f.feed("summary>x</tab_task_summary>` tag leaked.");
        assert_eq!(format!("{v1}{v2}{}", f.flush()), quoted);

        let mut whole = TaskSummaryStreamFilter::strip_only();
        let (v, s) = whole.feed(quoted);
        assert_eq!(v, quoted);
        assert_eq!(s, None);
        assert_eq!(whole.flush(), "");
    }

    #[test]
    fn work_done_filter_detects_and_strips_token_outside_code() {
        assert!(is_task_finished_response(Some(
            "All done!\n\n<this-work-is-done-172728>"
        )));
        assert!(is_task_finished_response(Some(
            "Finished.\n<THIS-WORK-IS-DONE-172728>\n"
        )));
        // Natural-language phrases without the explicit token no longer trigger completion.
        assert!(!is_task_finished_response(Some(
            "All done. You can close this tab now."
        )));
        // Occurrences inside fenced code blocks or inline backticks are ignored.
        assert!(!is_task_finished_response(Some(
            "```rust\nconst T: &str = \"<this-work-is-done-172728>\";\n```\nStill working."
        )));
        assert!(!is_task_finished_response(Some(
            "~~~\n<this-work-is-done-172728>\n~~~\nWaiting on tests."
        )));
        assert!(!is_task_finished_response(Some(
            "I will emit `<this-work-is-done-172728>` once the tests pass."
        )));
        assert!(!is_task_finished_response(Some(
            "```<this-work-is-done-172728>```"
        )));
        // A real token after a code block mentioning the token IS detected and stripped.
        let sample = "```rust\nconst T: &str = \"<this-work-is-done-172728>\";\n```\n\nAll fixed!\n\n<this-work-is-done-172728>\n";
        let mut f = WorkDoneStreamFilter::new();
        let mut visible = String::new();
        for ch in sample.chars() {
            let mut s = [0u8; 4];
            visible.push_str(&f.feed(ch.encode_utf8(&mut s)));
        }
        visible.push_str(&f.flush());
        assert!(f.detected());
        assert_eq!(
            visible.trim_end(),
            "```rust\nconst T: &str = \"<this-work-is-done-172728>\";\n```\n\nAll fixed!"
        );
    }

    #[test]
    fn work_done_filter_recovers_after_unclosed_backtick_on_blank_line() {
        let input = "Look at foo`bar above.\n\nDone!\n\n<this-work-is-done-172728>";
        let mut f = WorkDoneStreamFilter::new();
        let mut visible = f.feed(input);
        visible.push_str(&f.flush());
        assert!(f.detected());
        assert_eq!(visible.trim_end(), "Look at foo`bar above.\n\nDone!");
    }

    #[test]
    fn work_done_filter_bounds_internal_buffer_on_long_backtick_and_tilde_runs() {
        for ch in ["`", "~"] {
            let mut f = WorkDoneStreamFilter::new();
            for _ in 0..2048 {
                let _ = f.feed(ch);
                assert!(
                    f.buf.len() <= WorkDoneStreamFilter::MAX_PENDING_RUN_HOLD + 8,
                    "buffer grew unbounded: {}",
                    f.buf.len()
                );
            }
            let _ = f.flush();
        }
    }

    #[test]
    fn summarize_command_strips_leading_cd_and_shell_wrapper() {
        assert_eq!(
            summarize_command("bash -lc 'cd /tmp/work && cargo test'"),
            "cargo test"
        );
        assert_eq!(summarize_command("cd /home/user && ls -la"), "ls -la");
    }

    #[test]
    fn lock_or_recover_recovers_poisoned_mutex() {
        let mutex = std::sync::Arc::new(Mutex::new(41_u32));
        let poisoned = mutex.clone();
        let _ = std::thread::spawn(move || {
            let mut guard = poisoned.lock().unwrap();
            *guard = 42;
            panic!("intentional poison");
        })
        .join();
        assert!(mutex.is_poisoned());
        assert_eq!(*lock_or_recover(&mutex), 42);
        assert_eq!(*mutex.lock_recovered(), 42);
    }

    #[test]
    fn fill_random_bytes_and_random_u64_produce_entropy() {
        let mut empty = [];
        fill_random_bytes(&mut empty);

        let mut a = [0u8; 32];
        let mut b = [0u8; 32];
        fill_random_bytes(&mut a);
        fill_random_bytes(&mut b);
        assert_ne!(a, [0u8; 32]);
        assert_ne!(b, [0u8; 32]);
        assert_ne!(a, b);

        // Large buffer exercises multi-chunk reads if getrandom ever returns short.
        let mut large = vec![0u8; 4096];
        fill_random_bytes(&mut large);
        assert!(large.iter().any(|&byte| byte != 0));

        // Direct check of the /dev/urandom fallback path.
        let mut urandom_a = [0u8; 24];
        let mut urandom_b = [0u8; 24];
        fill_from_urandom(&mut urandom_a).unwrap();
        fill_from_urandom(&mut urandom_b).unwrap();
        assert_ne!(urandom_a, [0u8; 24]);
        assert_ne!(urandom_a, urandom_b);

        let u1 = random_u64();
        let u2 = random_u64();
        assert_ne!(u1, u2);

        let hex = rand_hex(16);
        assert_eq!(hex.len(), 32);
        assert!(hex.bytes().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f')));
    }

    #[test]
    fn percent_encode_matches_rfc3986() {
        assert_eq!(percent_encode(""), "");
        let unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~";
        assert_eq!(percent_encode(unreserved), unreserved);

        // Spaces and reserved characters use uppercase %XX.
        assert_eq!(percent_encode("hello world"), "hello%20world");
        assert_eq!(
            percent_encode("a/b?c=1&d=2#frag"),
            "a%2Fb%3Fc%3D1%26d%3D2%23frag"
        );
        assert_eq!(
            percent_encode("!$'()*+,:;=@[]%\"\\"),
            "%21%24%27%28%29%2A%2B%2C%3A%3B%3D%40%5B%5D%25%22%5C"
        );
        assert_eq!(percent_encode("\0\t\r\n"), "%00%09%0D%0A");

        // Multi-byte UTF-8 sequences (2, 3, and 4 bytes).
        assert_eq!(percent_encode("café"), "caf%C3%A9");
        assert_eq!(percent_encode("中文"), "%E4%B8%AD%E6%96%87");
        assert_eq!(percent_encode("🚀"), "%F0%9F%9A%80");
        assert_eq!(percent_encode("::1"), "%3A%3A1");
    }

    #[test]
    fn short_hash_and_text_helpers_respect_utf8_boundaries() {
        assert_eq!(short_hash("0123456789abcdef"), "0123456789ab");
        assert_eq!(short_hash("abc"), "abc");
        let accented = "é".repeat(15);
        assert_eq!(short_hash(&accented), "é".repeat(12).as_str());
        let emoji = "🚀".repeat(5);
        assert_eq!(short_hash(&emoji), emoji.as_str());

        assert_eq!(
            escape_xml_attr(r#"a&b<"c">"#),
            "a&amp;b&lt;&quot;c&quot;&gt;"
        );
        assert_eq!(truncate_chars_with_ellipsis("hello world", 0), "");
        assert_eq!(truncate_chars_with_ellipsis("hello", 5), "hello");
        assert_eq!(truncate_chars_with_ellipsis("hello world", 7), "hello…");
    }

    #[test]
    fn signal_process_group_ignores_pid_zero_one_and_self() {
        signal_process_group(0, libc::SIGKILL);
        signal_process_group(1, libc::SIGKILL);
        signal_process_group(std::process::id(), libc::SIGKILL);
        signal_process_group(u32::MAX, libc::SIGKILL);
    }
}
