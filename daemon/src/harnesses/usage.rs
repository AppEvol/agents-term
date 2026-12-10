//! Shared helpers for agent usage checks; each harness fetches its own limits.

use jiff::Timestamp;
use serde_json::Value;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::Duration;
use thiserror::Error;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;

use crate::harnesses;
use crate::protocol::{AgentKind, AgentUsageItem, AgentUsageResponse};
use crate::sys::config::{home_dir, next_atomic_seq, resolve_system_binary};
use crate::sys::util::now_ms;

pub(crate) const HTTP_TIMEOUT_SECS: u64 = 12;

#[derive(Debug, Error)]
pub(crate) enum UsageHttpError {
    #[error("Neither curl nor wget is available on PATH")]
    NoHttpClient,
    #[error("Failed to create temporary wget config: {0}")]
    TempConfig(#[source] std::io::Error),
    #[error("Failed to launch {tool}: {source}")]
    Spawn {
        tool: &'static str,
        #[source]
        source: std::io::Error,
    },
    #[error("Usage request timed out")]
    Timeout,
    #[error("Failed waiting for {tool}: {source}")]
    Wait {
        tool: &'static str,
        #[source]
        source: std::io::Error,
    },
    #[error("Network request failed")]
    NetworkEmpty,
    #[error("Network request failed: {0}")]
    Network(String),
    #[error("Malformed HTTP status from {tool}: '{raw}'")]
    MalformedStatus { tool: &'static str, raw: String },
    #[error("Invalid HTTP request input: {0}")]
    InvalidInput(String),
}

pub(crate) fn round1(v: f64) -> f64 {
    (v * 10.0).round() / 10.0
}

pub(crate) fn clamp_percent(v: f64) -> f64 {
    round1(v.clamp(0.0, 100.0))
}

pub(crate) fn parse_rfc3339_ms(raw: &str) -> Option<i64> {
    raw.trim()
        .parse::<Timestamp>()
        .ok()
        .map(Timestamp::as_millisecond)
}

pub(crate) fn epoch_secs_to_iso(secs: i64) -> Option<String> {
    Timestamp::from_second(secs)
        .ok()
        .map(|ts| ts.strftime("%Y-%m-%dT%H:%M:%SZ").to_string())
}

pub(crate) fn format_window_label(seconds: i64) -> String {
    if seconds <= 0 {
        return "Usage limit".to_string();
    }
    if seconds % 86_400 == 0 {
        let days = seconds / 86_400;
        if days == 7 {
            "Weekly limit".to_string()
        } else if days == 1 {
            "Daily limit".to_string()
        } else {
            format!("{days}-day limit")
        }
    } else if seconds % 3_600 == 0 {
        let hours = seconds / 3_600;
        format!("{hours}-hour limit")
    } else if seconds % 60 == 0 {
        let mins = seconds / 60;
        format!("{mins}-minute limit")
    } else {
        format!("{seconds}s limit")
    }
}

pub(crate) fn strip_thinking_suffix(name: &str) -> String {
    let trimmed = name.trim();
    for suffix in [" (Low)", " (Medium)", " (High)", " (XHigh)", " (Max)"] {
        if let Some(base) = trimmed.strip_suffix(suffix) {
            return base.trim().to_string();
        }
    }
    trimmed.to_string()
}

pub(crate) fn escape_curl_config_value(val: &str) -> String {
    let mut out = String::with_capacity(val.len());
    for ch in val.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\t' => out.push_str("\\t"),
            '\r' | '\n' => out.push(' '),
            c if c.is_control() => {}
            c => out.push(c),
        }
    }
    out
}

pub(crate) fn validate_https_inputs(
    method: &str,
    url: &str,
    headers: &[(&str, String)],
) -> Result<(), UsageHttpError> {
    if method.is_empty()
        || !method
            .bytes()
            .all(|b| b.is_ascii_alphabetic() || matches!(b, b'-' | b'_'))
    {
        return Err(UsageHttpError::InvalidInput("invalid HTTP method".into()));
    }
    if url.is_empty() || url.bytes().any(|b| b <= 0x20 || b == 0x7f) {
        return Err(UsageHttpError::InvalidInput(
            "URL contains disallowed whitespace or control characters".into(),
        ));
    }
    for (k, v) in headers {
        if k.is_empty()
            || k.bytes()
                .any(|b| b <= 0x20 || b == 0x7f || b == b':' || b == b'\r' || b == b'\n')
        {
            return Err(UsageHttpError::InvalidInput(
                "header name contains disallowed characters".into(),
            ));
        }
        if v.bytes()
            .any(|b| b == b'\r' || b == b'\n' || b == 0 || (b < 0x20 && b != b'\t') || b == 0x7f)
        {
            return Err(UsageHttpError::InvalidInput(format!(
                "header '{k}' contains disallowed control characters"
            )));
        }
    }
    Ok(())
}

