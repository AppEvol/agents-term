mod capture;
mod client;
mod format;
mod help;

use serde_json::{json, Map, Value};
use std::env;
use std::fs;
use std::io::{self, Read};
use std::thread;
use std::time::{Duration, Instant};

use capture::{expand_tilde, fetch_recording, run_action, save_artifact_preview, save_screenshot};
use client::{follow_logs, load_connection, read_token_from_reader, AppClient, CliErr};
use format::{emit, format_ui_brief, node_matches_selector};
use help::{main_help, subcommand_help};

pub(super) const EXIT_USAGE: i32 = 1;
pub(super) const EXIT_DAEMON: i32 = 2;
pub(super) const EXIT_NOT_READY: i32 = 3;
pub(super) const EXIT_APP: i32 = 4;

pub(super) const PREVIEW_COMMAND: &str = "artifact_preview";

pub(super) const NOT_READY_CODES: &[&str] = &[
    "no_app_connected",
    "unsupported_app",
    "inspection_disabled",
    "control_disabled",
    "recording_disabled",
    "app_disconnected",
];

/// How long `record start` waits: the user has to approve the recording on the phone, and the
/// app gives up on them after 60 seconds.
const RECORD_START_TIMEOUT_S: f64 = 75.0;
/// Highest `record start --fps` (the app clamps to the same range).
const RECORD_MAX_FPS: u64 = 60;
/// Bytes of video asked for per `record_read` round trip (the app's own maximum).
pub(super) const RECORD_CHUNK_BYTES: u64 = 512 * 1024;
/// Upper bound on a bearer token read via `--token-stdin`.
pub(super) const MAX_STDIN_TOKEN_BYTES: usize = 8 * 1024;

pub fn run_app_cli(prog: &str, raw_args: &[String]) -> i32 {
    match run_app_cli_inner(prog, raw_args) {
        Ok(code) => code,
        Err(err) => {
            let mut obj = Map::new();
            obj.insert("ok".into(), json!(false));
            if let Some(c) = err.code {
                obj.insert("code".into(), json!(c));
            }
            obj.insert("error".into(), json!(err.message));
            eprintln!("{}", Value::Object(obj));
            err.exit_code
        }
    }
}

fn next_val(args: &[String], i: &mut usize, flag: &str) -> Result<String, CliErr> {
    if *i + 1 >= args.len() {
        return Err(CliErr::bad_args(format!("Missing value for {flag}")));
    }
    *i += 1;
    Ok(args[*i].clone())
}

fn split_flag(arg: &str) -> (&str, Option<&str>) {
    if arg.starts_with("--") {
        if let Some((k, v)) = arg.split_once('=') {
            return (k, Some(v));
        }
    }
    (arg, None)
}

fn take_opt_val(
    args: &[String],
    i: &mut usize,
    flag: &str,
    inline: Option<&str>,
) -> Result<String, CliErr> {
    match inline {
        Some(v) => Ok(v.to_string()),
        None => next_val(args, i, flag),
    }
}

