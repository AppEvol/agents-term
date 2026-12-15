//! `agentsterm-daemon reminder` CLI subcommand.
//!
//! Communicates exclusively with the running daemon over HTTP using read-only
//! config loading (preserving the single-writer invariant on `$AGENTSTERM_HOME`).

use serde_json::{json, Value};
use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::io::{self, BufReader, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::time::Duration;

use crate::sys::config::{config_path, home_dir};
use crate::sys::http_client::{
    http_request, parse_http_response, validate_request_parts, MAX_RESPONSE_BODY_BYTES,
};
use crate::sys::util::percent_encode;

const EXIT_USAGE: i32 = 1;
const EXIT_DAEMON: i32 = 2;
const HTTP_TIMEOUT: Duration = Duration::from_secs(15);

struct CliConn {
    host: String,
    port: u16,
    token: String,
}

#[derive(Debug)]
struct CliError {
    exit_code: i32,
    message: String,
    code: Option<String>,
}

impl CliError {
    fn usage(msg: impl Into<String>) -> Self {
        Self {
            exit_code: EXIT_USAGE,
            message: msg.into(),
            code: None,
        }
    }

    fn daemon(msg: impl Into<String>, code: Option<String>) -> Self {
        Self {
            exit_code: EXIT_DAEMON,
            message: msg.into(),
            code,
        }
    }
}

impl CliConn {
    fn base_url(&self) -> String {
        if self.host.contains(':') && !self.host.starts_with('[') {
            format!("http://[{}]:{}", self.host, self.port)
        } else {
            format!("http://{}:{}", self.host, self.port)
        }
    }

    fn request(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value, CliError> {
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
            CliError::daemon(
                format!("Cannot reach daemon at {}: {e}", self.base_url()),
                None,
            )
        })?;
        parse_json_response(resp.status, &resp.body)
    }

    fn post_raw_bytes(
        &self,
        path: &str,
        bytes: &[u8],
        extra_headers: &[(&str, &str)],
    ) -> Result<Value, CliError> {
        validate_request_parts("POST", &self.host, path, Some(&self.token))
            .map_err(|e| CliError::usage(format!("Invalid request: {e}")))?;

        let host_port = if self.host.contains(':') && !self.host.starts_with('[') {
            format!("[{}]:{}", self.host, self.port)
        } else {
            format!("{}:{}", self.host, self.port)
        };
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

        let addrs: Vec<_> = host_port
            .to_socket_addrs()
            .map_err(|e| CliError::daemon(format!("Cannot resolve {host_port}: {e}"), None))?
            .collect();
        let mut stream = None;
        let mut last_err = None;
        for addr in addrs {
            match TcpStream::connect_timeout(&addr, HTTP_TIMEOUT) {
                Ok(s) => {
                    stream = Some(s);
                    break;
                }
                Err(e) => last_err = Some(e),
            }
        }
        let mut stream = stream.ok_or_else(|| {
            let detail = last_err
                .map(|e| e.to_string())
                .unwrap_or_else(|| "no addresses".to_string());
            CliError::daemon(
                format!("Cannot reach daemon at {}: {detail}", self.base_url()),
                None,
            )
        })?;
        let _ = stream.set_read_timeout(Some(HTTP_TIMEOUT));
        let _ = stream.set_write_timeout(Some(HTTP_TIMEOUT));
        stream
            .write_all(head.as_bytes())
            .and_then(|()| stream.write_all(bytes))
            .and_then(|()| stream.flush())
            .map_err(|e| CliError::daemon(format!("Failed sending upload: {e}"), None))?;

        let mut reader = BufReader::new(stream);
        let resp = parse_http_response(&mut reader, MAX_RESPONSE_BODY_BYTES)
            .map_err(|e| CliError::daemon(format!("Failed reading daemon response: {e}"), None))?;
        parse_json_response(resp.status, &resp.body)
    }
}