fn sanitize_header_line(key: &str, val: &str) -> String {
    let clean_key: String = key
        .chars()
        .filter(|&c| !c.is_control() && c != ':')
        .collect();
    let clean_val: String = val
        .chars()
        .filter_map(|c| match c {
            '\r' | '\n' => Some(' '),
            c if c.is_control() && c != '\t' => None,
            c => Some(c),
        })
        .collect();
    format!("{clean_key}: {clean_val}")
}

struct TempFileGuard(PathBuf);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

/// Parses the final `HTTP/x.y NNN` status code emitted by `wget -S` on stderr.
pub(crate) fn parse_http_status_from_stderr(stderr: &str) -> Option<u16> {
    let mut last_status = None;
    for line in stderr.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("HTTP/") {
            if let Some(code_str) = rest.split_whitespace().nth(1) {
                if let Ok(code) = code_str.parse::<u16>() {
                    if (100..600).contains(&code) {
                        last_status = Some(code);
                    }
                }
            }
        }
    }
    last_status
}

async fn is_gnu_wget(wget_bin: &str) -> bool {
    let mut cmd = Command::new(wget_bin);
    cmd.arg("--version")
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);
    let Ok(child) = cmd.spawn() else {
        return false;
    };
    let Ok(Ok(output)) =
        tokio::time::timeout(Duration::from_secs(3), child.wait_with_output()).await
    else {
        return false;
    };
    let combined = format!(
        "{}\n{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    combined.contains("GNU Wget")
}

/// Runs an HTTPS request via `curl` (preferred, passing headers over stdin `-K -` so credentials
/// never appear in argv), falling back to `wget` on `wget`-only Linux VMs.
pub(crate) async fn https_request(
    method: &str,
    url: &str,
    headers: &[(&str, String)],
    body: Option<&str>,
) -> Result<(u16, String), UsageHttpError> {
    validate_https_inputs(method, url, headers)?;
    if let Some(curl_bin) = resolve_system_binary("curl") {
        return run_curl(&curl_bin, method, url, headers, body).await;
    }
    if let Some(wget_bin) = resolve_system_binary("wget") {
        return run_wget(&wget_bin, method, url, headers, body).await;
    }
    Err(UsageHttpError::NoHttpClient)
}

async fn run_curl(
    curl_bin: &str,
    method: &str,
    url: &str,
    headers: &[(&str, String)],
    body: Option<&str>,
) -> Result<(u16, String), UsageHttpError> {
    validate_https_inputs(method, url, headers)?;
    let mut cmd = Command::new(curl_bin);
    cmd.args([
        "-sS",
        "--max-time",
        &HTTP_TIMEOUT_SECS.to_string(),
        "-X",
        method,
        "-w",
        "\n%{http_code}",
        "-K",
        "-",
    ])
    .stdin(std::process::Stdio::piped())
    .stdout(std::process::Stdio::piped())
    .stderr(std::process::Stdio::piped())
    .kill_on_drop(true);

    if let Some(payload) = body {
        cmd.args(["--data-binary", payload]);
    }
    cmd.args(["--", url]);

    let mut child = cmd.spawn().map_err(|source| UsageHttpError::Spawn {
        tool: "curl",
        source,
    })?;

    if let Some(mut stdin) = child.stdin.take() {
        let mut cfg = String::new();
        for (k, v) in headers {
            let escaped = escape_curl_config_value(&format!("{k}: {v}"));
            cfg.push_str(&format!("header = \"{escaped}\"\n"));
        }
        let _ = stdin.write_all(cfg.as_bytes()).await;
        let _ = stdin.shutdown().await;
    }

    let output = tokio::time::timeout(
        Duration::from_secs(HTTP_TIMEOUT_SECS + 3),
        child.wait_with_output(),
    )
    .await
    .map_err(|_| UsageHttpError::Timeout)?
    .map_err(|source| UsageHttpError::Wait {
        tool: "curl",
        source,
    })?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(if stderr.is_empty() {
            UsageHttpError::NetworkEmpty
        } else {
            UsageHttpError::Network(stderr)
        });
    }

    let stdout = String::from_utf8_lossy(&output.stdout);
    let (resp_body, code_str) = stdout.rsplit_once('\n').unwrap_or(("", stdout.trim()));
    let status: u16 = code_str
        .trim()
        .parse()
        .map_err(|_| UsageHttpError::MalformedStatus {
            tool: "curl",
            raw: code_str.trim().to_string(),
        })?;
    Ok((status, resp_body.to_string()))
}

