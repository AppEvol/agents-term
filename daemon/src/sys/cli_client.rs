//! Shared read-only daemon connection loader and JSON HTTP helpers for CLI subcommands
//! (`artifact` and `reminder`), preserving the single-writer invariant on `$AGENTSTERM_HOME`.

use serde_json::{json, Value};
use std::env;
use std::fs;
use std::io::{self, BufReader, Write};
use std::path::PathBuf;
use std::time::Duration;

use crate::sys::config::{config_path, format_host_port, home_dir};
use crate::sys::http_client::{
    connect_tcp, http_request, parse_http_response, validate_request_parts, MAX_RESPONSE_BODY_BYTES,
};

const HTTP_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Debug)]
pub(crate) enum CliConnError {
    Usage(String),
    Daemon {
        message: String,
        code: Option<String>,
    },
}

impl CliConnError {
    fn usage(msg: impl Into<String>) -> Self {
        Self::Usage(msg.into())
    }

    fn daemon(msg: impl Into<String>, code: Option<String>) -> Self {
        Self::Daemon {
            message: msg.into(),
            code,
        }
    }
}

pub(crate) struct CliConn {
    pub(crate) host: String,
    pub(crate) port: u16,
    pub(crate) token: String,
}

impl CliConn {
    pub(crate) fn base_url(&self) -> String {
        format!("http://{}", format_host_port(&self.host, self.port))
    }

    pub(crate) fn request(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<Value, CliConnError> {
        let body_bytes = body.map(|v| v.to_string().into_bytes());
        let resp = http_request(
            method,
            &self.host,
            self.port,
            path,
            Some(&self.token),
            body_bytes.as_deref(),
            HTTP_TIMEOUT,
        )
        .map_err(|e| {
            CliConnError::daemon(
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
                None,
            )
        })?;
        parse_json_response(resp.status, &resp.body)
    }

    pub(crate) fn post_raw_bytes(
        &self,
        path: &str,
        bytes: &[u8],
        extra_headers: &[(&str, &str)],
    ) -> Result<Value, CliConnError> {
        validate_request_parts("POST", &self.host, path, Some(&self.token))
            .map_err(|e| CliConnError::usage(format!("Invalid request: {e}")))?;

        let host_port = format_host_port(&self.host, self.port);
        let mut head = format!(
            "POST {path} HTTP/1.1\r\nHost: {host_port}\r\nAccept: application/json\r\nConnection: close\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\n",
            bytes.len()
        );
        if !self.token.is_empty() {
            head.push_str(&format!("Authorization: Bearer {}\r\n", self.token));
        }
        for (name, val) in extra_headers {
            if !val.bytes().any(|b| b < 0x20 || b == 0x7f) {
                head.push_str(&format!("{name}: {val}\r\n"));
            }
        }
        head.push_str("\r\n");

        let mut stream = connect_tcp(&host_port, HTTP_TIMEOUT).map_err(|e| {
            CliConnError::daemon(
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
                None,
            )
        })?;
        stream
            .write_all(head.as_bytes())
            .and_then(|()| stream.write_all(bytes))
            .and_then(|()| stream.flush())
            .map_err(|e| CliConnError::daemon(format!("Failed sending upload: {e}"), None))?;

        let mut reader = BufReader::new(stream);
        let resp = parse_http_response(&mut reader, MAX_RESPONSE_BODY_BYTES).map_err(|e| {
            CliConnError::daemon(format!("Failed reading daemon response: {e}"), None)
        })?;
        parse_json_response(resp.status, &resp.body)
    }
}

fn parse_json_response(status: u16, body: &[u8]) -> Result<Value, CliConnError> {
    if (200..300).contains(&status) {
        if body.is_empty() {
            return Ok(json!({}));
        }
        return serde_json::from_slice(body)
            .map_err(|_| CliConnError::daemon("Daemon returned non-JSON response", None));
    }
    let payload: Value = serde_json::from_slice(body).unwrap_or_else(|_| json!({}));
    let message = payload
        .get("error")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| format!("HTTP {status} from daemon"));
    let code = payload
        .get("code")
        .and_then(Value::as_str)
        .map(str::to_string);
    Err(CliConnError::daemon(message, code))
}

pub(crate) fn expand_tilde(raw: &str) -> PathBuf {
    if raw == "~" {
        return home_dir();
    }
    if let Some(rest) = raw.strip_prefix("~/") {
        return home_dir().join(rest);
    }
    PathBuf::from(raw)
}