fn parse_json_response(status: u16, body: &[u8]) -> Result<Value, CliError> {
    if (200..300).contains(&status) {
        if body.is_empty() {
            return Ok(json!({}));
        }
        return serde_json::from_slice(body)
            .map_err(|_| CliError::daemon("Daemon returned non-JSON response", None));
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
    Err(CliError::daemon(message, code))
}

fn expand_tilde(raw: &str) -> PathBuf {
    if raw == "~" {
        return home_dir();
    }
    if let Some(rest) = raw.strip_prefix("~/") {
        return home_dir().join(rest);
    }
    PathBuf::from(raw)
}

/// Read-only daemon connection loader (never writes to `$AGENTSTERM_HOME`).
fn load_cli_connection(
    host_arg: Option<String>,
    port_arg: Option<u16>,
    token_arg: Option<String>,
    config_arg: Option<String>,
) -> Result<CliConn, CliError> {
    let mut cfg_host: Option<String> = None;
    let mut cfg_port: Option<u16> = None;
    let mut cfg_token: Option<String> = None;

    let (path, explicit) = match config_arg {
        Some(p) => (expand_tilde(&p), true),
        None => (config_path(), false),
    };

    if explicit || path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| {
            CliError::usage(format!("Cannot read daemon config {}: {e}", path.display()))
        })?;
        let parsed: Value = serde_json::from_str(&raw).map_err(|e| {
            CliError::usage(format!("Cannot read daemon config {}: {e}", path.display()))
        })?;
        let obj = parsed.as_object().ok_or_else(|| {
            CliError::usage(format!(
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
            .and_then(|p| u16::try_from(p).ok());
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
        p
    } else if let Ok(raw) =
        env::var("AGENTS_TERM_PORT").or_else(|_| env::var("AGENT_TERMINAL_PORT"))
    {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            cfg_port.unwrap_or(7501)
        } else {
            trimmed
                .parse::<u16>()
                .map_err(|_| CliError::usage(format!("Invalid daemon port env value: {trimmed}")))?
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

#[derive(Default)]
struct ParsedArgs {
    host: Option<String>,
    port: Option<u16>,
    token: Option<String>,
    config: Option<String>,
    tab_id: Option<String>,
    message_id: Option<String>,
    json_out: bool,
    pretty: bool,
    help: bool,
    status: Option<String>,
    tag_filters: Vec<String>,
    query: Option<String>,
    scheduled_only: bool,
    notes_only: bool,
    days: Option<u32>,
    from_ms: Option<i64>,
    to_ms: Option<i64>,
    title: Option<String>,
    body: Option<String>,
    body_file: Option<String>,
    pinned: Option<bool>,
    location: Option<String>,
    clear_location: bool,
    duration_minutes: Option<u32>,
    clear_duration: bool,
    metadata: BTreeMap<String, String>,
    schedule_json: Option<String>,
    schedule_file: Option<String>,
    clear_schedule: bool,
    alert_type: Option<String>,
    alert_json: Option<String>,
    snooze_minutes: Option<u32>,
    snoozed_until_ms: Option<i64>,
    auto_silence_minutes: Option<u32>,
    lead_minutes: Option<Vec<u32>>,
    vibrate: Option<bool>,
    check_conflicts: Option<bool>,
    strict_conflicts: Option<bool>,
    buffer_minutes: Option<u32>,
    ignore_note_id: Option<String>,
    file_path: Option<String>,
    html_file: Option<String>,
    artifact_id: Option<String>,
    positionals: Vec<String>,
}

fn next_val(args: &[String], i: &mut usize, flag: &str) -> Result<String, CliError> {
    if *i + 1 >= args.len() {
        return Err(CliError::usage(format!("{flag} requires a value")));
    }
    *i += 1;
    Ok(args[*i].clone())
}

fn parse_u32_flag(flag: &str, raw: &str) -> Result<u32, CliError> {
    raw.trim()
        .parse::<u32>()
        .map_err(|_| CliError::usage(format!("Invalid {flag} value '{raw}'")))
}

fn parse_i64_flag(flag: &str, raw: &str) -> Result<i64, CliError> {
    raw.trim()
        .parse::<i64>()
        .map_err(|_| CliError::usage(format!("Invalid {flag} value '{raw}'")))
}

fn parse_u32_csv(flag: &str, raw: &str) -> Result<Vec<u32>, CliError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(Vec::new());
    }
    trimmed
        .split(',')
        .map(|s| parse_u32_flag(flag, s))
        .collect()
}

fn split_flag(arg: &str) -> (&str, Option<&str>) {
    match arg.split_once('=') {
        Some((k, v)) => (k, Some(v)),
        None => (arg, None),
    }
}

fn flag_val(
    args: &[String],
    i: &mut usize,
    flag: &str,
    inline: Option<&str>,
) -> Result<String, CliError> {
    match inline {
        Some(v) => Ok(v.to_string()),
        None => next_val(args, i, flag),
    }
}

fn parse_flag(
    out: &mut ParsedArgs,
    args: &[String],
    i: &mut usize,
    flag: &str,
    inline: Option<&str>,
) -> Result<(), CliError> {
    match flag {
        "-h" | "--help" => out.help = true,
        "--json" => out.json_out = true,
        "--pretty" => {
            out.json_out = true;
            out.pretty = true;
        }
        "--scheduled-only" => out.scheduled_only = true,
        "--notes-only" => out.notes_only = true,
        "--pinned" => out.pinned = Some(true),
        "--unpinned" => out.pinned = Some(false),
        "--clear-location" => out.clear_location = true,
        "--clear-duration" => out.clear_duration = true,
        "--clear-schedule" => out.clear_schedule = true,
        "--no-vibrate" => out.vibrate = Some(false),
        "--vibrate" => out.vibrate = Some(true),
        "--strict-conflicts" => out.strict_conflicts = Some(true),
        "--no-check-conflicts" => out.check_conflicts = Some(false),
        "--host" => out.host = Some(flag_val(args, i, flag, inline)?),
        "--port" => {
            let v = flag_val(args, i, flag, inline)?;
            out.port = Some(
                v.parse::<u16>()
                    .map_err(|_| CliError::usage(format!("Invalid --port: {v}")))?,
            );
        }
        "--token" => out.token = Some(flag_val(args, i, flag, inline)?),
        "--config" => out.config = Some(flag_val(args, i, flag, inline)?),
        "--tab" => out.tab_id = Some(flag_val(args, i, flag, inline)?),
        "--message" => out.message_id = Some(flag_val(args, i, flag, inline)?),
        "--status" => out.status = Some(flag_val(args, i, flag, inline)?),
        "--tag" => out.tag_filters.push(flag_val(args, i, flag, inline)?),
        "--tags" => {
            let raw = flag_val(args, i, flag, inline)?;
            for t in raw.split(',').map(str::trim).filter(|s| !s.is_empty()) {
                out.tag_filters.push(t.to_string());
            }
        }
        "--q" | "--query" => out.query = Some(flag_val(args, i, flag, inline)?),
        "--days" => out.days = Some(parse_u32_flag(flag, &flag_val(args, i, flag, inline)?)?),
        "--from" => out.from_ms = Some(parse_i64_flag(flag, &flag_val(args, i, flag, inline)?)?),
        "--to" => out.to_ms = Some(parse_i64_flag(flag, &flag_val(args, i, flag, inline)?)?),
        "--title" => out.title = Some(flag_val(args, i, flag, inline)?),
        "--body" => out.body = Some(flag_val(args, i, flag, inline)?),
        "--body-file" => out.body_file = Some(flag_val(args, i, flag, inline)?),
        "--location" => out.location = Some(flag_val(args, i, flag, inline)?),
        "--duration" | "--duration-minutes" => {
            out.duration_minutes = Some(parse_u32_flag(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--meta" => {
            let raw = flag_val(args, i, flag, inline)?;
            let Some((k, v)) = raw.split_once('=') else {
                return Err(CliError::usage("--meta expects key=value"));
            };
            out.metadata.insert(k.trim().to_string(), v.to_string());
        }
        "--schedule" => out.schedule_json = Some(flag_val(args, i, flag, inline)?),
        "--schedule-file" => out.schedule_file = Some(flag_val(args, i, flag, inline)?),
        "--alert" | "--alert-type" => out.alert_type = Some(flag_val(args, i, flag, inline)?),
        "--alert-json" => out.alert_json = Some(flag_val(args, i, flag, inline)?),
        "--minutes" | "--snooze-minutes" => {
            out.snooze_minutes = Some(parse_u32_flag(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--until" | "--snoozed-until" => {
            out.snoozed_until_ms = Some(parse_i64_flag(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--auto-silence-minutes" => {
            out.auto_silence_minutes =
                Some(parse_u32_flag(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--lead-minutes" => {
            out.lead_minutes = Some(parse_u32_csv(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--buffer" | "--buffer-minutes" => {
            out.buffer_minutes = Some(parse_u32_flag(flag, &flag_val(args, i, flag, inline)?)?);
        }
        "--ignore" | "--ignore-note-id" => {
            out.ignore_note_id = Some(flag_val(args, i, flag, inline)?);
        }
        "--file" | "-f" => out.file_path = Some(flag_val(args, i, flag, inline)?),
        "--html-file" => out.html_file = Some(flag_val(args, i, flag, inline)?),
        "--artifact" => out.artifact_id = Some(flag_val(args, i, flag, inline)?),
        other => return Err(CliError::usage(format!("Unknown option: {other}"))),
    }
    Ok(())
}

fn parse_args(args: &[String]) -> Result<ParsedArgs, CliError> {
    let mut out = ParsedArgs::default();
    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg.starts_with('-') && arg != "-" {
            let (flag, inline) = split_flag(arg);
            parse_flag(&mut out, args, &mut i, flag, inline)?;
        } else {
            out.positionals.push(arg.to_string());
        }
        i += 1;
    }
    Ok(out)
}

fn resolve_actor_tab(parsed: &ParsedArgs) -> Option<String> {
    parsed
        .tab_id
        .clone()
        .or_else(|| env::var("AGENTSTERM_TAB_ID").ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn resolve_message_id(parsed: &ParsedArgs) -> Option<String> {
    parsed
        .message_id
        .clone()
        .or_else(|| env::var("AGENTSTERM_MESSAGE_ID").ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn load_schedule_value(parsed: &ParsedArgs) -> Result<Option<Value>, CliError> {
    match (&parsed.schedule_json, &parsed.schedule_file) {
        (Some(_), Some(_)) => Err(CliError::usage(
            "Specify either --schedule or --schedule-file, not both",
        )),
        (Some(raw), None) => serde_json::from_str(raw)
            .map(Some)
            .map_err(|e| CliError::usage(format!("Invalid --schedule JSON: {e}"))),
        (None, Some(path)) => {
            let raw = fs::read_to_string(expand_tilde(path))
                .map_err(|e| CliError::usage(format!("Failed to read {path}: {e}")))?;
            serde_json::from_str(&raw)
                .map(Some)
                .map_err(|e| CliError::usage(format!("Invalid JSON in {path}: {e}")))
        }
        (None, None) => Ok(None),
    }
}

fn load_body_text(parsed: &ParsedArgs) -> Result<Option<String>, CliError> {
    match (&parsed.body, &parsed.body_file) {
        (Some(_), Some(_)) => Err(CliError::usage(
            "Specify either --body or --body-file, not both",
        )),
        (Some(b), None) => Ok(Some(b.clone())),
        (None, Some(path)) => fs::read_to_string(expand_tilde(path))
            .map(Some)
            .map_err(|e| CliError::usage(format!("Failed to read {path}: {e}"))),
        (None, None) => Ok(None),
    }
}

fn build_alert_value(parsed: &ParsedArgs) -> Result<Option<Value>, CliError> {
    if let Some(ref raw) = parsed.alert_json {
        let v: Value = serde_json::from_str(raw)
            .map_err(|e| CliError::usage(format!("Invalid --alert-json: {e}")))?;
        return Ok(Some(v));
    }
    let has_any = parsed.alert_type.is_some()
        || parsed.snooze_minutes.is_some()
        || parsed.auto_silence_minutes.is_some()
        || parsed.lead_minutes.is_some()
        || parsed.vibrate.is_some();
    if !has_any {
        return Ok(None);
    }
    let mut obj = serde_json::Map::new();
    if let Some(ref kind) = parsed.alert_type {
        obj.insert("alertType".into(), json!(kind));
    }
    if let Some(m) = parsed.snooze_minutes {
        obj.insert("snoozeMinutes".into(), json!(m));
    }
    if let Some(m) = parsed.auto_silence_minutes {
        obj.insert("autoSilenceMinutes".into(), json!(m));
    }
    if let Some(v) = parsed.vibrate {
        obj.insert("vibrate".into(), json!(v));
    }
    if let Some(ref leads) = parsed.lead_minutes {
        obj.insert("leadMinutes".into(), json!(leads));
    }
    Ok(Some(Value::Object(obj)))
}

fn emit_json(val: &Value, pretty: bool) {
    let mut stdout = io::stdout().lock();
    let s = if pretty {
        serde_json::to_string_pretty(val).unwrap_or_default()
    } else {
        serde_json::to_string(val).unwrap_or_default()
    };
    let _ = writeln!(stdout, "{s}");
    let _ = stdout.flush();
}

fn emit_err(err: &CliError, json_mode: bool) {
    let mut stderr = io::stderr().lock();
    if json_mode {
        let mut obj = serde_json::Map::new();
        obj.insert("ok".into(), json!(false));
        obj.insert("error".into(), json!(err.message));
        if let Some(ref code) = err.code {
            obj.insert("code".into(), json!(code));
        }
        let _ = writeln!(stderr, "{}", Value::Object(obj));
    } else if let Some(ref code) = err.code {
        let _ = writeln!(stderr, "ERROR [{code}]: {}", err.message);
    } else {
        let _ = writeln!(stderr, "ERROR: {}", err.message);
    }
    let _ = stderr.flush();
}

fn print_note_summary(note: &Value) {
    let id = note["id"].as_str().unwrap_or("?");
    let title = note["title"].as_str().unwrap_or("");
    let status = note["status"].as_str().unwrap_or("active");
    let sched = note["scheduleSummary"].as_str().unwrap_or("-");
    let lock = note["lockedByTabId"]
        .as_str()
        .map(|t| format!(" [locked:{t}]"))
        .unwrap_or_default();
    println!("{id}  [{status}]  {title}  ({sched}){lock}");
}

fn print_note_detail(note: &Value, conflicts: Option<&[Value]>) {
    println!("ID:       {}", note["id"].as_str().unwrap_or("?"));
    println!("Title:    {}", note["title"].as_str().unwrap_or(""));
    println!("Status:   {}", note["status"].as_str().unwrap_or("active"));
    if let Some(loc) = note["location"].as_str() {
        println!("Location: {loc}");
    }
    if let Some(sum) = note["scheduleSummary"].as_str() {
        println!("Schedule: {sum}");
    }
    if let Some(next) = note["nextTriggerAtMs"].as_i64() {
        println!("NextMs:   {next}");
    }
    if let Some(tab) = note["lockedByTabId"].as_str() {
        println!("LockedBy: {tab}");
    }
    if let Some(tags) = note["tags"].as_array().filter(|a| !a.is_empty()) {
        let joined: Vec<&str> = tags.iter().filter_map(Value::as_str).collect();
        println!("Tags:     {}", joined.join(", "));
    }
    if let Some(body) = note["body"].as_str().filter(|b| !b.is_empty()) {
        println!("\n{body}");
    }
    if let Some(list) = conflicts.filter(|c| !c.is_empty()) {
        println!("\nConflicts ({}):", list.len());
        for c in list {
            let kind = c["kind"].as_str().unwrap_or("overlap");
            let other_id = c["otherNoteId"].as_str().unwrap_or("?");
            let other_title = c["otherTitle"].as_str().unwrap_or("");
            let gap = c["gapMinutes"].as_i64().unwrap_or(0);
            println!("  - [{kind}] {other_id} ({other_title}), gap={gap}m");
        }
    }
}

fn schema_document() -> Value {
    json!({
        "description": "ReminderSchedule & AlertConfig wire schema for AgentsTerm persistent notes/reminders",
        "scheduleRuleTypes": [
            { "type": "once", "date": "YYYY-MM-DD", "time": "HH:MM" },
            { "type": "dates", "entries": [{ "date": "YYYY-MM-DD", "time": "HH:MM" }] },
            { "type": "daily", "interval": 1, "times": ["09:00"] },
            { "type": "weekly", "interval": 1, "days": ["mon", "tue", "wed", "thu", "fri", "sat", "sun"], "times": ["15:00"] },
            { "type": "monthly_day", "interval": 1, "daysOfMonth": [1, -1], "times": ["09:00"] },
            { "type": "monthly_nth_weekday", "interval": 1, "nth": 1, "weekday": "mon", "times": ["10:00"] },
            { "type": "yearly", "interval": 1, "month": 7, "day": 4, "times": ["09:00"] }
        ],
        "alertTypes": ["notification", "alarm"],
        "example": {
            "title": "Summer camp pickup",
            "location": "Northside Rec Center",
            "durationMinutes": 30,
            "schedule": {
                "timezone": "America/Denver",
                "rules": [
                    { "type": "weekly", "interval": 1, "days": ["tue", "thu"], "times": ["15:00"] },
                    { "type": "weekly", "interval": 1, "days": ["fri"], "times": ["17:00"] }
                ],
                "startDate": "2026-06-15",
                "endDate": "2026-08-14",
                "excludeDates": ["2026-07-04"]
            },
            "alert": {
                "alertType": "alarm",
                "snoozeMinutes": 10,
                "autoSilenceMinutes": 10,
                "vibrate": true,
                "leadMinutes": [15]
            }
        }
    })
}

fn reminder_cli_usage(prog: &str) -> String {
    format!(
        "usage: {prog} <subcommand> [options]\n\
\n\
Commands:\n\
  list             list notes/reminders [--status active|completed|archived] [--tag T] [--q Q] [--scheduled-only] [--notes-only]\n\
  get <id>         fetch one note/reminder by ID\n\
  search <query>   search notes/reminders by text [--status S] [--tag T]\n\
  upcoming         list upcoming occurrences [--days N] [--from MS] [--to MS]\n\
  conflicts        check schedule conflicts (--schedule JSON | --schedule-file PATH) [--duration MIN] [--buffer MIN] [--days N] [--ignore ID]\n\
  create           create a note/reminder --title TITLE [--body TEXT|--body-file PATH] [--schedule JSON|--schedule-file PATH] [--alert notification|alarm]\n\
  update <id>      update an attached/unlocked note [--title T] [--body B] [--status S] [--schedule JSON|--clear-schedule]\n\
  complete <id>    mark a note/reminder completed\n\
  archive <id>     archive a note/reminder\n\
  delete <id>      delete a note/reminder\n\
  snooze <id>      snooze a reminder [--minutes N | --until MS]\n\
  attach-image <id> --file <path>\n\
  attach-artifact <id> (--artifact <artId> | --html-file <path>) [--title TITLE]\n\
  schema           print ReminderSchedule JSON schema and example\n\
\n\
Global options:\n\
  --json             emit machine-readable JSON\n\
  --pretty           emit pretty-printed JSON\n\
  --tab <tabId>      actor/source tab ID (defaults to $AGENTSTERM_TAB_ID)\n\
  --message <msgId>  source message ID (defaults to $AGENTSTERM_MESSAGE_ID)\n\
  --host <host>      daemon host (default: config.json / 127.0.0.1)\n\
  --port <port>      daemon port (default: config.json / 7501)\n\
  --token <token>    bearer token (default: config.json)\n\
  --config <path>    path to daemon config.json\n"
    )
}

fn cmd_list_or_search(
    conn: &CliConn,
    parsed: &ParsedArgs,
    query_override: Option<String>,
) -> Result<(), CliError> {
    let mut qs = Vec::new();
    if let Some(ref s) = parsed.status {
        qs.push(format!("status={}", percent_encode(s)));
    }
    if let Some(tag) = parsed.tag_filters.first() {
        qs.push(format!("tag={}", percent_encode(tag)));
    }
    if let Some(q) = query_override.or_else(|| parsed.query.clone()) {
        qs.push(format!("q={}", percent_encode(&q)));
    }
    if parsed.scheduled_only {
        qs.push("scheduledOnly=true".to_string());
    }
    if parsed.notes_only {
        qs.push("notesOnly=true".to_string());
    }
    let path = if qs.is_empty() {
        "/api/reminders".to_string()
    } else {
        format!("/api/reminders?{}", qs.join("&"))
    };
    let resp = conn.request("GET", &path, None)?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else if let Some(list) = resp["reminders"].as_array() {
        if list.is_empty() {
            println!("No reminders found.");
        } else {
            for note in list {
                print_note_summary(note);
            }
        }
        if resp["phoneOffline"].as_bool() == Some(true) {
            eprintln!("(Note: phone is offline — showing host checked-out notes only)");
        }
    }
    Ok(())
}

fn cmd_get(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let id = require_id(parsed, "Usage: get <id>")?;
    let resp = conn.request(
        "GET",
        &format!("/api/reminders/{}", percent_encode(&id)),
        None,
    )?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        print_note_detail(&resp["reminder"], None);
    }
    Ok(())
}

fn cmd_upcoming(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let mut qs = Vec::new();
    if let Some(days) = parsed.days {
        qs.push(format!("days={days}"));
    }
    if let Some(from) = parsed.from_ms {
        qs.push(format!("from={from}"));
    }
    if let Some(to) = parsed.to_ms {
        qs.push(format!("to={to}"));
    }
    let path = if qs.is_empty() {
        "/api/reminders/upcoming".to_string()
    } else {
        format!("/api/reminders/upcoming?{}", qs.join("&"))
    };
    let resp = conn.request("GET", &path, None)?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else if let Some(list) = resp["occurrences"].as_array() {
        if list.is_empty() {
            println!("No upcoming occurrences.");
        } else {
            for occ in list {
                let trigger = occ["triggerAtMs"].as_i64().unwrap_or(0);
                let note_id = occ["noteId"].as_str().unwrap_or("?");
                let title = occ["title"].as_str().unwrap_or("");
                let kind = occ["alertType"].as_str().unwrap_or("notification");
                let snooze = if occ["isSnooze"].as_bool() == Some(true) {
                    " [snooze]"
                } else {
                    ""
                };
                println!("{trigger}  [{kind}]  {note_id}  {title}{snooze}");
            }
        }
        if resp["phoneOffline"].as_bool() == Some(true) {
            eprintln!("(Note: phone is offline — showing host checked-out notes only)");
        }
    }
    Ok(())
}

fn cmd_conflicts(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let Some(schedule) = load_schedule_value(parsed)? else {
        return Err(CliError::usage(
            "Provide --schedule <json> or --schedule-file <path>",
        ));
    };
    let mut body = serde_json::Map::new();
    body.insert("schedule".into(), schedule);
    if let Some(d) = parsed.duration_minutes {
        body.insert("durationMinutes".into(), json!(d));
    }
    if let Some(b) = parsed.buffer_minutes {
        body.insert("bufferMinutes".into(), json!(b));
    }
    if let Some(days) = parsed.days {
        body.insert("days".into(), json!(days));
    }
    if let Some(from) = parsed.from_ms {
        body.insert("fromMs".into(), json!(from));
    }
    if let Some(ref ign) = parsed.ignore_note_id {
        body.insert("ignoreNoteId".into(), json!(ign));
    }
    let resp = conn.request(
        "POST",
        "/api/reminders/conflicts",
        Some(&Value::Object(body)),
    )?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else if let Some(list) = resp["conflicts"].as_array() {
        if list.is_empty() {
            println!("No schedule conflicts detected.");
        } else {
            for c in list {
                let kind = c["kind"].as_str().unwrap_or("overlap");
                let other_id = c["otherNoteId"].as_str().unwrap_or("?");
                let other_title = c["otherTitle"].as_str().unwrap_or("");
                let gap = c["gapMinutes"].as_i64().unwrap_or(0);
                println!("[{kind}] {other_id} ({other_title}) gap={gap}m");
            }
        }
        if resp["phoneOffline"].as_bool() == Some(true) {
            eprintln!("(Note: phone is offline — checked against host checked-out notes only)");
        }
    }
    Ok(())
}

fn cmd_create(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let title = parsed
        .title
        .clone()
        .or_else(|| parsed.positionals.first().cloned())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| CliError::usage("Missing required --title <title>"))?;

    let mut body = serde_json::Map::new();
    body.insert("title".into(), json!(title));
    if let Some(text) = load_body_text(parsed)? {
        body.insert("body".into(), json!(text));
    }
    if let Some(p) = parsed.pinned {
        body.insert("pinned".into(), json!(p));
    }
    if !parsed.tag_filters.is_empty() {
        body.insert("tags".into(), json!(parsed.tag_filters));
    }
    if let Some(ref loc) = parsed.location {
        body.insert("location".into(), json!(loc));
    }
    if let Some(dur) = parsed.duration_minutes {
        body.insert("durationMinutes".into(), json!(dur));
    }
    if !parsed.metadata.is_empty() {
        body.insert("metadata".into(), json!(parsed.metadata));
    }
    if let Some(sched) = load_schedule_value(parsed)? {
        body.insert("schedule".into(), sched);
    }
    if let Some(alert) = build_alert_value(parsed)? {
        body.insert("alert".into(), alert);
    }
    if let Some(tab_id) = resolve_actor_tab(parsed) {
        body.insert("sourceTabId".into(), json!(tab_id));
    }
    if let Some(msg_id) = resolve_message_id(parsed) {
        body.insert("sourceMessageId".into(), json!(msg_id));
    }
    if let Some(v) = parsed.check_conflicts {
        body.insert("checkConflicts".into(), json!(v));
    }
    if let Some(b) = parsed.buffer_minutes {
        body.insert("bufferMinutes".into(), json!(b));
    }
    if let Some(v) = parsed.strict_conflicts {
        body.insert("strictConflicts".into(), json!(v));
    }

    let resp = conn.request("POST", "/api/reminders", Some(&Value::Object(body)))?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        print_note_detail(
            &resp["reminder"],
            resp["conflicts"].as_array().map(Vec::as_slice),
        );
    }
    Ok(())
}

fn cmd_update(
    conn: &CliConn,
    parsed: &ParsedArgs,
    forced_status: Option<&str>,
) -> Result<(), CliError> {
    let id = require_id(parsed, "Usage: update <id> [options]")?;
    let mut body = serde_json::Map::new();
    if let Some(ref t) = parsed.title {
        body.insert("title".into(), json!(t));
    }
    if let Some(text) = load_body_text(parsed)? {
        body.insert("body".into(), json!(text));
    }
    if let Some(status) = forced_status.or(parsed.status.as_deref()) {
        body.insert("status".into(), json!(status));
    }
    if let Some(p) = parsed.pinned {
        body.insert("pinned".into(), json!(p));
    }
    if !parsed.tag_filters.is_empty() {
        body.insert("tags".into(), json!(parsed.tag_filters));
    }
    if parsed.clear_location {
        body.insert("location".into(), Value::Null);
    } else if let Some(ref loc) = parsed.location {
        body.insert("location".into(), json!(loc));
    }
    if parsed.clear_duration {
        body.insert("durationMinutes".into(), Value::Null);
    } else if let Some(dur) = parsed.duration_minutes {
        body.insert("durationMinutes".into(), json!(dur));
    }
    if !parsed.metadata.is_empty() {
        body.insert("metadata".into(), json!(parsed.metadata));
    }
    if parsed.clear_schedule {
        body.insert("schedule".into(), Value::Null);
    } else if let Some(sched) = load_schedule_value(parsed)? {
        body.insert("schedule".into(), sched);
    }
    if let Some(alert) = build_alert_value(parsed)? {
        body.insert("alert".into(), alert);
    }
    if let Some(tab_id) = resolve_actor_tab(parsed) {
        body.insert("actorTabId".into(), json!(tab_id));
    }
    if let Some(v) = parsed.check_conflicts {
        body.insert("checkConflicts".into(), json!(v));
    }
    if let Some(b) = parsed.buffer_minutes {
        body.insert("bufferMinutes".into(), json!(b));
    }
    if let Some(v) = parsed.strict_conflicts {
        body.insert("strictConflicts".into(), json!(v));
    }

    let path = format!("/api/reminders/{}", percent_encode(&id));
    let resp = conn.request("PATCH", &path, Some(&Value::Object(body)))?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        print_note_detail(
            &resp["reminder"],
            resp["conflicts"].as_array().map(Vec::as_slice),
        );
    }
    Ok(())
}

fn cmd_delete(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let id = require_id(parsed, "Usage: delete <id>")?;
    let encoded_id = percent_encode(&id);
    let path = match resolve_actor_tab(parsed) {
        Some(tab_id) => format!(
            "/api/reminders/{encoded_id}?actorTabId={}",
            percent_encode(&tab_id)
        ),
        None => format!("/api/reminders/{encoded_id}"),
    };
    let resp = conn.request("DELETE", &path, None)?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        println!("Deleted {}", resp["deletedId"].as_str().unwrap_or(&id));
    }
    Ok(())
}

fn cmd_snooze(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let id = require_id(parsed, "Usage: snooze <id> [--minutes N | --until MS]")?;
    let mut body = serde_json::Map::new();
    body.insert("action".into(), json!("snooze"));
    if let Some(m) = parsed.snooze_minutes {
        body.insert("snoozeMinutes".into(), json!(m));
    }
    if let Some(u) = parsed.snoozed_until_ms {
        body.insert("snoozedUntilMs".into(), json!(u));
    }
    let path = format!("/api/reminders/{}/ack", percent_encode(&id));
    let resp = conn.request("POST", &path, Some(&Value::Object(body)))?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        print_note_detail(&resp["reminder"], None);
    }
    Ok(())
}

fn cmd_attach_image(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let id = require_id(parsed, "Usage: attach-image <id> --file <path>")?;
    let Some(ref raw_path) = parsed.file_path else {
        return Err(CliError::usage("Missing required --file <path>"));
    };
    let expanded = expand_tilde(raw_path);
    let bytes = fs::read(&expanded)
        .map_err(|e| CliError::usage(format!("Failed to read {raw_path}: {e}")))?;
    let filename = Path::new(raw_path)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("image");
    let actor_tab = resolve_actor_tab(parsed);
    let mut headers: Vec<(&str, &str)> = vec![("X-Filename", filename)];
    if let Some(ref tid) = actor_tab {
        headers.push(("X-Agentsterm-Tab-Id", tid.as_str()));
    }
    let path = format!("/api/reminders/{}/media/image", percent_encode(&id));
    let resp = conn.post_raw_bytes(&path, &bytes, &headers)?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        let med_id = resp["media"]["id"].as_str().unwrap_or("?");
        println!("Attached image {med_id} to {id}");
    }
    Ok(())
}

fn cmd_attach_artifact(conn: &CliConn, parsed: &ParsedArgs) -> Result<(), CliError> {
    let id = require_id(
        parsed,
        "Usage: attach-artifact <id> (--artifact <artId> | --html-file <path>)",
    )?;
    let mut body = serde_json::Map::new();
    let actor_tab = resolve_actor_tab(parsed);
    match (&parsed.artifact_id, &parsed.html_file) {
        (Some(_), Some(_)) => {
            return Err(CliError::usage(
                "Specify either --artifact <artId> or --html-file <path>, not both",
            ));
        }
        (Some(art_id), None) => {
            let Some(ref tid) = actor_tab else {
                return Err(CliError::usage(
                    "Copying a tab artifact requires --tab <tabId> or $AGENTSTERM_TAB_ID",
                ));
            };
            body.insert("tabId".into(), json!(tid));
            body.insert("artifactId".into(), json!(art_id));
        }
        (None, Some(html_path)) => {
            let html = fs::read_to_string(expand_tilde(html_path))
                .map_err(|e| CliError::usage(format!("Failed to read {html_path}: {e}")))?;
            body.insert("html".into(), json!(html));
        }
        (None, None) => {
            return Err(CliError::usage(
                "Provide either --artifact <artId> or --html-file <path>",
            ));
        }
    }
    if let Some(ref t) = parsed.title {
        body.insert("title".into(), json!(t));
    }
    if let Some(ref tid) = actor_tab {
        body.insert("actorTabId".into(), json!(tid));
    }
    let path = format!("/api/reminders/{}/media/artifact", percent_encode(&id));
    let resp = conn.request("POST", &path, Some(&Value::Object(body)))?;
    if parsed.json_out {
        emit_json(&resp, parsed.pretty);
    } else {
        let med_id = resp["media"]["id"].as_str().unwrap_or("?");
        println!("Attached HTML artifact {med_id} to {id}");
    }
    Ok(())
}

fn require_id(parsed: &ParsedArgs, usage: &str) -> Result<String, CliError> {
    parsed
        .positionals
        .first()
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .ok_or_else(|| CliError::usage(usage))
}

pub fn run_reminder_cli(prog: &str, args: &[String]) -> i32 {
    if args.is_empty() || matches!(args[0].as_str(), "-h" | "--help" | "help") {
        print!("{}", reminder_cli_usage(prog));
        return 0;
    }

    let subcmd = args[0].as_str();
    let parsed = match parse_args(&args[1..]) {
        Ok(p) => p,
        Err(err) => {
            let json_mode = args.iter().any(|a| a == "--json" || a == "--pretty");
            emit_err(&err, json_mode);
            return err.exit_code;
        }
    };
    if parsed.help {
        print!("{}", reminder_cli_usage(prog));
        return 0;
    }
    if subcmd == "schema" {
        emit_json(&schema_document(), true);
        return 0;
    }

    let conn = match load_cli_connection(
        parsed.host.clone(),
        parsed.port,
        parsed.token.clone(),
        parsed.config.clone(),
    ) {
        Ok(c) => c,
        Err(err) => {
            emit_err(&err, parsed.json_out);
            return err.exit_code;
        }
    };

    let result = match subcmd {
        "list" => cmd_list_or_search(&conn, &parsed, None),
        "search" => {
            let q = parsed.positionals.join(" ");
            if q.trim().is_empty() {
                Err(CliError::usage("Usage: search <query>"))
            } else {
                cmd_list_or_search(&conn, &parsed, Some(q))
            }
        }
        "get" => cmd_get(&conn, &parsed),
        "upcoming" => cmd_upcoming(&conn, &parsed),
        "conflicts" => cmd_conflicts(&conn, &parsed),
        "create" => cmd_create(&conn, &parsed),
        "update" => cmd_update(&conn, &parsed, None),
        "complete" => cmd_update(&conn, &parsed, Some("completed")),
        "archive" => cmd_update(&conn, &parsed, Some("archived")),
        "delete" => cmd_delete(&conn, &parsed),
        "snooze" => cmd_snooze(&conn, &parsed),
        "attach-image" => cmd_attach_image(&conn, &parsed),
        "attach-artifact" => cmd_attach_artifact(&conn, &parsed),
        other => Err(CliError::usage(format!(
            "Unknown reminder subcommand: {other}. Run `{prog} --help` for usage."
        ))),
    };

    match result {
        Ok(()) => 0,
        Err(err) => {
            emit_err(&err, parsed.json_out);
            err.exit_code
        }
    }
}