fn run_app_cli_inner(prog: &str, raw_args: &[String]) -> Result<i32, CliErr> {
    if raw_args.is_empty() {
        print!("{}", main_help(prog));
        return Ok(0);
    }

    let mut host: Option<String> = None;
    let mut port: Option<u16> = None;
    let mut token: Option<String> = None;
    let mut token_stdin = false;
    let mut config_arg: Option<String> = None;
    let mut timeout_s: f64 = 15.0;
    let mut pretty = false;
    let mut rest: Vec<String> = Vec::new();

    // Extract global flags from anywhere in argv (before `--`) so they work before or after subcommand.
    let mut i = 0;
    let mut after_double_dash = false;
    while i < raw_args.len() {
        let a = &raw_args[i];
        if after_double_dash {
            rest.push(a.clone());
            i += 1;
            continue;
        }
        if a == "--" {
            after_double_dash = true;
            rest.push(a.clone());
            i += 1;
            continue;
        }
        let (flag, inline) = split_flag(a);
        match flag {
            "--host" => host = Some(take_opt_val(raw_args, &mut i, "--host", inline)?),
            "--port" => {
                let v = take_opt_val(raw_args, &mut i, "--port", inline)?;
                port = Some(
                    v.parse::<u16>()
                        .map_err(|_| CliErr::bad_args(format!("Invalid --port: {v}")))?,
                );
            }
            "--token" => token = Some(take_opt_val(raw_args, &mut i, "--token", inline)?),
            "--token-stdin" => {
                if inline.is_some() {
                    return Err(CliErr::bad_args(format!(
                        "--token-stdin takes no value: {a}"
                    )));
                }
                token_stdin = true;
            }
            "--config" => config_arg = Some(take_opt_val(raw_args, &mut i, "--config", inline)?),
            "--pretty" => {
                if inline.is_some() {
                    return Err(CliErr::bad_args(format!("--pretty takes no value: {a}")));
                }
                pretty = true;
            }
            "--timeout" => {
                let v = take_opt_val(raw_args, &mut i, "--timeout", inline)?;
                let parsed = v
                    .parse::<f64>()
                    .map_err(|_| CliErr::bad_args(format!("Invalid --timeout: {v}")))?;
                if !parsed.is_finite() || parsed <= 0.0 {
                    return Err(CliErr::bad_args(format!("--timeout must be positive: {v}")));
                }
                timeout_s = parsed;
            }
            _ => rest.push(a.clone()),
        }
        i += 1;
    }

    if rest.is_empty() {
        print!("{}", main_help(prog));
        return Ok(EXIT_USAGE);
    }

    // Handle top-level and subcommand help before loading config or connecting.
    if rest[0] == "-h" || rest[0] == "--help" {
        print!("{}", main_help(prog));
        return Ok(0);
    }
    if rest[0] == "help" {
        if rest.len() == 1 {
            print!("{}", main_help(prog));
            return Ok(0);
        }
        if let Some(help) = subcommand_help(prog, &rest[1]) {
            print!("{help}");
            return Ok(0);
        }
        return Err(CliErr::bad_args(format!(
            "Unknown command for help: {}",
            rest[1]
        )));
    }

    let sub = rest[0].as_str();
    let sub_args = &rest[1..];

    // Subcommand-specific `--help` / `-h` (before any `--`).
    let mut wants_help = false;
    for a in sub_args {
        if a == "--" {
            break;
        }
        if a == "-h" || a == "--help" {
            wants_help = true;
            break;
        }
    }
    if wants_help {
        if let Some(help) = subcommand_help(prog, sub) {
            print!("{help}");
            return Ok(0);
        }
        print!("{}", main_help(prog));
        return Ok(0);
    }

    if token_stdin {
        if token.is_some() {
            return Err(CliErr::bad_args("Cannot combine --token and --token-stdin"));
        }
        if sub == "artifact-preview"
            && sub_args
                .iter()
                .take_while(|a| a.as_str() != "--")
                .any(|a| a == "--stdin")
        {
            return Err(CliErr::bad_args(
                "Cannot combine --token-stdin with --stdin",
            ));
        }
        token = Some(read_token_from_reader(&mut io::stdin().lock())?);
    }

    let client = load_connection(host, port, token, config_arg)?;

    match sub {
        "status" => {
            if let Some(extra) = sub_args.first() {
                return Err(CliErr::bad_args(format!("Unknown status option: {extra}")));
            }
            let data = client.status()?;
            emit(&data, pretty);
            if data.get("ready").and_then(Value::as_bool) == Some(true) {
                Ok(0)
            } else {
                Ok(EXIT_NOT_READY)
            }
        }
        "ping" => {
            if let Some(extra) = sub_args.first() {
                return Err(CliErr::bad_args(format!("Unknown ping option: {extra}")));
            }
            let resp = client.command("ping", json!({}), timeout_s)?;
            emit(&resp, pretty);
            Ok(0)
        }
        "state" => {
            if let Some(extra) = sub_args.first() {
                return Err(CliErr::bad_args(format!("Unknown state option: {extra}")));
            }
            let resp = client.command("state", json!({}), timeout_s)?;
            emit(&resp, pretty);
            Ok(0)
        }
        "logs" => {
            let mut limit: i64 = 100;
            let mut categories: Vec<String> = Vec::new();
            let mut since: Option<i64> = None;
            let mut grep: Option<String> = None;
            let mut follow = false;
            let mut interval = 2.0f64;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--limit" => {
                        limit = take_opt_val(sub_args, &mut j, "--limit", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --limit"))?;
                    }
                    "--category" => {
                        categories.push(take_opt_val(sub_args, &mut j, "--category", inline)?);
                    }
                    "--since" => {
                        since = Some(
                            take_opt_val(sub_args, &mut j, "--since", inline)?
                                .parse()
                                .map_err(|_| CliErr::bad_args("Invalid --since"))?,
                        );
                    }
                    "--grep" => grep = Some(take_opt_val(sub_args, &mut j, "--grep", inline)?),
                    "-f" | "--follow" => follow = true,
                    "--interval" => {
                        let v: f64 = take_opt_val(sub_args, &mut j, "--interval", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --interval"))?;
                        if !v.is_finite() || v < 0.0 {
                            return Err(CliErr::bad_args("Invalid --interval"));
                        }
                        interval = v;
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown logs option: {other}")));
                    }
                }
                j += 1;
            }
            let build_args = |since_ts: Option<i64>| -> Value {
                let mut m = Map::new();
                m.insert("limit".into(), json!(limit));
                if !categories.is_empty() {
                    m.insert("categories".into(), json!(categories));
                }
                if let Some(s) = since_ts {
                    m.insert("sinceTs".into(), json!(s));
                }
                if let Some(ref g) = grep {
                    m.insert("contains".into(), json!(g));
                }
                Value::Object(m)
            };
            if !follow {
                let resp = client.command("logs", build_args(since), timeout_s)?;
                emit(&resp, pretty);
                return Ok(0);
            }
            let mut stdout = io::stdout().lock();
            follow_logs(
                &client,
                &build_args,
                since,
                timeout_s,
                interval,
                None,
                &mut stdout,
            )
        }
        "logcat" => {
            let mut lines: i64 = 400;
            let mut raw = false;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--lines" => {
                        lines = take_opt_val(sub_args, &mut j, "--lines", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --lines"))?;
                    }
                    "--raw" => raw = true,
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown logcat option: {other}")));
                    }
                }
                j += 1;
            }
            let resp = client.command("logcat", json!({ "lines": lines }), timeout_s)?;
            if raw {
                println!(
                    "{}",
                    resp.get("result")
                        .and_then(|r| r.get("text"))
                        .and_then(Value::as_str)
                        .unwrap_or("")
                );
            } else {
                emit(&resp, pretty);
            }
            Ok(0)
        }
        "crash" => {
            let mut raw = false;
            for a in sub_args {
                match a.as_str() {
                    "--raw" => raw = true,
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown crash option: {other}")));
                    }
                }
            }
            let resp = client.command("crash", json!({}), timeout_s)?;
            if raw {
                println!(
                    "{}",
                    resp.get("result")
                        .and_then(|r| r.get("text"))
                        .and_then(Value::as_str)
                        .unwrap_or("")
                );
            } else {
                emit(&resp, pretty);
            }
            Ok(0)
        }
        "screenshot" => {
            let mut output: Option<String> = None;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "-o" | "--output" => {
                        output = Some(take_opt_val(sub_args, &mut j, "--output", inline)?);
                    }
                    other => {
                        return Err(CliErr::bad_args(format!(
                            "Unknown screenshot option: {other}"
                        )));
                    }
                }
                j += 1;
            }
            let resp = save_screenshot(&client, timeout_s, output.as_deref())?;
            emit(&resp, pretty);
            Ok(0)
        }
        "artifact-preview" => {
            let mut output: Option<String> = None;
            let mut file: Option<String> = None;
            let mut artifact: Option<String> = None;
            let mut tab: Option<String> = None;
            let mut read_stdin = false;
            let mut wait_ms: Option<u64> = None;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "-o" | "--output" => {
                        output = Some(take_opt_val(sub_args, &mut j, "--output", inline)?);
                    }
                    "-f" | "--file" => {
                        file = Some(take_opt_val(sub_args, &mut j, "--file", inline)?);
                    }
                    "--artifact" => {
                        artifact = Some(take_opt_val(sub_args, &mut j, "--artifact", inline)?);
                    }
                    "--tab" => tab = Some(take_opt_val(sub_args, &mut j, "--tab", inline)?),
                    "--stdin" => read_stdin = true,
                    "--wait-ms" => {
                        let v = take_opt_val(sub_args, &mut j, "--wait-ms", inline)?;
                        wait_ms =
                            Some(v.parse::<u64>().map_err(|_| {
                                CliErr::bad_args(format!("Invalid --wait-ms: {v}"))
                            })?);
                    }
                    other if !other.starts_with('-') && artifact.is_none() => {
                        artifact = Some(other.to_string());
                    }
                    other => {
                        return Err(CliErr::bad_args(format!(
                            "Unknown artifact preview option: {other}"
                        )));
                    }
                }
                j += 1;
            }
            let sources = [file.is_some(), artifact.is_some(), read_stdin];
            if sources.iter().filter(|given| **given).count() != 1 {
                return Err(CliErr::bad_args(
                    "Give the HTML to preview as exactly one of --file <path>, --stdin or <artifactId>",
                ));
            }
            let html = if let Some(path) = file {
                fs::read_to_string(expand_tilde(&path))
                    .map_err(|e| CliErr::bad_args(format!("Failed to read {path}: {e}")))?
            } else if let Some(artifact_id) = artifact {
                let tab_id = tab
                    .or_else(|| env::var("AGENTSTERM_TAB_ID").ok())
                    .map(|t| t.trim().to_string())
                    .filter(|t| !t.is_empty())
                    .ok_or_else(|| {
                        CliErr::bad_args(
                            "Missing tab ID: pass --tab <tabId> or run inside an AgentsTerm tab",
                        )
                    })?;
                client.artifact_html(&tab_id, &artifact_id)?
            } else {
                let mut buf = String::new();
                io::stdin().read_to_string(&mut buf).map_err(|e| {
                    CliErr::bad_args(format!("Failed to read HTML from stdin: {e}"))
                })?;
                buf
            };
            if html.trim().is_empty() {
                return Err(CliErr::bad_args("The HTML to preview is empty"));
            }
            let resp =
                save_artifact_preview(&client, &html, wait_ms, timeout_s, output.as_deref())?;
            emit(&resp, pretty);
            Ok(0)
        }
        "record" => {
            let Some(action) = sub_args.first().map(String::as_str) else {
                return Err(CliErr::bad_args("record requires start, stop or status"));
            };
            let opts = &sub_args[1..];
            let mut max_duration: Option<u64> = None;
            let mut fps: Option<u64> = None;
            let mut output: Option<String> = None;
            let mut no_fetch = false;
            let mut j = 0;
            while j < opts.len() {
                let (flag, inline) = split_flag(&opts[j]);
                match (action, flag) {
                    ("start", "--max-duration") => {
                        let v = take_opt_val(opts, &mut j, "--max-duration", inline)?;
                        max_duration =
                            Some(v.parse::<u64>().ok().filter(|n| *n > 0).ok_or_else(|| {
                                CliErr::bad_args(format!("Invalid --max-duration: {v}"))
                            })?);
                    }
                    ("start", "--fps") => {
                        let v = take_opt_val(opts, &mut j, "--fps", inline)?;
                        fps = Some(
                            v.parse::<u64>()
                                .ok()
                                .filter(|n| (1..=RECORD_MAX_FPS).contains(n))
                                .ok_or_else(|| {
                                    CliErr::bad_args(format!(
                                        "Invalid --fps: {v} (expected 1 to {RECORD_MAX_FPS})"
                                    ))
                                })?,
                        );
                    }
                    ("stop", "-o" | "--output") => {
                        output = Some(take_opt_val(opts, &mut j, "--output", inline)?);
                    }
                    ("stop", "--no-fetch") => no_fetch = true,
                    (_, other) => {
                        return Err(CliErr::bad_args(format!(
                            "Unknown record {action} option: {other}"
                        )));
                    }
                }
                j += 1;
            }
            match action {
                "start" => {
                    let mut args = Map::new();
                    if let Some(secs) = max_duration {
                        args.insert("maxDurationSec".into(), json!(secs));
                    }
                    if let Some(fps) = fps {
                        args.insert("fps".into(), json!(fps));
                    }
                    let resp = client.command(
                        "record_start",
                        Value::Object(args),
                        timeout_s.max(RECORD_START_TIMEOUT_S),
                    )?;
                    emit(&resp, pretty);
                    Ok(0)
                }
                "stop" => {
                    let mut resp = client.command("record_stop", json!({}), timeout_s)?;
                    if !no_fetch {
                        let id = resp
                            .get("result")
                            .and_then(|r| r.get("recordingId"))
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .to_string();
                        let (path, bytes) =
                            fetch_recording(&client, timeout_s, &id, output.as_deref())?;
                        if let Some(r) = resp.get_mut("result").and_then(Value::as_object_mut) {
                            r.insert("path".into(), json!(path.to_string_lossy()));
                            r.insert("bytes".into(), json!(bytes));
                        }
                    }
                    emit(&resp, pretty);
                    Ok(0)
                }
                "status" => {
                    let resp = client.command("record_status", json!({}), timeout_s)?;
                    emit(&resp, pretty);
                    Ok(0)
                }
                other => Err(CliErr::bad_args(format!(
                    "Unknown record action: {other} (expected start, stop or status)"
                ))),
            }
        }
        "dump" => {
            let mut note: Option<String> = None;
            let mut no_screenshot = false;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--note" => note = Some(take_opt_val(sub_args, &mut j, "--note", inline)?),
                    "--no-screenshot" => no_screenshot = true,
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown dump option: {other}")));
                    }
                }
                j += 1;
            }
            let mut args = Map::new();
            args.insert("includeScreenshot".into(), json!(!no_screenshot));
            if let Some(n) = note {
                args.insert("note".into(), json!(n));
            }
            let resp = client.command("dump", Value::Object(args), timeout_s.max(60.0))?;
            emit(&resp, pretty);
            Ok(0)
        }
        "ui" => {
            let mut args = Map::new();
            let mut brief = false;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--brief" => brief = true,
                    "--interactive" => {
                        args.insert("interactiveOnly".into(), json!(true));
                    }
                    "--tag" => {
                        args.insert(
                            "tag".into(),
                            json!(take_opt_val(sub_args, &mut j, "--tag", inline)?),
                        );
                    }
                    "--text" => {
                        args.insert(
                            "text".into(),
                            json!(take_opt_val(sub_args, &mut j, "--text", inline)?),
                        );
                    }
                    "--exact" => {
                        args.insert("exact".into(), json!(true));
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown ui option: {other}")));
                    }
                }
                j += 1;
            }
            let resp = client.command("ui", Value::Object(args), timeout_s)?;
            if brief {
                if let Some(res) = resp.get("result") {
                    println!("{}", format_ui_brief(res));
                }
            } else {
                emit(&resp, pretty);
            }
            Ok(0)
        }
        "tap" | "long-press" => {
            let mut args = Map::new();
            let mut pos_coords: Vec<i64> = Vec::new();
            let mut xy_flag: Option<(i64, i64)> = None;
            let mut has_sel = false;
            let mut screenshot: Option<String> = None;
            let mut settle_s: f64 = 0.6;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--tag" => {
                        args.insert(
                            "tag".into(),
                            json!(take_opt_val(sub_args, &mut j, "--tag", inline)?),
                        );
                        has_sel = true;
                    }
                    "--text" => {
                        args.insert(
                            "text".into(),
                            json!(take_opt_val(sub_args, &mut j, "--text", inline)?),
                        );
                        has_sel = true;
                    }
                    "--exact" => {
                        args.insert("exact".into(), json!(true));
                    }
                    "--index" => {
                        let idx: i64 = take_opt_val(sub_args, &mut j, "--index", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --index"))?;
                        args.insert("index".into(), json!(idx));
                    }
                    "--xy" => {
                        let x: i64 = next_val(sub_args, &mut j, "--xy X")?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --xy X"))?;
                        let y: i64 = next_val(sub_args, &mut j, "--xy Y")?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --xy Y"))?;
                        xy_flag = Some((x, y));
                    }
                    "--duration-ms" | "--duration" if sub == "long-press" => {
                        let d: i64 = take_opt_val(sub_args, &mut j, flag, inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args(format!("Invalid {flag}")))?;
                        args.insert("durationMs".into(), json!(d));
                    }
                    "-s" | "--screenshot" => {
                        screenshot = Some(take_opt_val(sub_args, &mut j, "--screenshot", inline)?);
                    }
                    "--settle" => {
                        let s: f64 = take_opt_val(sub_args, &mut j, "--settle", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --settle"))?;
                        if !s.is_finite() || s < 0.0 {
                            return Err(CliErr::bad_args("Invalid --settle"));
                        }
                        settle_s = s;
                    }
                    other if !other.starts_with('-') => {
                        let n: i64 = other.parse().map_err(|_| {
                            CliErr::bad_args(format!("Invalid coordinate: {other}"))
                        })?;
                        pos_coords.push(n);
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown {sub} option: {other}")));
                    }
                }
                j += 1;
            }
            if !pos_coords.is_empty() && xy_flag.is_some() {
                return Err(CliErr::bad_args(format!(
                    "{sub} takes either X Y or --xy X Y, not both"
                )));
            }
            let coords = if let Some(pair) = xy_flag {
                Some(pair)
            } else if pos_coords.is_empty() {
                None
            } else if pos_coords.len() == 2 {
                Some((pos_coords[0], pos_coords[1]))
            } else {
                return Err(CliErr::bad_args(format!("{sub} needs both X and Y")));
            };

            if coords.is_some()
                && (has_sel || args.contains_key("exact") || args.contains_key("index"))
            {
                return Err(CliErr::bad_args(format!(
                    "{sub} takes either X Y or --tag/--text, not both"
                )));
            }
            if coords.is_none() && !has_sel {
                return Err(CliErr::bad_args(format!(
                    "{sub} needs a target: X Y (screenshot pixels), --tag or --text"
                )));
            }
            if let Some((x, y)) = coords {
                args.insert("x".into(), json!(x));
                args.insert("y".into(), json!(y));
            }
            let cmd_name = if sub == "long-press" {
                "long_press"
            } else {
                "tap"
            };
            run_action(
                &client,
                cmd_name,
                Value::Object(args),
                timeout_s,
                screenshot.as_deref(),
                settle_s,
                pretty,
            )
        }
        "swipe" => {
            let mut coords: Vec<i64> = Vec::new();
            let mut duration_ms: i64 = 300;
            let mut hold_ms: i64 = 0;
            let mut screenshot: Option<String> = None;
            let mut settle_s: f64 = 0.6;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--duration-ms" | "--duration" => {
                        duration_ms = take_opt_val(sub_args, &mut j, flag, inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args(format!("Invalid {flag}")))?;
                    }
                    "--hold-ms" => {
                        hold_ms = take_opt_val(sub_args, &mut j, "--hold-ms", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --hold-ms"))?;
                    }
                    "-s" | "--screenshot" => {
                        screenshot = Some(take_opt_val(sub_args, &mut j, "--screenshot", inline)?);
                    }
                    "--settle" => {
                        let s: f64 = take_opt_val(sub_args, &mut j, "--settle", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --settle"))?;
                        if !s.is_finite() || s < 0.0 {
                            return Err(CliErr::bad_args("Invalid --settle"));
                        }
                        settle_s = s;
                    }
                    other if !other.starts_with('-') => {
                        coords.push(other.parse::<i64>().map_err(|_| {
                            CliErr::bad_args(format!("Invalid swipe coord: {other}"))
                        })?);
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown swipe option: {other}")));
                    }
                }
                j += 1;
            }
            if coords.len() != 4 {
                return Err(CliErr::bad_args(
                    "swipe requires X1 Y1 X2 Y2 (screenshot pixels)",
                ));
            }
            let args = json!({
                "x1": coords[0],
                "y1": coords[1],
                "x2": coords[2],
                "y2": coords[3],
                "durationMs": duration_ms,
                "holdMs": hold_ms,
            });
            let stroke_s = (duration_ms.max(0) + hold_ms.max(0)) as f64 / 1000.0;
            run_action(
                &client,
                "swipe",
                args,
                timeout_s.max(stroke_s + 10.0),
                screenshot.as_deref(),
                settle_s,
                pretty,
            )
        }
        "scroll" => {
            let mut args = Map::new();
            let mut direction = "down".to_string();
            let mut has_pos_dir = false;
            let mut screenshot: Option<String> = None;
            let mut settle_s: f64 = 0.6;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--direction" => {
                        direction = take_opt_val(sub_args, &mut j, "--direction", inline)?;
                    }
                    "--amount" => {
                        let amt: f64 = take_opt_val(sub_args, &mut j, "--amount", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --amount"))?;
                        if !amt.is_finite() {
                            return Err(CliErr::bad_args("Invalid --amount"));
                        }
                        args.insert("amount".into(), json!(amt));
                    }
                    "--tag" => {
                        args.insert(
                            "tag".into(),
                            json!(take_opt_val(sub_args, &mut j, "--tag", inline)?),
                        );
                    }
                    "--text" => {
                        args.insert(
                            "text".into(),
                            json!(take_opt_val(sub_args, &mut j, "--text", inline)?),
                        );
                    }
                    "--exact" => {
                        args.insert("exact".into(), json!(true));
                    }
                    "--index" => {
                        let idx: i64 = take_opt_val(sub_args, &mut j, "--index", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --index"))?;
                        args.insert("index".into(), json!(idx));
                    }
                    "-s" | "--screenshot" => {
                        screenshot = Some(take_opt_val(sub_args, &mut j, "--screenshot", inline)?);
                    }
                    "--settle" => {
                        let s: f64 = take_opt_val(sub_args, &mut j, "--settle", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --settle"))?;
                        if !s.is_finite() || s < 0.0 {
                            return Err(CliErr::bad_args("Invalid --settle"));
                        }
                        settle_s = s;
                    }
                    val if !val.starts_with('-') && !has_pos_dir => {
                        direction = val.to_string();
                        has_pos_dir = true;
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown scroll option: {other}")));
                    }
                }
                j += 1;
            }
            let dir_lower = direction.to_lowercase();
            if !matches!(dir_lower.as_str(), "up" | "down" | "left" | "right") {
                return Err(CliErr::bad_args(format!(
                    "Invalid scroll direction '{direction}' (expected: up, down, left, right)"
                )));
            }
            args.insert("direction".into(), json!(dir_lower));
            run_action(
                &client,
                "scroll",
                Value::Object(args),
                timeout_s,
                screenshot.as_deref(),
                settle_s,
                pretty,
            )
        }
        "type" => {
            let mut args = Map::new();
            let mut text_val: Option<String> = None;
            let mut screenshot: Option<String> = None;
            let mut settle_s: f64 = 0.6;
            let mut j = 0;
            let mut after_sep = false;
            while j < sub_args.len() {
                if after_sep {
                    if text_val.is_none() {
                        text_val = Some(sub_args[j].clone());
                        j += 1;
                        continue;
                    }
                    return Err(CliErr::bad_args(format!(
                        "Unexpected extra argument to type: {}",
                        sub_args[j]
                    )));
                }
                if sub_args[j] == "--" {
                    after_sep = true;
                    j += 1;
                    continue;
                }
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--tag" => {
                        args.insert(
                            "tag".into(),
                            json!(take_opt_val(sub_args, &mut j, "--tag", inline)?),
                        );
                    }
                    "--field" => {
                        args.insert(
                            "field".into(),
                            json!(take_opt_val(sub_args, &mut j, "--field", inline)?),
                        );
                    }
                    "--exact" => {
                        args.insert("exact".into(), json!(true));
                    }
                    "--index" => {
                        let idx: i64 = take_opt_val(sub_args, &mut j, "--index", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --index"))?;
                        args.insert("index".into(), json!(idx));
                    }
                    "--replace" | "--clear" => {
                        args.insert("replace".into(), json!(true));
                    }
                    "--submit" => {
                        args.insert("submit".into(), json!(true));
                    }
                    "-s" | "--screenshot" => {
                        screenshot = Some(take_opt_val(sub_args, &mut j, "--screenshot", inline)?);
                    }
                    "--settle" => {
                        let s: f64 = take_opt_val(sub_args, &mut j, "--settle", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --settle"))?;
                        if !s.is_finite() || s < 0.0 {
                            return Err(CliErr::bad_args("Invalid --settle"));
                        }
                        settle_s = s;
                    }
                    val if !val.starts_with('-') && text_val.is_none() => {
                        text_val = Some(val.to_string());
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown type option: {other}")));
                    }
                }
                j += 1;
            }
            let input_text =
                text_val.ok_or_else(|| CliErr::bad_args("type requires TEXT argument"))?;
            args.insert("text".into(), json!(input_text));
            run_action(
                &client,
                "type",
                Value::Object(args),
                timeout_s,
                screenshot.as_deref(),
                settle_s,
                pretty,
            )
        }
        "key" => {
            let mut key_name: Option<String> = None;
            let mut screenshot: Option<String> = None;
            let mut settle_s: f64 = 0.6;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "-s" | "--screenshot" => {
                        screenshot = Some(take_opt_val(sub_args, &mut j, "--screenshot", inline)?);
                    }
                    "--settle" => {
                        let s: f64 = take_opt_val(sub_args, &mut j, "--settle", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --settle"))?;
                        if !s.is_finite() || s < 0.0 {
                            return Err(CliErr::bad_args("Invalid --settle"));
                        }
                        settle_s = s;
                    }
                    val if !val.starts_with('-') && key_name.is_none() => {
                        key_name = Some(val.to_string());
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown key option: {other}")));
                    }
                }
                j += 1;
            }
            let key = key_name
                .ok_or_else(|| CliErr::bad_args("key requires KEY (back or enter)"))?
                .to_lowercase();
            if !matches!(key.as_str(), "back" | "enter") {
                return Err(CliErr::bad_args(format!(
                    "Invalid key '{key}' (supported: back, enter)"
                )));
            }
            run_action(
                &client,
                "key",
                json!({ "key": key }),
                timeout_s,
                screenshot.as_deref(),
                settle_s,
                pretty,
            )
        }
        "wait" => {
            let mut tag: Option<String> = None;
            let mut text: Option<String> = None;
            let mut exact = false;
            let mut gone = false;
            let mut wait_timeout = 10.0f64;
            let mut interval = 0.4f64;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--tag" => tag = Some(take_opt_val(sub_args, &mut j, "--tag", inline)?),
                    "--text" => text = Some(take_opt_val(sub_args, &mut j, "--text", inline)?),
                    "--exact" => exact = true,
                    "--gone" => gone = true,
                    "--wait-timeout" => {
                        let v: f64 = take_opt_val(sub_args, &mut j, "--wait-timeout", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --wait-timeout"))?;
                        if !v.is_finite() || v <= 0.0 {
                            return Err(CliErr::bad_args("Invalid --wait-timeout"));
                        }
                        wait_timeout = v;
                    }
                    "--interval" => {
                        let v: f64 = take_opt_val(sub_args, &mut j, "--interval", inline)?
                            .parse()
                            .map_err(|_| CliErr::bad_args("Invalid --interval"))?;
                        if !v.is_finite() || v < 0.0 {
                            return Err(CliErr::bad_args("Invalid --interval"));
                        }
                        interval = v;
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown wait option: {other}")));
                    }
                }
                j += 1;
            }
            if tag.is_none() && text.is_none() {
                return Err(CliErr::bad_args("wait needs --tag or --text"));
            }
            let mut ui_args = Map::new();
            if let Some(ref t) = tag {
                ui_args.insert("tag".into(), json!(t));
            }
            if let Some(ref t) = text {
                ui_args.insert("text".into(), json!(t));
            }
            if exact {
                ui_args.insert("exact".into(), json!(true));
            }

            let started = Instant::now();
            loop {
                let resp = client.command("ui", Value::Object(ui_args.clone()), timeout_s)?;
                let nodes: Vec<Value> = resp
                    .get("result")
                    .and_then(|r| r.get("nodes"))
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter(|n| {
                                node_matches_selector(n, tag.as_deref(), text.as_deref(), exact)
                            })
                            .cloned()
                            .collect()
                    })
                    .unwrap_or_default();
                let waited_ms = started.elapsed().as_millis() as u64;
                if (!nodes.is_empty()) != gone {
                    emit(
                        &json!({
                            "ok": true,
                            "waitedMs": waited_ms,
                            "gone": gone,
                            "nodes": nodes,
                        }),
                        pretty,
                    );
                    return Ok(0);
                }
                if started.elapsed().as_secs_f64() >= wait_timeout {
                    let what = if gone {
                        "still on screen"
                    } else {
                        "not on screen"
                    };
                    return Err(CliErr::new(
                        format!("Element is {what} after {wait_timeout}s"),
                        EXIT_APP,
                        Some("wait_timeout"),
                    ));
                }
                thread::sleep(Duration::from_secs_f64(interval.max(0.05)));
            }
        }
        "raw" => {
            let mut cmd_name: Option<String> = None;
            let mut args_json: Option<String> = None;
            let mut j = 0;
            while j < sub_args.len() {
                let (flag, inline) = split_flag(&sub_args[j]);
                match flag {
                    "--args" => {
                        args_json = Some(take_opt_val(sub_args, &mut j, "--args", inline)?);
                    }
                    other if !other.starts_with('-') && cmd_name.is_none() => {
                        cmd_name = Some(other.to_string());
                    }
                    other if args_json.is_none() => {
                        args_json = Some(other.to_string());
                    }
                    other => {
                        return Err(CliErr::bad_args(format!("Unknown raw option: {other}")));
                    }
                }
                j += 1;
            }
            let cmd =
                cmd_name.ok_or_else(|| CliErr::bad_args("raw requires COMMAND [--args JSON]"))?;
            let args: Value = match args_json {
                Some(raw_str) => {
                    let parsed: Value = serde_json::from_str(&raw_str)
                        .map_err(|e| CliErr::bad_args(format!("--args is not valid JSON: {e}")))?;
                    if !parsed.is_object() {
                        return Err(CliErr::bad_args("--args must be a JSON object"));
                    }
                    parsed
                }
                None => json!({}),
            };
            let resp = client.command(&cmd, args, timeout_s)?;
            emit(&resp, pretty);
            Ok(0)
        }
        other => Err(CliErr::bad_args(format!("Unknown app command: {other}"))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sys::config::next_atomic_seq;
    use base64::Engine;
    use std::cell::RefCell;
    use std::os::unix::fs::PermissionsExt;

    struct FakeLogsClient {
        batches: RefCell<Vec<Result<Value, CliErr>>>,
        sent_since: RefCell<Vec<Option<i64>>>,
    }

    impl AppClient for FakeLogsClient {
        fn status(&self) -> Result<Value, CliErr> {
            unreachable!()
        }

        fn command(&self, _cmd: &str, args: Value, _timeout_s: f64) -> Result<Value, CliErr> {
            self.sent_since
                .borrow_mut()
                .push(args.get("sinceTs").and_then(Value::as_i64));
            self.batches.borrow_mut().remove(0)
        }
    }

    #[test]
    fn logs_follow_dedupes_inclusive_since_and_keeps_same_ms_events() {
        let client = FakeLogsClient {
            batches: RefCell::new(vec![
                Ok(json!({ "result": { "events": [
                    { "ts": 10, "event": "a" },
                    { "ts": 20, "event": "b" }
                ]}})),
                Ok(json!({ "result": { "events": [
                    { "ts": 20, "event": "b" },
                    { "ts": 20, "event": "c" },
                    { "ts": 30, "event": "d" }
                ]}})),
                Ok(json!({ "result": { "events": [
                    { "ts": 30, "event": "d" }
                ]}})),
                Err(CliErr::new(
                    "transient",
                    EXIT_NOT_READY,
                    Some("app_disconnected"),
                )),
                Ok(json!({ "result": { "events": [
                    { "ts": 30, "event": "d" },
                    { "ts": 40, "event": "e" }
                ]}})),
            ]),
            sent_since: RefCell::new(Vec::new()),
        };

        let build_args = |since_ts: Option<i64>| -> Value {
            let mut m = Map::new();
            m.insert("limit".into(), json!(100));
            if let Some(s) = since_ts {
                m.insert("sinceTs".into(), json!(s));
            }
            Value::Object(m)
        };

        let mut out = Vec::new();
        let rc = follow_logs(&client, &build_args, None, 15.0, 0.0, Some(5), &mut out).unwrap();
        assert_eq!(rc, 0);

        let lines: Vec<String> = String::from_utf8(out)
            .unwrap()
            .lines()
            .map(|l| {
                let v: Value = serde_json::from_str(l).unwrap();
                v["event"].as_str().unwrap().to_string()
            })
            .collect();
        assert_eq!(lines, vec!["a", "b", "c", "d", "e"]);
        assert_eq!(
            *client.sent_since.borrow(),
            vec![None, Some(20), Some(30), Some(30), Some(30)]
        );
    }

    #[test]
    fn ui_brief_formats_android_snapshot_exactly() {
        let result = json!({
            "width": 1080,
            "height": 2400,
            "nodeCount": 2,
            "windows": [
                { "index": 0, "type": "activity" },
                { "index": 1, "type": "popup" }
            ],
            "nodes": [
                {
                    "id": 4,
                    "window": 0,
                    "bounds": [900, 2100, 1060, 2300],
                    "center": [980, 2200],
                    "role": "Button",
                    "description": "Send",
                    "tag": "send_button",
                    "clickable": true
                },
                {
                    "id": 3,
                    "window": 1,
                    "bounds": [0, 2100, 880, 2300],
                    "center": [440, 2200],
                    "text": "Message",
                    "value": "dra\"ft",
                    "tag": "composer_input",
                    "editable": true,
                    "focused": true,
                    "enabled": false,
                    "toggle": "on",
                    "selected": false
                }
            ]
        });
        let formatted = format_ui_brief(&result);
        let lines: Vec<&str> = formatted.lines().collect();
        assert_eq!(
            lines,
            vec![
                "# 1080x2400 screenshot pixels; windows 0:activity, 1:popup; [x,y] is each element's center",
                "[980,2200] Button description=\"Send\" tag=send_button clickable",
                "[440,2200] \"Message\" value=\"dra\\\"ft\" tag=composer_input toggle=on selected=false editable focused disabled window=1",
            ]
        );
    }

    #[test]
    fn read_token_from_reader_trims_and_validates() {
        let mut ok = io::Cursor::new(b"  tok_secret_123\r\n");
        assert_eq!(read_token_from_reader(&mut ok).unwrap(), "tok_secret_123");

        let mut empty = io::Cursor::new(b"   \n\t ");
        assert!(read_token_from_reader(&mut empty).is_err());

        let mut multiline = io::Cursor::new(b"line1\nline2\n");
        assert!(read_token_from_reader(&mut multiline).is_err());

        let mut nul = io::Cursor::new(b"tok\0bad");
        assert!(read_token_from_reader(&mut nul).is_err());

        let huge_bytes = vec![b'a'; MAX_STDIN_TOKEN_BYTES + 1];
        let mut huge = io::Cursor::new(huge_bytes);
        assert!(read_token_from_reader(&mut huge).is_err());
    }

    #[test]
    fn main_help_documents_safe_token_input_and_warns_against_argv() {
        let help = main_help("agents_term_app_cli");
        assert!(help.contains("--token-stdin"));
        assert!(help.contains("AGENTSTERM_TOKEN"));
        assert!(help.contains("ps/argv"));
    }

    struct FakeCaptureClient {
        responses: RefCell<Vec<Result<Value, CliErr>>>,
    }

    impl AppClient for FakeCaptureClient {
        fn status(&self) -> Result<Value, CliErr> {
            unreachable!()
        }

        fn command(&self, _cmd: &str, _args: Value, _timeout_s: f64) -> Result<Value, CliErr> {
            self.responses.borrow_mut().remove(0)
        }
    }

    #[test]
    fn screenshot_and_recording_are_mode_0600_and_refuse_symlinks() {
        let dir = std::env::temp_dir().join(format!(
            "agentsterm-capture-sec-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        fs::create_dir_all(&dir).unwrap();

        let png_bytes = b"\x89PNG\r\n\x1a\nsecret-phone-screen";
        let png_b64 = base64::engine::general_purpose::STANDARD.encode(png_bytes);

        // 1. Screenshot writes atomically with mode 0600.
        let shot_path = dir.join("shot.png");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({ "result": { "pngBase64": png_b64 } }))]),
        };
        let resp = save_screenshot(&client, 5.0, Some(shot_path.to_str().unwrap())).unwrap();
        assert_eq!(resp["result"]["bytes"], png_bytes.len());
        assert_eq!(fs::read(&shot_path).unwrap(), png_bytes);
        let shot_mode = fs::symlink_metadata(&shot_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(shot_mode, 0o600);

        // 2. Screenshot refuses to write through a symlink and leaves victim untouched.
        let victim = dir.join("victim.txt");
        fs::write(&victim, b"untouched").unwrap();
        let shot_link = dir.join("shot-link.png");
        std::os::unix::fs::symlink(&victim, &shot_link).unwrap();
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({ "result": { "pngBase64": png_b64 } }))]),
        };
        let err = save_screenshot(&client, 5.0, Some(shot_link.to_str().unwrap())).unwrap_err();
        assert_eq!(err.code.as_deref(), Some("io_error"));
        assert_eq!(fs::read(&victim).unwrap(), b"untouched");

        // 3. Recording writes atomically with mode 0600.
        let mp4_bytes = b"\x00\x00\x00\x18ftypmp42-secret-video";
        let chunk_b64 = base64::engine::general_purpose::STANDARD.encode(mp4_bytes);
        let rec_path = dir.join("rec.mp4");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({
                "result": { "dataBase64": chunk_b64, "eof": true }
            }))]),
        };
        let (_, written) =
            fetch_recording(&client, 5.0, "rec_1", Some(rec_path.to_str().unwrap())).unwrap();
        assert_eq!(written as usize, mp4_bytes.len());
        assert_eq!(fs::read(&rec_path).unwrap(), mp4_bytes);
        let rec_mode = fs::symlink_metadata(&rec_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(rec_mode, 0o600);

        // 4. Recording refuses symlink target and leaves victim untouched.
        let rec_link = dir.join("rec-link.mp4");
        std::os::unix::fs::symlink(&victim, &rec_link).unwrap();
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![Ok(json!({
                "result": { "dataBase64": chunk_b64, "eof": true }
            }))]),
        };
        let err =
            fetch_recording(&client, 5.0, "rec_2", Some(rec_link.to_str().unwrap())).unwrap_err();
        assert_eq!(err.code.as_deref(), Some("io_error"));
        assert_eq!(fs::read(&victim).unwrap(), b"untouched");

        // 5. Mid-stream recording error leaves no partial file at target.
        let failed_rec = dir.join("failed.mp4");
        let client = FakeCaptureClient {
            responses: RefCell::new(vec![
                Ok(json!({ "result": { "dataBase64": chunk_b64, "eof": false } })),
                Err(CliErr::new("disconnect", EXIT_APP, Some("app_error"))),
            ]),
        };
        assert!(
            fetch_recording(&client, 5.0, "rec_3", Some(failed_rec.to_str().unwrap())).is_err()
        );
        assert!(!failed_rec.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn help_text_and_embedded_docs_avoid_world_tmp_capture_paths() {
        let help = main_help("agents_term_app_cli");
        assert!(
            !help.contains(" /tmp/") && !help.contains("`/tmp/"),
            "help should not recommend world-writable /tmp"
        );
        assert!(
            !crate::sys::config::EMBEDDED_LIVE_DEBUGGING_MD.contains(" /tmp/")
                && !crate::sys::config::EMBEDDED_LIVE_DEBUGGING_MD.contains("`/tmp/"),
            "docs/live-debugging.md should not recommend world-writable /tmp"
        );
    }
}