async fn run_wget(
    wget_bin: &str,
    method: &str,
    url: &str,
    headers: &[(&str, String)],
    body: Option<&str>,
) -> Result<(u16, String), UsageHttpError> {
    validate_https_inputs(method, url, headers)?;
    let gnu = is_gnu_wget(wget_bin).await;
    let mut cmd = Command::new(wget_bin);
    let _cfg_guard: Option<TempFileGuard>;

    if gnu {
        // Keep OAuth headers off argv by storing them in a 0600 temp config file.
        let cfg_path = std::env::temp_dir().join(format!(
            "agentsterm-wget-{}-{}.rc",
            std::process::id(),
            next_atomic_seq()
        ));
        let mut cfg_contents = String::new();
        for (k, v) in headers {
            cfg_contents.push_str(&format!("header = {}\n", sanitize_header_line(k, v)));
        }
        let write_path = cfg_path.clone();
        tokio::task::spawn_blocking(move || -> std::io::Result<()> {
            let mut file = OpenOptions::new()
                .create_new(true)
                .write(true)
                .mode(0o600)
                .open(&write_path)?;
            file.write_all(cfg_contents.as_bytes())?;
            file.flush()?;
            Ok(())
        })
        .await
        .map_err(|e| UsageHttpError::TempConfig(std::io::Error::other(e)))?
        .map_err(UsageHttpError::TempConfig)?;

        _cfg_guard = Some(TempFileGuard(cfg_path.clone()));
        let mut cfg_arg = std::ffi::OsString::from("--config=");
        cfg_arg.push(&cfg_path);
        cmd.arg(cfg_arg).args([
            "-q",
            "-S",
            "--content-on-error",
            "--tries=1",
            "--timeout",
            &HTTP_TIMEOUT_SECS.to_string(),
            "--method",
            method,
            "-O",
            "-",
        ]);
        if let Some(payload) = body {
            cmd.args(["--body-data", payload]);
        }
        cmd.arg("--").arg(url);
    } else {
        // BusyBox/Alpine wget fallback: does not support `--config`, `--method`, or `--content-on-error`.
        _cfg_guard = None;
        cmd.args(["-S", "-T", &HTTP_TIMEOUT_SECS.to_string(), "-O", "-"]);
        for (k, v) in headers {
            cmd.args(["--header", &sanitize_header_line(k, v)]);
        }
        if let Some(payload) = body {
            cmd.args(["--post-data", payload]);
        } else if method.eq_ignore_ascii_case("POST") {
            cmd.args(["--post-data", ""]);
        }
        cmd.arg("--").arg(url);
    }

    cmd.stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .kill_on_drop(true);

    let child = cmd.spawn().map_err(|source| UsageHttpError::Spawn {
        tool: "wget",
        source,
    })?;

    let output = tokio::time::timeout(
        Duration::from_secs(HTTP_TIMEOUT_SECS + 3),
        child.wait_with_output(),
    )
    .await
    .map_err(|_| UsageHttpError::Timeout)?
    .map_err(|source| UsageHttpError::Wait {
        tool: "wget",
        source,
    })?;

    let stdout = String::from_utf8_lossy(&output.stdout).to_string();
    let stderr = String::from_utf8_lossy(&output.stderr);
    if let Some(status) = parse_http_status_from_stderr(&stderr) {
        return Ok((status, stdout));
    }

    if !output.status.success() {
        let trimmed = stderr.trim().to_string();
        return Err(if trimmed.is_empty() {
            UsageHttpError::NetworkEmpty
        } else {
            UsageHttpError::Network(trimmed)
        });
    }

    Err(UsageHttpError::MalformedStatus {
        tool: "wget",
        raw: stderr.trim().to_string(),
    })
}

pub(crate) fn read_json_file(path: &Path) -> Option<Value> {
    let raw = fs::read_to_string(path).ok()?;
    serde_json::from_str::<Value>(&raw).ok()
}

