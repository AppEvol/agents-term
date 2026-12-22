//! Leveled logfmt logging and request ids. Performance tracing is in `trace.rs`.

use jiff::Timestamp;
use std::io::{self, Write};
use std::sync::atomic::{AtomicU8, Ordering};

use crate::sys::util::rand_hex;

/// Maximum length accepted for an incoming `X-Request-Id` header.
pub const MAX_REQUEST_ID_LEN: usize = 64;

/// Structured log levels ordered from least verbose (`Error`) to most verbose (`Debug`).
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
#[repr(u8)]
pub enum LogLevel {
    Error = 1,
    Warn = 2,
    Info = 3,
    Debug = 4,
}

impl LogLevel {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Error => "error",
            Self::Warn => "warn",
            Self::Info => "info",
            Self::Debug => "debug",
        }
    }

    pub fn tag(self) -> &'static str {
        match self {
            Self::Error => "ERROR",
            Self::Warn => "WARN",
            Self::Info => "INFO",
            Self::Debug => "DEBUG",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "error" => Some(Self::Error),
            "warn" | "warning" => Some(Self::Warn),
            "info" => Some(Self::Info),
            "debug" => Some(Self::Debug),
            _ => None,
        }
    }

    pub fn from_env() -> Option<Self> {
        let raw = std::env::var("AGENTSTERM_LOG_LEVEL").ok()?;
        Self::parse(&raw)
    }

    fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Error,
            2 => Self::Warn,
            4 => Self::Debug,
            _ => Self::Info,
        }
    }
}

static MAX_LEVEL: AtomicU8 = AtomicU8::new(LogLevel::Info as u8);

pub fn set_level(level: LogLevel) {
    MAX_LEVEL.store(level as u8, Ordering::Relaxed);
}

pub fn level() -> LogLevel {
    LogLevel::from_u8(MAX_LEVEL.load(Ordering::Relaxed))
}

pub fn enabled(lvl: LogLevel) -> bool {
    (lvl as u8) <= MAX_LEVEL.load(Ordering::Relaxed)
}

/// Validates an incoming correlation ID (`X-Request-Id`): 1..=64 ASCII bytes in `[A-Za-z0-9_.-]`.
pub fn is_valid_request_id(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_REQUEST_ID_LEN {
        return false;
    }
    bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
}

/// Generates a fresh opaque correlation ID (`req_<12hex>`).
pub fn generate_request_id() -> String {
    format!("req_{}", rand_hex(6))
}

/// Typed field value for structured logfmt output.
#[derive(Clone, Copy, Debug)]
pub enum LogValue<'a> {
    Str(&'a str),
    Int(i64),
    Uint(u64),
    Bool(bool),
}

impl<'a> From<&'a str> for LogValue<'a> {
    fn from(value: &'a str) -> Self {
        Self::Str(value)
    }
}

impl From<i64> for LogValue<'_> {
    fn from(value: i64) -> Self {
        Self::Int(value)
    }
}

impl From<u64> for LogValue<'_> {
    fn from(value: u64) -> Self {
        Self::Uint(value)
    }
}

impl From<u16> for LogValue<'_> {
    fn from(value: u16) -> Self {
        Self::Uint(u64::from(value))
    }
}

impl From<usize> for LogValue<'_> {
    fn from(value: usize) -> Self {
        Self::Uint(value as u64)
    }
}

impl From<bool> for LogValue<'_> {
    fn from(value: bool) -> Self {
        Self::Bool(value)
    }
}

pub fn utc_iso_now() -> String {
    Timestamp::now()
        .strftime("%Y-%m-%dT%H:%M:%S%.3fZ")
        .to_string()
}

fn is_bare_logfmt_token(s: &str) -> bool {
    !s.is_empty()
        && s.bytes().all(|b| {
            b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.' | b'/' | b':' | b'{' | b'}')
        })
}

fn append_sanitized_message(out: &mut String, msg: &str) {
    for ch in msg.chars() {
        match ch {
            '\n' | '\r' => out.push(' '),
            _ => out.push(ch),
        }
    }
}

fn append_logfmt_value(out: &mut String, value: LogValue<'_>) {
    match value {
        LogValue::Int(v) => {
            use std::fmt::Write as _;
            let _ = write!(out, "{v}");
        }
        LogValue::Uint(v) => {
            use std::fmt::Write as _;
            let _ = write!(out, "{v}");
        }
        LogValue::Bool(v) => out.push_str(if v { "true" } else { "false" }),
        LogValue::Str(s) => {
            if is_bare_logfmt_token(s) {
                out.push_str(s);
            } else if let Ok(quoted) = serde_json::to_string(s) {
                out.push_str(&quoted);
            } else {
                out.push_str("\"\"");
            }
        }
    }
}

