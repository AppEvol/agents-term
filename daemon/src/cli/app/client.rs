//! HTTP client for the phone CLI: resolves the daemon address and token, sends app commands, and
//! follows logs. Commands reach the phone through the daemon, never directly.

use serde_json::{json, Value};
use std::collections::HashSet;
use std::env;
use std::fs;
use std::io::{Read, Write};
use std::thread;
use std::time::Duration;

use crate::sys::config::config_path;
use crate::sys::http_client::http_request;
use crate::sys::util::percent_encode;

use super::args::{parse_port, MAX_CLI_DURATION_S};
use super::capture::expand_tilde;
use super::{
    EXIT_APP, EXIT_DAEMON, EXIT_NOT_READY, EXIT_USAGE, MAX_STDIN_TOKEN_BYTES, NOT_READY_CODES,
};

#[derive(Debug)]
pub(super) struct CliErr {
    pub(super) message: String,
    pub(super) exit_code: i32,
    pub(super) code: Option<String>,
}

impl CliErr {
    pub(super) fn new(message: impl Into<String>, exit_code: i32, code: Option<&str>) -> Self {
        Self {
            message: message.into(),
            exit_code,
            code: code.map(str::to_string),
        }
    }

    pub(super) fn bad_args(message: impl Into<String>) -> Self {
        Self::new(message, EXIT_USAGE, Some("bad_args"))
    }
}

pub(super) trait AppClient {
    fn status(&self) -> Result<Value, CliErr>;
    fn command(&self, cmd: &str, args: Value, timeout_s: f64) -> Result<Value, CliErr>;
}

pub(super) struct Client {
    pub(super) host: String,
    pub(super) port: u16,
    pub(super) token: String,
    http_timeout: Duration,
}

impl Client {
    fn base_url(&self) -> String {
        if self.host.contains(':') && !self.host.starts_with('[') {
            format!("http://[{}]:{}", self.host, self.port)
        } else {
            format!("http://{}:{}", self.host, self.port)
        }
    }

    pub(super) fn request(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
        timeout: Option<Duration>,
    ) -> Result<Value, CliErr> {
        let body_bytes = body.map(|v| v.to_string().into_bytes());
        let resp = http_request(
            method,
            &self.host,
            self.port,
            path,
            Some(&self.token),
            body_bytes.as_deref(),
            timeout.unwrap_or(self.http_timeout),
        )
        .map_err(|e| {
            CliErr::new(
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
                EXIT_DAEMON,
                Some("daemon_unreachable"),
            )
        })?;

        if resp.status >= 200 && resp.status < 300 {
            if resp.body.is_empty() {
                return Ok(json!({}));
            }
            return resp.json().map_err(|_| {
                CliErr::new(
                    "Daemon returned non-JSON response",
                    EXIT_DAEMON,
                    Some("daemon_error"),
                )
            });
        }

        let payload = resp.json().unwrap_or_else(|_| json!({}));
        let message = payload
            .get("error")
            .and_then(Value::as_str)
            .map(str::to_string)
            .unwrap_or_else(|| format!("HTTP {} from daemon", resp.status));
        let code = payload.get("code").and_then(Value::as_str);

        if resp.status == 401 {
            return Err(CliErr::new(
                format!("{message} (check the token in {})", config_path().display()),
                EXIT_DAEMON,
                Some("unauthorized"),
            ));
        }
        if let Some(c) = code {
            if NOT_READY_CODES.contains(&c) {
                return Err(CliErr::new(message, EXIT_NOT_READY, Some(c)));
            }
            return Err(CliErr::new(message, EXIT_APP, Some(c)));
        }
        if resp.status == 404 {
            return Err(CliErr::new(
                format!(
                    "{message}. The daemon is too old for app state reporting; update and restart it."
                ),
                EXIT_DAEMON,
                Some("daemon_unsupported"),
            ));
        }
        Err(CliErr::new(message, EXIT_DAEMON, Some("daemon_error")))
    }
}