pub(crate) fn parse_cli_port(label: &str, raw: &str) -> Result<u16, String> {
    match raw.trim().parse::<u16>() {
        Ok(p) if p >= 1 => Ok(p),
        _ => Err(format!("Invalid {label}: {raw}")),
    }
}

/// Read-only daemon connection loader (never writes to `$AGENTSTERM_HOME`).
pub(crate) fn load_cli_connection(
    host_arg: Option<String>,
    port_arg: Option<u16>,
    token_arg: Option<String>,
    config_arg: Option<String>,
) -> Result<CliConn, CliConnError> {
    let mut cfg_host: Option<String> = None;
    let mut cfg_port: Option<u16> = None;
    let mut cfg_token: Option<String> = None;

    let (path, explicit) = match config_arg {
        Some(p) => (expand_tilde(&p), true),
        None => (config_path(), false),
    };

    if explicit || path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| {
            CliConnError::usage(format!("Cannot read daemon config {}: {e}", path.display()))
        })?;
        let parsed: Value = serde_json::from_str(&raw).map_err(|e| {
            CliConnError::usage(format!("Cannot read daemon config {}: {e}", path.display()))
        })?;
        let obj = parsed.as_object().ok_or_else(|| {
            CliConnError::usage(format!(
                "Cannot read daemon config {}: expected JSON object",
                path.display()
            ))
        })?;
        cfg_host = obj
            .get("host")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        cfg_port = obj
            .get("port")
            .and_then(Value::as_u64)
            .and_then(|p| u16::try_from(p).ok())
            .filter(|&p| p >= 1);
        cfg_token = obj.get("token").and_then(Value::as_str).map(str::to_string);
    }

    let mut host = host_arg
        .filter(|s| !s.is_empty())
        .or_else(|| env::var("AGENTS_TERM_HOST").ok().filter(|s| !s.is_empty()))
        .or_else(|| env::var("AGENTSTERM_HOST").ok().filter(|s| !s.is_empty()))
        .or(cfg_host)
        .unwrap_or_else(|| "127.0.0.1".to_string());
    if host == "0.0.0.0" || host == "::" || host == "[::]" {
        host = "127.0.0.1".to_string();
    }

    let port = if let Some(p) = port_arg {
        if p == 0 {
            return Err(CliConnError::usage("Invalid --port: 0"));
        }
        p
    } else if let Ok(raw) =
        env::var("AGENTS_TERM_PORT").or_else(|_| env::var("AGENT_TERMINAL_PORT"))
    {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            cfg_port.unwrap_or(7501)
        } else {
            parse_cli_port("daemon port env value", trimmed).map_err(CliConnError::usage)?
        }
    } else {
        cfg_port.unwrap_or(7501)
    };

    let token = match token_arg {
        Some(t) => t,
        None => env::var("AGENTS_TERM_TOKEN").unwrap_or_else(|_| cfg_token.unwrap_or_default()),
    };

    Ok(CliConn { host, port, token })
}

pub(crate) fn emit_json(val: &Value, pretty: bool) {
    let mut stdout = io::stdout().lock();
    let s = if pretty {
        serde_json::to_string_pretty(val).unwrap_or_default()
    } else {
        serde_json::to_string(val).unwrap_or_default()
    };
    let _ = writeln!(stdout, "{s}");
    let _ = stdout.flush();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sys::util::TempDirGuard;

    #[test]
    fn parse_cli_port_rejects_zero_and_invalid_values() {
        assert_eq!(parse_cli_port("--port", "7501"), Ok(7501));
        assert_eq!(parse_cli_port("--port", " 8080 "), Ok(8080));
        assert!(parse_cli_port("--port", "0").is_err());
        assert!(parse_cli_port("--port", "65536").is_err());
        assert!(parse_cli_port("--port", "abc").is_err());
    }

    #[test]
    fn load_cli_connection_rejects_zero_port_and_formats_ipv6_base_url() {
        let _env = crate::sys::failpoint::env_lock();
        let dir = TempDirGuard::new("agentsterm-cli-conn");
        let cfg_path = dir.join("config.json");
        fs::write(&cfg_path, r#"{"host":"::1","port":0,"token":"tok"}"#).unwrap();

        let err = load_cli_connection(
            None,
            Some(0),
            None,
            Some(cfg_path.to_string_lossy().into_owned()),
        );
        assert!(matches!(err, Err(CliConnError::Usage(_))));

        let conn = load_cli_connection(
            None,
            None,
            None,
            Some(cfg_path.to_string_lossy().into_owned()),
        )
        .unwrap();
        assert_eq!(conn.port, 7501);
        assert_eq!(conn.base_url(), "http://[::1]:7501");
    }
}