pub(crate) fn ok_response(
    agent: &str,
    plan: Option<String>,
    items: Vec<AgentUsageItem>,
) -> AgentUsageResponse {
    AgentUsageResponse {
        agent: AgentKind::from(agent),
        fetched_at: now_ms(),
        plan,
        items,
        error: None,
    }
}

pub(crate) fn error_response(agent: &str, message: &str) -> AgentUsageResponse {
    AgentUsageResponse {
        agent: AgentKind::from(agent),
        fetched_at: now_ms(),
        plan: None,
        items: Vec::new(),
        error: Some(message.to_string()),
    }
}

pub async fn get_agent_usage(agent: &str) -> AgentUsageResponse {
    let home: PathBuf = home_dir();
    match harnesses::get(agent) {
        Some(harness) => harness.usage(&home).await,
        None => error_response(agent, "Usage check is not supported for this agent"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn parses_rfc3339_and_formats_epoch_iso() {
        assert_eq!(
            epoch_secs_to_iso(1_700_000_000).as_deref(),
            Some("2023-11-14T22:13:20Z")
        );
        assert_eq!(
            parse_rfc3339_ms("2023-11-14T22:13:20Z"),
            Some(1_700_000_000_000)
        );
        assert_eq!(
            parse_rfc3339_ms(" 2023-11-15T00:13:20.456+02:00 "),
            Some(1_700_000_000_456)
        );
        assert_eq!(parse_rfc3339_ms("2023-11-14T22:13:20"), None);
        assert_eq!(parse_rfc3339_ms("not-a-timestamp"), None);
    }

    #[test]
    fn parses_final_http_status_from_wget_stderr() {
        let redirect =
            "  HTTP/1.1 302 Found\n  Location: https://example.com/v2\n  HTTP/1.1 200 OK\n";
        assert_eq!(parse_http_status_from_stderr(redirect), Some(200));

        let unauth = "  HTTP/2 401 Unauthorized\n";
        assert_eq!(parse_http_status_from_stderr(unauth), Some(401));

        assert_eq!(
            parse_http_status_from_stderr("wget: connection refused"),
            None
        );
    }

    #[tokio::test]
    async fn run_wget_supports_gnu_config_and_busybox_fallback() {
        let dir = crate::sys::util::TempDirGuard::new("agentsterm-wget-test");

        // Fake GNU wget script verifying `--config` file contains Authorization header.
        let gnu_script = dir.join("fake-gnu-wget");
        fs::write(
            &gnu_script,
            r#"#!/bin/sh
if [ "$1" = "--version" ]; then
  echo "GNU Wget 1.21.4 built on linux-gnu."
  exit 0
fi
cfg=""
for a in "$@"; do
  case "$a" in
    --config=*) cfg="${a#--config=}" ;;
  esac
done
if [ -z "$cfg" ] || ! grep -q "Authorization: Bearer secret-tok" "$cfg"; then
  echo "missing auth header in config" >&2
  exit 1
fi
echo "  HTTP/1.1 200 OK" >&2
printf '{"ok":true}'
"#,
        )
        .unwrap();
        fs::set_permissions(&gnu_script, fs::Permissions::from_mode(0o755)).unwrap();

        let headers = [("Authorization", "Bearer secret-tok".to_string())];
        let (status, body) = run_wget(
            gnu_script.to_str().unwrap(),
            "GET",
            "https://example.invalid/usage",
            &headers,
            None,
        )
        .await
        .unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, r#"{"ok":true}"#);

        // Fake BusyBox wget script exiting non-zero on 401 while printing HTTP status to stderr.
        let bb_script = dir.join("fake-bb-wget");
        fs::write(
            &bb_script,
            r#"#!/bin/sh
if [ "$1" = "--version" ]; then
  echo "BusyBox v1.36.1" >&2
  exit 1
fi
echo "  HTTP/1.1 401 Unauthorized" >&2
exit 1
"#,
        )
        .unwrap();
        fs::set_permissions(&bb_script, fs::Permissions::from_mode(0o755)).unwrap();

        let (status, _body) = run_wget(
            bb_script.to_str().unwrap(),
            "POST",
            "https://example.invalid/usage",
            &headers,
            Some("{}"),
        )
        .await
        .unwrap();
        assert_eq!(status, 401);

        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn run_curl_sends_post_body_and_headers_before_url_separator() {
        use tokio::io::AsyncReadExt;
        use tokio::net::TcpListener;

        let curl_bin = resolve_system_binary("curl").expect("curl must be installed");
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut req_buf = Vec::new();
            let mut tmp = [0u8; 1024];
            let header_end = loop {
                let n = socket.read(&mut tmp).await.unwrap();
                assert!(n > 0, "client closed before sending headers");
                req_buf.extend_from_slice(&tmp[..n]);
                if let Some(pos) = req_buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    break pos + 4;
                }
            };
            let header_text = String::from_utf8_lossy(&req_buf[..header_end]).to_string();
            let content_length: usize = header_text
                .lines()
                .find_map(|line| {
                    let (k, v) = line.split_once(':')?;
                    if k.eq_ignore_ascii_case("content-length") {
                        v.trim().parse().ok()
                    } else {
                        None
                    }
                })
                .unwrap_or(0);
            while req_buf.len() < header_end + content_length {
                let n = socket.read(&mut tmp).await.unwrap();
                assert!(n > 0, "client closed before sending full body");
                req_buf.extend_from_slice(&tmp[..n]);
            }
            let body_text =
                String::from_utf8_lossy(&req_buf[header_end..header_end + content_length])
                    .to_string();

            let resp =
                "HTTP/1.1 200 OK\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}";
            socket.write_all(resp.as_bytes()).await.unwrap();
            socket.shutdown().await.unwrap();
            (header_text, body_text)
        });

        let headers = [
            ("Authorization", "Bearer secret-tok".to_string()),
            ("Content-Type", "application/json".to_string()),
            ("User-Agent", "antigravity".to_string()),
        ];
        let url = format!("http://{addr}/v1internal:fetchAvailableModels");
        let (status, resp_body) = run_curl(&curl_bin, "POST", &url, &headers, Some("{}"))
            .await
            .unwrap();

        let (req_headers, req_body) = server.await.unwrap();
        assert_eq!(status, 200);
        assert_eq!(resp_body, r#"{"ok":true}"#);
        assert!(req_headers.starts_with("POST /v1internal:fetchAvailableModels HTTP/"));
        assert!(req_headers.contains("Authorization: Bearer secret-tok"));
        assert_eq!(req_body, "{}");
    }

    #[test]
    fn escape_curl_config_value_neutralizes_control_chars_and_directives() {
        let malicious = "Bearer tok\"\nurl = \"https://evil.invalid\"\r\n\t\\end\0\x1b";
        let escaped = escape_curl_config_value(malicious);
        assert!(!escaped.contains('\n'));
        assert!(!escaped.contains('\r'));
        assert!(!escaped.contains('\t'));
        assert!(!escaped.contains('\0'));
        assert!(!escaped.chars().any(char::is_control));
        assert!(escaped.contains("\\\""));
        assert!(escaped.contains("\\\\"));
        assert!(escaped.contains("\\t"));
    }

    #[tokio::test]
    async fn https_request_rejects_crlf_and_nul_in_headers_method_and_url() {
        let bad_headers = [(
            "Authorization",
            "Bearer tok\noutput = /tmp/pwned".to_string(),
        )];
        let err = https_request("GET", "https://example.invalid/usage", &bad_headers, None)
            .await
            .unwrap_err();
        assert!(matches!(err, UsageHttpError::InvalidInput(_)));

        let bad_cr = [("Authorization", "Bearer tok\rEvil: 1".to_string())];
        assert!(matches!(
            https_request("GET", "https://example.invalid/usage", &bad_cr, None).await,
            Err(UsageHttpError::InvalidInput(_))
        ));

        let bad_nul = [("Authorization", "Bearer tok\0extra".to_string())];
        assert!(matches!(
            https_request("GET", "https://example.invalid/usage", &bad_nul, None).await,
            Err(UsageHttpError::InvalidInput(_))
        ));

        let bad_key = [("Auth:Injected", "ok".to_string())];
        assert!(matches!(
            https_request("GET", "https://example.invalid/usage", &bad_key, None).await,
            Err(UsageHttpError::InvalidInput(_))
        ));

        let ok_headers = [("Authorization", "Bearer clean".to_string())];
        assert!(matches!(
            https_request(
                "GET",
                "https://example.invalid/usage\nEvil",
                &ok_headers,
                None
            )
            .await,
            Err(UsageHttpError::InvalidInput(_))
        ));
    }
}