impl Client {
    /// Downloads the stored HTML of an artifact registered on `tab_id`.
    pub(super) fn artifact_html(&self, tab_id: &str, artifact_id: &str) -> Result<String, CliErr> {
        let path = format!(
            "/api/tabs/{}/artifacts/{}/content",
            percent_encode(tab_id),
            percent_encode(artifact_id)
        );
        let resp = http_request(
            "GET",
            &self.host,
            self.port,
            &path,
            Some(&self.token),
            None,
            self.http_timeout,
        )
        .map_err(|e| {
            CliErr::new(
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
                EXIT_DAEMON,
                Some("daemon_unreachable"),
            )
        })?;
        if resp.status != 200 {
            return Err(artifact_http_error(resp.status, tab_id, artifact_id));
        }
        String::from_utf8(resp.body).map_err(|_| {
            CliErr::new(
                "Artifact content is not UTF-8",
                EXIT_DAEMON,
                Some("daemon_error"),
            )
        })
    }
}

impl AppClient for Client {
    fn status(&self) -> Result<Value, CliErr> {
        self.request("GET", "/api/app/status", None, None)
    }

    fn command(&self, cmd: &str, args: Value, timeout_s: f64) -> Result<Value, CliErr> {
        let clamped_s = if timeout_s.is_finite() {
            timeout_s.clamp(0.0, MAX_CLI_DURATION_S)
        } else {
            15.0
        };
        let body = json!({
            "command": cmd,
            "args": args,
            "timeoutMs": (clamped_s * 1000.0) as u64,
        });
        // Give HTTP slightly longer than the daemon-side timeout so the daemon's error wins.
        let http_timeout = Duration::from_secs_f64((clamped_s + 10.0).max(5.0));
        self.request("POST", "/api/app/command", Some(&body), Some(http_timeout))
    }
}

pub(super) fn artifact_http_error(status: u16, tab_id: &str, artifact_id: &str) -> CliErr {
    match status {
        401 => CliErr::new(
            format!(
                "Unauthorized fetching artifact {artifact_id} on tab {tab_id} (check the token in {})",
                config_path().display()
            ),
            EXIT_DAEMON,
            Some("unauthorized"),
        ),
        404 => CliErr::new(
            format!("Artifact {artifact_id} was not found on tab {tab_id} (HTTP 404)"),
            EXIT_USAGE,
            Some("bad_args"),
        ),
        _ => CliErr::new(
            format!("Failed to fetch artifact {artifact_id} on tab {tab_id} (HTTP {status})"),
            EXIT_DAEMON,
            Some("daemon_error"),
        ),
    }
}

pub(super) fn resolve_token_from(
    token_arg: Option<String>,
    agentsterm_token_env: Option<String>,
    agents_term_token_env: Option<String>,
    cfg_token: Option<String>,
) -> String {
    token_arg
        .or_else(|| agentsterm_token_env.filter(|s| !s.is_empty()))
        .or_else(|| agents_term_token_env.filter(|s| !s.is_empty()))
        .or(cfg_token)
        .unwrap_or_default()
}

pub(super) fn read_token_from_reader(reader: &mut impl Read) -> Result<String, CliErr> {
    let mut buf = Vec::new();
    reader
        .take((MAX_STDIN_TOKEN_BYTES + 1) as u64)
        .read_to_end(&mut buf)
        .map_err(|e| CliErr::bad_args(format!("Failed to read bearer token from stdin: {e}")))?;
    if buf.len() > MAX_STDIN_TOKEN_BYTES {
        return Err(CliErr::bad_args("Bearer token on stdin is too long"));
    }
    let raw = String::from_utf8(buf)
        .map_err(|_| CliErr::bad_args("Bearer token on stdin must be valid UTF-8"))?;
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(CliErr::bad_args("No bearer token provided on stdin"));
    }
    if trimmed.contains(['\r', '\n', '\0']) {
        return Err(CliErr::bad_args(
            "Bearer token on stdin must be a single line without control characters",
        ));
    }
    Ok(trimmed.to_string())
}