/// Formats one structured log line: `<ISO-8601-UTC> [<LEVEL>] <message>[ key=value...]\n`.
pub fn format_log_line(
    ts: &str,
    lvl: LogLevel,
    msg: &str,
    fields: &[(&str, LogValue<'_>)],
) -> String {
    let mut out = String::with_capacity(ts.len() + msg.len() + fields.len() * 20 + 16);
    out.push_str(ts);
    out.push_str(" [");
    out.push_str(lvl.tag());
    out.push_str("] ");
    append_sanitized_message(&mut out, msg);
    for (key, value) in fields {
        if key.is_empty() || !is_bare_logfmt_token(key) {
            continue;
        }
        out.push(' ');
        out.push_str(key);
        out.push('=');
        append_logfmt_value(&mut out, *value);
    }
    out.push('\n');
    out
}

pub fn log_fields(lvl: LogLevel, msg: &str, fields: &[(&str, LogValue<'_>)]) {
    if !enabled(lvl) {
        return;
    }
    let line = format_log_line(&utc_iso_now(), lvl, msg, fields);
    match lvl {
        LogLevel::Info | LogLevel::Debug => {
            let _ = io::stdout().write_all(line.as_bytes());
            let _ = io::stdout().flush();
        }
        LogLevel::Warn | LogLevel::Error => {
            let _ = io::stderr().write_all(line.as_bytes());
            let _ = io::stderr().flush();
        }
    }
}

pub fn log_info(msg: &str) {
    log_fields(LogLevel::Info, msg, &[]);
}

pub fn log_warn(msg: &str) {
    log_fields(LogLevel::Warn, msg, &[]);
}

pub fn log_error(msg: &str) {
    log_fields(LogLevel::Error, msg, &[]);
}

pub fn log_debug_fields(msg: &str, fields: &[(&str, LogValue<'_>)]) {
    log_fields(LogLevel::Debug, msg, fields);
}

pub fn log_info_fields(msg: &str, fields: &[(&str, LogValue<'_>)]) {
    log_fields(LogLevel::Info, msg, fields);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_log_levels_case_insensitively() {
        assert_eq!(LogLevel::parse("ERROR"), Some(LogLevel::Error));
        assert_eq!(LogLevel::parse("warn"), Some(LogLevel::Warn));
        assert_eq!(LogLevel::parse("warning"), Some(LogLevel::Warn));
        assert_eq!(LogLevel::parse("info"), Some(LogLevel::Info));
        assert_eq!(LogLevel::parse(" DEBUG "), Some(LogLevel::Debug));
        assert_eq!(LogLevel::parse("trace"), None);
        assert_eq!(LogLevel::parse(""), None);
    }

    #[test]
    fn formats_structured_logfmt_and_escapes_newlines_and_spaces() {
        let line = format_log_line(
            "2026-12-13T00:00:00.000Z",
            LogLevel::Info,
            "HTTP request\nforged",
            &[
                ("req_id", LogValue::from("req_abc123")),
                ("tab_id", LogValue::from("tab_1")),
                ("route", LogValue::from("/api/tabs/{id}/messages")),
                ("latency_ms", LogValue::from(14_u64)),
                ("ok", LogValue::from(true)),
                ("note", LogValue::from("has space\nline2")),
            ],
        );
        assert_eq!(
            line,
            "2026-12-13T00:00:00.000Z [INFO] HTTP request forged req_id=req_abc123 tab_id=tab_1 route=/api/tabs/{id}/messages latency_ms=14 ok=true note=\"has space\\nline2\"\n"
        );
        assert_eq!(line.matches('\n').count(), 1);
    }

    #[test]
    fn validates_and_generates_request_ids() {
        let generated = generate_request_id();
        assert!(generated.starts_with("req_"));
        assert!(is_valid_request_id(&generated));
        assert!(is_valid_request_id("req_0123456789abcdef-._"));
        assert!(!is_valid_request_id(""));
        assert!(!is_valid_request_id("bad id with spaces"));
        assert!(!is_valid_request_id("bad\nid"));
        assert!(!is_valid_request_id(&"a".repeat(MAX_REQUEST_ID_LEN + 1)));
    }
}