pub(super) fn load_connection(
    host_arg: Option<String>,
    port_arg: Option<u16>,
    token_arg: Option<String>,
    config_arg: Option<String>,
) -> Result<Client, CliErr> {
    let mut cfg_host: Option<String> = None;
    let mut cfg_port: Option<u16> = None;
    let mut cfg_token: Option<String> = None;

    let (path, explicit) = match config_arg {
        Some(p) => (expand_tilde(&p), true),
        None => (config_path(), false),
    };

    if explicit || path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| {
            CliErr::new(
                format!("Cannot read daemon config {}: {e}", path.display()),
                EXIT_USAGE,
                Some("bad_config"),
            )
        })?;
        let parsed: Value = serde_json::from_str(&raw).map_err(|e| {
            CliErr::new(
                format!("Cannot read daemon config {}: {e}", path.display()),
                EXIT_USAGE,
                Some("bad_config"),
            )
        })?;
        let obj = parsed.as_object().ok_or_else(|| {
            CliErr::new(
                format!(
                    "Cannot read daemon config {}: expected JSON object",
                    path.display()
                ),
                EXIT_USAGE,
                Some("bad_config"),
            )
        })?;
        cfg_host = obj
            .get("host")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        cfg_port = obj
            .get("port")
            .and_then(Value::as_u64)
            .and_then(|p| u16::try_from(p).ok());
        cfg_token = obj.get("token").and_then(Value::as_str).map(str::to_string);
    }

    let mut host = host_arg
        .filter(|s| !s.is_empty())
        .or_else(|| env::var("AGENTS_TERM_HOST").ok().filter(|s| !s.is_empty()))
        .or(cfg_host)
        .unwrap_or_else(|| "127.0.0.1".to_string());
    if host == "0.0.0.0" || host == "::" {
        host = "127.0.0.1".to_string();
    }

    let port = if let Some(p) = port_arg {
        p
    } else if let Ok(env_port) = env::var("AGENTS_TERM_PORT") {
        if env_port.is_empty() {
            cfg_port.unwrap_or(7501)
        } else {
            parse_port("AGENTS_TERM_PORT", &env_port)?
        }
    } else {
        cfg_port.unwrap_or(7501)
    };

    let token = resolve_token_from(
        token_arg,
        env::var("AGENTSTERM_TOKEN").ok(),
        env::var("AGENTS_TERM_TOKEN").ok(),
        cfg_token,
    );

    Ok(Client {
        host,
        port,
        token,
        http_timeout: Duration::from_secs(10),
    })
}

pub(super) fn follow_logs(
    client: &dyn AppClient,
    build_args: &dyn Fn(Option<i64>) -> Value,
    since: Option<i64>,
    timeout_s: f64,
    interval: f64,
    max_polls: Option<usize>,
    out: &mut dyn Write,
) -> Result<i32, CliErr> {
    let mut seen_ts = since;
    let mut seen_at_ts: HashSet<String> = HashSet::new();
    let mut first = true;
    let mut polls = 0usize;
    loop {
        if let Some(max) = max_polls {
            if polls >= max {
                return Ok(0);
            }
        }
        polls += 1;
        match client.command("logs", build_args(seen_ts), timeout_s) {
            Ok(resp) => {
                first = false;
                if let Some(events) = resp
                    .get("result")
                    .and_then(|r| r.get("events"))
                    .and_then(Value::as_array)
                {
                    for ev in events {
                        let ts = ev
                            .get("ts")
                            .and_then(|v| v.as_i64().or_else(|| v.as_f64().map(|f| f as i64)));
                        if let Some(ts) = ts {
                            let id = serde_json::to_string(ev).unwrap_or_default();
                            if let Some(st) = seen_ts {
                                if ts < st || (ts == st && seen_at_ts.contains(&id)) {
                                    continue;
                                }
                                if ts > st {
                                    seen_ts = Some(ts);
                                    seen_at_ts.clear();
                                }
                            } else {
                                seen_ts = Some(ts);
                            }
                            seen_at_ts.insert(id);
                        }
                        let _ = writeln!(out, "{}", serde_json::to_string(ev).unwrap_or_default());
                        let _ = out.flush();
                    }
                }
            }
            Err(err)
                if !first && matches!(err.exit_code, EXIT_NOT_READY | EXIT_DAEMON | EXIT_APP) =>
            {
                eprintln!("{}", json!({ "warning": err.message, "code": err.code }));
            }
            Err(err) => return Err(err),
        }
        if let Some(max) = max_polls {
            if polls >= max {
                return Ok(0);
            }
        }
        if interval > 0.0 {
            thread::sleep(Duration::from_secs_f64(interval));
        }
    }
}
