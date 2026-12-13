//! Comprehensive integration tests for the native Rust `agents_term_app_cli` / `agentsterm-daemon app`
//! CLI, porting and expanding all regression cases previously covered by `app_state_cli/test_app_state_cli.py`.
#![allow(clippy::too_many_lines)]

mod common;

use base64::Engine;
use common::{bin_path, make_temp_dir};
use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::{Command, Output, Stdio};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::thread;
use std::time::Duration;

const STORED_ARTIFACT_HTML: &str = "<main>Stored deck</main>";
const TOKEN: &str = "tok_test";
const PNG_BYTES: &[u8] = b"\x89PNG\r\n\x1a\nfake";
/// The stub's finished recording; `record_read` serves it at most `MP4_CHUNK` bytes at a time.
const MP4_BYTES: &[u8] = b"\x00\x00\x00\x18ftypmp42-not-really-a-video";
const MP4_CHUNK: usize = 10;

const EXIT_USAGE: i32 = 1;
const EXIT_DAEMON: i32 = 2;
const EXIT_NOT_READY: i32 = 3;
const EXIT_APP: i32 = 4;

#[derive(Default)]
struct StubState {
    ready: bool,
    control: bool,
    recording: bool,
    old_daemon: bool,
    non_json_ok: bool,
    ui_calls: usize,
    appears_after: usize,
    requests: Vec<Value>,
    /// Commands the connected app announced; `None` leaves `activeClient` out of the status.
    app_commands: Option<Vec<&'static str>>,
}

struct StubServer {
    port: u16,
    state: Arc<Mutex<StubState>>,
    stop: Arc<AtomicBool>,
}

impl StubServer {
    fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        listener.set_nonblocking(true).unwrap();

        let state = Arc::new(Mutex::new(StubState {
            ready: true,
            control: true,
            recording: true,
            ..Default::default()
        }));
        let stop = Arc::new(AtomicBool::new(false));

        let st_clone = Arc::clone(&state);
        let stop_clone = Arc::clone(&stop);
        thread::spawn(move || {
            while !stop_clone.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                        handle_conn(&mut stream, &st_clone);
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });

        Self { port, state, stop }
    }

    fn reset(&self) {
        let mut s = self.state.lock().unwrap();
        s.ready = true;
        s.control = true;
        s.old_daemon = false;
        s.non_json_ok = false;
        s.ui_calls = 0;
        s.appears_after = 0;
        s.requests.clear();
    }
}

impl Drop for StubServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn write_http(stream: &mut impl Write, status: u16, body: &[u8]) {
    let reason = match status {
        200 => "OK",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        _ => "Error",
    };
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

fn handle_conn(stream: &mut std::net::TcpStream, state: &Arc<Mutex<StubState>>) {
    let mut reader = BufReader::new(stream.try_clone().unwrap());
    let mut req_line = String::new();
    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = req_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let path = parts[1];

    let mut content_len: usize = 0;
    let mut auth = String::new();
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            let kl = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if kl == "content-length" {
                content_len = val.parse().unwrap_or(0);
            } else if kl == "authorization" {
                auth = val.to_string();
            }
        }
    }

    let mut body_bytes = vec![0u8; content_len];
    if content_len > 0 {
        let _ = reader.read_exact(&mut body_bytes);
    }

    if auth != format!("Bearer {TOKEN}") {
        write_http(
            stream,
            401,
            json!({ "error": "Invalid bearer token" })
                .to_string()
                .as_bytes(),
        );
        return;
    }

    let mut st = state.lock().unwrap();
    if st.old_daemon {
        write_http(
            stream,
            404,
            json!({ "error": format!("Unknown endpoint {method} {path}") })
                .to_string()
                .as_bytes(),
        );
        return;
    }
    if st.non_json_ok {
        write_http(stream, 200, b"not-json");
        return;
    }

    if method == "GET" && path == "/api/app/status" {
        let resp = json!({
            "ready": st.ready,
            "controlReady": st.ready && st.control,
            "reason": if st.ready { Value::Null } else { json!("inspection_disabled") },
            "target": Value::Null,
            "activeClient": st.app_commands.as_ref().map(|commands| json!({ "commands": commands })),
            "clients": []
        });
        write_http(stream, 200, resp.to_string().as_bytes());
        return;
    }

    if method == "GET" && path == "/api/tabs/tab_1/artifacts/art_0123456789abcdef/content" {
        write_http(stream, 200, STORED_ARTIFACT_HTML.as_bytes());
        return;
    }

    if method != "POST" || path != "/api/app/command" {
        write_http(
            stream,
            404,
            json!({ "error": "nope" }).to_string().as_bytes(),
        );
        return;
    }

    let body: Value = serde_json::from_slice(&body_bytes).unwrap_or_else(|_| json!({}));
    st.requests.push(body.clone());

    if !st.ready {
        write_http(
            stream,
            403,
            json!({
                "ok": false,
                "code": "inspection_disabled",
                "error": "remote inspection is off"
            })
            .to_string()
            .as_bytes(),
        );
        return;
    }

    let command = body["command"].as_str().unwrap_or("");
    let args = body.get("args").cloned().unwrap_or_else(|| json!({}));

    let result = match command {
        "screenshot" => {
            let b64 = base64::engine::general_purpose::STANDARD.encode(PNG_BYTES);
            json!({ "capturedAt": 1, "pngBase64": b64 })
        }
        "artifact_preview" => {
            let b64 = base64::engine::general_purpose::STANDARD.encode(PNG_BYTES);
            json!({
                "capturedAt": 1,
                "pngBase64": b64,
                "widthPx": 1080,
                "heightPx": 2040,
                "pageLoaded": true,
                "viewport": { "width": 412, "height": 777, "devicePixelRatio": 2.625, "scrollHeight": 777 },
                "console": ["error: boom (line 3)"],
                "webViewVersion": "131.0"
            })
        }
        "ui" => {
            st.ui_calls += 1;
            let flat_mode = args.get("flat").and_then(Value::as_bool) == Some(true);
            let all_nodes = vec![
                json!({
                    "id": 4,
                    "window": 0,
                    "bounds": [900, 2100, 1060, 2300],
                    "center": [980, 2200],
                    "kind": "Button",
                    "role": "Button",
                    "description": "Send",
                    "tag": "send_button",
                    "clickable": true,
                }),
                json!({
                    "id": 3,
                    "window": 1,
                    "bounds": [0, 2100, 880, 2300],
                    "center": [440, 2200],
                    "kind": "TextField",
                    "text": "Message",
                    "value": "dra\"ft",
                    "tag": "composer_input",
                    "editable": true,
                    "focused": true,
                    "enabled": false,
                    "toggle": "on",
                    "selected": false,
                }),
            ];
            let wanted_tag = args.get("tag").and_then(Value::as_str);
            let wanted_id = args.get("id").and_then(Value::as_i64);
            let matching_nodes: Vec<Value> = if wanted_tag.is_some() || wanted_id.is_some() {
                all_nodes
                    .into_iter()
                    .filter(|n| {
                        let tag_ok = wanted_tag.is_none_or(|w| n["tag"].as_str() == Some(w));
                        let id_ok = wanted_id.is_none_or(|id| n["id"].as_i64() == Some(id));
                        tag_ok && id_ok && st.ui_calls >= st.appears_after
                    })
                    .collect()
            } else {
                all_nodes
            };

            if flat_mode {
                json!({
                    "width": 1080,
                    "height": 2400,
                    "nodeCount": matching_nodes.len(),
                    "nodes": matching_nodes,
                    "windows": [
                        { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false },
                        { "index": 1, "type": "popup", "bounds": [0, 2000, 1080, 2400], "modal": true }
                    ]
                })
            } else if wanted_tag.is_some() || wanted_id.is_some() {
                let roots: Vec<Value> = if matching_nodes.is_empty() {
                    Vec::new()
                } else {
                    vec![json!({
                        "id": 100,
                        "window": 0,
                        "bounds": [0, 0, 1080, 2400],
                        "center": [540, 1200],
                        "kind": "Region",
                        "tag": "root_container",
                        "children": matching_nodes,
                    })]
                };
                let count = roots
                    .first()
                    .and_then(|r| r["children"].as_array())
                    .map_or(0, Vec::len);
                json!({
                    "width": 1080,
                    "height": 2400,
                    "screen": "workspace",
                    "nodeCount": count,
                    "roots": roots,
                    "windows": [
                        { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false }
                    ]
                })
            } else {
                json!({
                    "width": 1080,
                    "height": 2400,
                    "screen": "workspace",
                    "activeModal": "new_tab",
                    "drawerOpen": false,
                    "selectedTabId": "tab_abc",
                    "connectionState": "CONNECTED",
                    "ime": { "visible": true, "heightPx": 740 },
                    "focusedNodeId": 131,
                    "activeWindow": 1,
                    "obscuredWindows": [0],
                    "nodeCount": 4,
                    "windows": [
                        { "index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": false },
                        { "index": 1, "type": "dialog", "bounds": [0, 420, 1080, 2400], "modal": true }
                    ],
                    "roots": [
                        {
                            "id": 108,
                            "window": 1,
                            "bounds": [0, 420, 1080, 2400],
                            "center": [540, 1410],
                            "kind": "Region",
                            "tag": "new_tab_sheet",
                            "scrollable": true,
                            "scroll": { "y": { "value": 0.0, "max": 1420.0, "reverse": false } },
                            "children": [
                                {
                                    "id": 112,
                                    "window": 1,
                                    "bounds": [40, 460, 400, 520],
                                    "center": [220, 490],
                                    "kind": "Heading",
                                    "text": "New Tab",
                                    "heading": true
                                },
                                {
                                    "id": 124,
                                    "window": 1,
                                    "bounds": [40, 540, 500, 640],
                                    "center": [270, 590],
                                    "tag": "agent_option_shell",
                                    "text": "Shell",
                                    "clickable": true,
                                    "selected": false
                                },
                                {
                                    "id": 131,
                                    "window": 1,
                                    "bounds": [40, 660, 1040, 760],
                                    "center": [540, 710],
                                    "kind": "TextField",
                                    "tag": "new_tab_name_input",
                                    "value": "fix-tree",
                                    "truncated": true,
                                    "originalLength": 20,
                                    "editable": true,
                                    "focused": true
                                }
                            ]
                        }
                    ]
                })
            }
        }
        "tap" | "long_press" | "swipe" | "scroll" | "type" | "key" if !st.control => {
            write_http(
                stream,
                403,
                json!({
                    "ok": false,
                    "code": "control_disabled",
                    "error": "remote control is off"
                })
                .to_string()
                .as_bytes(),
            );
            return;
        }
        "tap" | "long_press" | "swipe" | "scroll" | "type" | "key" => {
            let mut res = serde_json::Map::new();
            res.insert("echo".into(), args.clone());
            if matches!(command, "tap" | "long_press" | "type") {
                let target_id = args.get("id").and_then(Value::as_i64).unwrap_or(124);
                let target_tag = args
                    .get("tag")
                    .and_then(Value::as_str)
                    .unwrap_or("agent_option_shell");
                res.insert("node".into(), json!({ "id": target_id, "tag": target_tag }));
            }
            if command == "scroll" {
                if let Some(dir) = args.get("direction").cloned() {
                    res.insert("direction".into(), dir);
                }
            }
            if command == "swipe" {
                if let (Some(x1), Some(y1), Some(x2), Some(y2)) = (
                    args.get("x1").and_then(Value::as_i64),
                    args.get("y1").and_then(Value::as_i64),
                    args.get("x2").and_then(Value::as_i64),
                    args.get("y2").and_then(Value::as_i64),
                ) {
                    res.insert("from".into(), json!([x1, y1]));
                    res.insert("to".into(), json!([x2, y2]));
                }
            }
            if command == "key" {
                if let Some(k) = args.get("key").cloned() {
                    res.insert("key".into(), k);
                }
                res.insert("outcome".into(), json!("dismissed"));
            }
            match args.get("after").and_then(Value::as_str) {
                Some("ui") => {
                    res.insert(
                        "ui".into(),
                        json!({
                            "width": 1080,
                            "height": 2400,
                            "screen": "workspace",
                            "activeWindow": 1,
                            "nodeCount": 1,
                            "windows": [
                                { "index": 1, "type": "dialog", "bounds": [0, 420, 1080, 2400], "modal": true }
                            ],
                            "roots": [
                                {
                                    "id": 124,
                                    "window": 1,
                                    "bounds": [40, 540, 500, 640],
                                    "center": [270, 590],
                                    "tag": "agent_option_shell",
                                    "text": "Shell",
                                    "clickable": true,
                                    "selected": true
                                }
                            ]
                        }),
                    );
                }
                Some("diff") => {
                    res.insert(
                        "uiDiff".into(),
                        json!({
                            "changed": true,
                            "headerChanges": {
                                "activeModal": { "before": "new_tab", "after": null }
                            },
                            "windowsAdded": [],
                            "windowsRemoved": [
                                { "index": 1, "type": "dialog", "bounds": [0, 420, 1080, 2400], "modal": true }
                            ],
                            "mutated": [
                                {
                                    "id": 118,
                                    "window": 1,
                                    "tag": "agent_option_codex",
                                    "changes": {
                                        "selected": { "before": true, "after": false }
                                    }
                                },
                                {
                                    "id": 124,
                                    "window": 1,
                                    "tag": "agent_option_shell",
                                    "changes": {
                                        "selected": { "before": false, "after": true }
                                    }
                                }
                            ],
                            "added": [
                                {
                                    "id": 145,
                                    "window": 1,
                                    "tag": "shell_notice",
                                    "text": "Starts an interactive shell session"
                                }
                            ],
                            "removed": [
                                {
                                    "id": 99,
                                    "window": 1,
                                    "tag": "old_hint",
                                    "text": "Old"
                                }
                            ]
                        }),
                    );
                }
                _ => {}
            }
            Value::Object(res)
        }
        "record_start" | "record_stop" | "record_status" | "record_read" if !st.recording => {
            write_http(
                stream,
                403,
                json!({
                    "ok": false,
                    "code": "recording_disabled",
                    "error": "screen recording is off"
                })
                .to_string()
                .as_bytes(),
            );
            return;
        }
        "record_start" => json!({ "state": "recording", "recordingId": "rec1" }),
        "record_status" => json!({ "state": "idle" }),
        "record_stop" => json!({
            "state": "finished",
            "recordingId": "rec1",
            "durationMs": 4200,
            "bytes": MP4_BYTES.len(),
        }),
        "record_read" => {
            let offset = (args["offset"].as_u64().unwrap_or(0) as usize).min(MP4_BYTES.len());
            let wanted = args["length"].as_u64().unwrap_or(0) as usize;
            let end = (offset + wanted.min(MP4_CHUNK)).min(MP4_BYTES.len());
            json!({
                "recordingId": "rec1",
                "offset": offset,
                "length": end - offset,
                "totalBytes": MP4_BYTES.len(),
                "eof": end == MP4_BYTES.len(),
                "dataBase64": base64::engine::general_purpose::STANDARD.encode(&MP4_BYTES[offset..end]),
            })
        }
        "fail" => {
            write_http(
                stream,
                502,
                json!({ "ok": false, "code": "app_error", "error": "boom" })
                    .to_string()
                    .as_bytes(),
            );
            return;
        }
        "disconnected" => {
            write_http(
                stream,
                503,
                json!({ "ok": false, "code": "app_disconnected", "error": "gone" })
                    .to_string()
                    .as_bytes(),
            );
            return;
        }
        "timedout" => {
            write_http(
                stream,
                504,
                json!({ "ok": false, "code": "timeout", "error": "slow" })
                    .to_string()
                    .as_bytes(),
            );
            return;
        }
        _ => json!({ "echo": args }),
    };

    let resp = json!({
        "ok": true,
        "clientId": "c1",
        "command": command,
        "elapsedMs": 3,
        "result": result,
    });
    write_http(stream, 200, resp.to_string().as_bytes());
}

struct CliHarness {
    cli_link: PathBuf,
    config_path: PathBuf,
    server: StubServer,
    // Dropped last so `server` shuts down before the temp dir is removed.
    tmp: common::TempDir,
}

impl CliHarness {
    fn new() -> Self {
        let server = StubServer::start();
        let tmp = make_temp_dir("agentsterm-app-cli-suite");
        let bin_dir = tmp.join("bin");
        fs::create_dir_all(&bin_dir).unwrap();
        let cli_link = bin_dir.join("agents_term_app_cli");
        std::os::unix::fs::symlink(bin_path(), &cli_link).unwrap();

        let config_path = tmp.join("config.json");
        fs::write(
            &config_path,
            json!({
                "token": TOKEN,
                "host": "127.0.0.1",
                "port": server.port,
            })
            .to_string(),
        )
        .unwrap();

        Self {
            cli_link,
            config_path,
            server,
            tmp,
        }
    }

    fn run(&self, argv: &[&str]) -> Output {
        self.run_with_env(argv, &[])
    }

    fn run_with_env(&self, argv: &[&str], extra_env: &[(&str, &str)]) -> Output {
        let mut cmd = Command::new(&self.cli_link);
        cmd.arg("--config")
            .arg(&self.config_path)
            .args(argv)
            .env("HOME", &self.tmp)
            .env_remove("AGENTS_TERM_HOST")
            .env_remove("AGENTS_TERM_PORT")
            .env_remove("AGENTSTERM_TOKEN")
            .env_remove("AGENTS_TERM_TOKEN");
        for (k, v) in extra_env {
            cmd.env(k, v);
        }
        cmd.output().unwrap()
    }

    fn sent(&self, argv: &[&str]) -> Vec<(String, Value)> {
        self.server.state.lock().unwrap().requests.clear();
        let out = self.run(argv);
        assert_eq!(
            out.status.code(),
            Some(0),
            "command {argv:?} failed: stderr={}",
            String::from_utf8_lossy(&out.stderr)
        );
        self.server
            .state
            .lock()
            .unwrap()
            .requests
            .iter()
            .map(|r| {
                (
                    r["command"].as_str().unwrap().to_string(),
                    r["args"].clone(),
                )
            })
            .collect()
    }
}

fn parse_json(bytes: &[u8]) -> Value {
    serde_json::from_slice(bytes).unwrap_or_else(|e| {
        panic!(
            "expected JSON, got {:?}: {e}",
            String::from_utf8_lossy(bytes)
        )
    })
}

#[test]
fn status_ready_and_not_ready_exit_codes() {
    let h = CliHarness::new();

    let out = h.run(&["status"]);
    assert_eq!(out.status.code(), Some(0));
    assert_eq!(parse_json(&out.stdout)["ready"], json!(true));

    h.server.state.lock().unwrap().ready = false;
    let out = h.run(&["status"]);
    assert_eq!(out.status.code(), Some(EXIT_NOT_READY));
    assert_eq!(parse_json(&out.stdout)["ready"], json!(false));
}

#[test]
fn global_flags_work_before_and_after_subcommand() {
    let h = CliHarness::new();

    let before = h.run(&["--pretty", "--timeout", "7", "ping"]);
    let after = h.run(&["ping", "--pretty", "--timeout", "7"]);
    assert_eq!(before.status.code(), Some(0));
    assert_eq!(after.status.code(), Some(0));
    let s_before = String::from_utf8_lossy(&before.stdout);
    let s_after = String::from_utf8_lossy(&after.stdout);
    assert!(s_before.contains("\n  "));
    assert_eq!(s_before, s_after);

    let st = h.server.state.lock().unwrap();
    let len = st.requests.len();
    assert_eq!(st.requests[len - 1]["timeoutMs"], json!(7000));
    assert_eq!(st.requests[len - 2]["timeoutMs"], json!(7000));
}

#[test]
fn logs_builds_filter_args() {
    let h = CliHarness::new();
    let out = h.run(&[
        "logs",
        "--limit",
        "5",
        "--category",
        "http",
        "--category",
        "ws",
        "--since",
        "123",
        "--grep",
        "fail",
    ]);
    assert_eq!(out.status.code(), Some(0));
    assert_eq!(
        parse_json(&out.stdout)["result"]["echo"],
        json!({
            "limit": 5,
            "categories": ["http", "ws"],
            "sinceTs": 123,
            "contains": "fail",
        })
    );
}

#[test]
fn screenshot_writes_png_and_omits_base64() {
    let h = CliHarness::new();
    let target = h.tmp.join("shots").join("s.png");
    let target_str = target.to_string_lossy().to_string();

    let out = h.run(&["screenshot", "-o", &target_str]);
    assert_eq!(out.status.code(), Some(0));
    assert_eq!(fs::read(&target).unwrap(), PNG_BYTES);
    let result = &parse_json(&out.stdout)["result"];
    assert!(result.get("pngBase64").is_none());
    assert_eq!(
        result["path"].as_str(),
        Some(
            fs::canonicalize(&target)
                .unwrap()
                .to_string_lossy()
                .as_ref()
        )
    );
    assert_eq!(result["bytes"], json!(PNG_BYTES.len()));
}

#[test]
fn artifact_preview_sends_the_html_and_saves_the_png() {
    let h = CliHarness::new();
    h.server.state.lock().unwrap().app_commands = Some(vec!["ping", "artifact_preview"]);
    let page = h.tmp.join("deck.html");
    fs::write(&page, "<h1>Deck</h1>").unwrap();
    let page_str = page.to_string_lossy().to_string();
    let target = h.tmp.join("previews").join("deck.png");
    let target_str = target.to_string_lossy().to_string();

    let out = h.run(&[
        "artifact-preview",
        "--file",
        &page_str,
        "--wait-ms",
        "2500",
        "-o",
        &target_str,
    ]);
    assert_eq!(
        out.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(fs::read(&target).unwrap(), PNG_BYTES);
    let result = &parse_json(&out.stdout)["result"];
    assert!(result.get("pngBase64").is_none());
    assert_eq!(result["bytes"], json!(PNG_BYTES.len()));
    assert_eq!(result["viewport"]["height"], json!(777));
    assert_eq!(result["console"], json!(["error: boom (line 3)"]));

    let requests = h.server.state.lock().unwrap().requests.clone();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0]["command"], json!("artifact_preview"));
    assert_eq!(
        requests[0]["args"],
        json!({ "html": "<h1>Deck</h1>", "waitMs": 2500 })
    );
    // The daemon-side timeout covers the page load plus the requested wait.
    assert!(requests[0]["timeoutMs"].as_u64().unwrap() >= 17_500);
}

#[test]
fn artifact_preview_is_reachable_from_the_artifact_cli_and_reads_registered_artifacts() {
    let h = CliHarness::new();
    h.server.state.lock().unwrap().app_commands = Some(vec!["artifact_preview"]);
    let target = h.tmp.join("stored.png");

    let out = Command::new(bin_path())
        .args([
            "artifact",
            "preview",
            "art_0123456789abcdef",
            "--tab",
            "tab_1",
        ])
        .arg("--config")
        .arg(&h.config_path)
        .arg("-o")
        .arg(&target)
        .env("HOME", &h.tmp)
        .env_remove("AGENTSTERM_TAB_ID")
        .output()
        .unwrap();
    assert_eq!(
        out.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(fs::read(&target).unwrap(), PNG_BYTES);
    let requests = h.server.state.lock().unwrap().requests.clone();
    assert_eq!(requests[0]["args"]["html"], json!(STORED_ARTIFACT_HTML));
    assert!(requests[0]["args"].get("waitMs").is_none());
}

#[test]
fn artifact_preview_reports_when_no_phone_can_render_it() {
    let h = CliHarness::new();
    let page = h.tmp.join("deck.html");
    fs::write(&page, "<h1>Deck</h1>").unwrap();
    let page_str = page.to_string_lossy().to_string();

    // An app build from before the command existed: fail before sending the HTML.
    h.server.state.lock().unwrap().app_commands = Some(vec!["ping", "screenshot"]);
    let out = h.run(&["artifact-preview", "--file", &page_str]);
    assert_eq!(out.status.code(), Some(3));
    assert_eq!(parse_json(&out.stderr)["code"], json!("unsupported_app"));
    assert!(h.server.state.lock().unwrap().requests.is_empty());

    // Inspection switched off in the app.
    {
        let mut st = h.server.state.lock().unwrap();
        st.app_commands = None;
        st.ready = false;
    }
    let out = h.run(&["artifact-preview", "--file", &page_str]);
    assert_eq!(out.status.code(), Some(3));
    assert_eq!(
        parse_json(&out.stderr)["code"],
        json!("inspection_disabled")
    );

    // Usage errors: no source, two sources, an empty page.
    let empty = h.tmp.join("empty.html");
    fs::write(&empty, "  \n").unwrap();
    let empty_str = empty.to_string_lossy().to_string();
    for argv in [
        vec!["artifact-preview"],
        vec![
            "artifact-preview",
            "--file",
            &page_str,
            "art_0123456789abcdef",
        ],
        vec!["artifact-preview", "--file", &empty_str],
        vec!["artifact-preview", "--file", &page_str, "--wait-ms", "soon"],
    ] {
        let out = h.run(&argv);
        assert_eq!(out.status.code(), Some(1), "{argv:?}");
    }
}

#[test]
fn screenshot_without_output_flag_writes_under_agents_term_tmp() {
    let h = CliHarness::new();
    let custom_home = h.tmp.join("isolated-agents-term");
    let custom_home_str = custom_home.to_string_lossy().to_string();

    let out = h.run_with_env(&["screenshot"], &[("AGENTSTERM_HOME", &custom_home_str)]);
    assert_eq!(
        out.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&out.stderr)
    );
    let result = &parse_json(&out.stdout)["result"];
    let saved_path = PathBuf::from(result["path"].as_str().unwrap());
    let expected_tmp = fs::canonicalize(custom_home.join("tmp")).unwrap();
    assert!(
        saved_path.starts_with(&expected_tmp),
        "Expected default screenshot inside {}, got {}",
        expected_tmp.display(),
        saved_path.display()
    );
    assert_eq!(fs::read(&saved_path).unwrap(), PNG_BYTES);
    assert!(!custom_home.join("config.json").exists());
}

#[test]
fn not_ready_and_app_errors_map_to_exit_codes() {
    let h = CliHarness::new();

    let out = h.run(&["raw", "fail"]);
    assert_eq!(out.status.code(), Some(EXIT_APP));
    let err = parse_json(&out.stderr);
    assert_eq!(err["ok"], json!(false));
    assert_eq!(err["code"], json!("app_error"));

    let out = h.run(&["raw", "timedout"]);
    assert_eq!(out.status.code(), Some(EXIT_APP));
    assert_eq!(parse_json(&out.stderr)["code"], json!("timeout"));

    let out = h.run(&["raw", "disconnected"]);
    assert_eq!(out.status.code(), Some(EXIT_NOT_READY));
    assert_eq!(parse_json(&out.stderr)["code"], json!("app_disconnected"));

    h.server.state.lock().unwrap().ready = false;
    let out = h.run(&["state"]);
    assert_eq!(out.status.code(), Some(EXIT_NOT_READY));
    assert_eq!(
        parse_json(&out.stderr)["code"],
        json!("inspection_disabled")
    );
}

#[test]
fn control_commands_build_app_requests() {
    let h = CliHarness::new();

    assert_eq!(
        h.sent(&["tap", "540", "1200"]),
        vec![("tap".into(), json!({ "x": 540, "y": 1200 }))]
    );
    assert_eq!(
        h.sent(&["tap", "--xy", "540", "1200"]),
        vec![("tap".into(), json!({ "x": 540, "y": 1200 }))]
    );
    assert_eq!(
        h.sent(&["tap", "--tag", "send_button"]),
        vec![("tap".into(), json!({ "tag": "send_button" }))]
    );
    assert_eq!(
        h.sent(&["tap", "--text", "Send", "--exact", "--index", "2"]),
        vec![(
            "tap".into(),
            json!({ "text": "Send", "exact": true, "index": 2 })
        )]
    );
    assert_eq!(
        h.sent(&["long-press", "--tag", "msg", "--duration-ms", "1200"]),
        vec![(
            "long_press".into(),
            json!({ "tag": "msg", "durationMs": 1200 })
        )]
    );
    assert_eq!(
        h.sent(&["long-press", "540", "1200", "--duration", "900"]),
        vec![(
            "long_press".into(),
            json!({ "x": 540, "y": 1200, "durationMs": 900 })
        )]
    );
    assert_eq!(
        h.sent(&["swipe", "500", "1500", "500", "400", "--hold-ms", "100"]),
        vec![(
            "swipe".into(),
            json!({ "x1": 500, "y1": 1500, "x2": 500, "y2": 400, "durationMs": 300, "holdMs": 100 })
        )]
    );
    assert_eq!(
        h.sent(&["scroll"]),
        vec![("scroll".into(), json!({ "direction": "down" }))]
    );
    assert_eq!(
        h.sent(&["scroll", "up", "--amount", "0.3", "--tag", "messages"]),
        vec![(
            "scroll".into(),
            json!({ "tag": "messages", "direction": "up", "amount": 0.3 })
        )]
    );
    assert_eq!(
        h.sent(&["type", "hello world"]),
        vec![("type".into(), json!({ "text": "hello world" }))]
    );
    assert_eq!(
        h.sent(&[
            "type",
            "hi",
            "--tag",
            "composer_input",
            "--replace",
            "--submit"
        ]),
        vec![(
            "type".into(),
            json!({ "text": "hi", "tag": "composer_input", "replace": true, "submit": true })
        )]
    );
    assert_eq!(
        h.sent(&["type", "22", "--field", "Port"]),
        vec![("type".into(), json!({ "text": "22", "field": "Port" }))]
    );
    assert_eq!(
        h.sent(&["key", "back"]),
        vec![("key".into(), json!({ "key": "back" }))]
    );
    assert_eq!(
        h.sent(&["key", "enter"]),
        vec![("key".into(), json!({ "key": "enter" }))]
    );
    assert_eq!(
        h.sent(&["dump", "--note", "repro", "--no-screenshot"]),
        vec![(
            "dump".into(),
            json!({ "note": "repro", "includeScreenshot": false })
        )]
    );
    assert!(
        h.server.state.lock().unwrap().requests[0]["timeoutMs"]
            .as_u64()
            .unwrap()
            >= 60_000
    );
}

#[test]
fn tap_needs_exactly_one_kind_of_target() {
    let h = CliHarness::new();
    for argv in [
        &["tap"][..],
        &["tap", "5"][..],
        &["tap", "5", "6", "--tag", "x"][..],
        &["tap", "--xy", "5", "6", "--tag", "x"][..],
        &["tap", "5", "6", "--xy", "7", "8"][..],
    ] {
        let out = h.run(argv);
        assert_eq!(out.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(
            parse_json(&out.stderr)["code"],
            json!("bad_args"),
            "argv={argv:?}"
        );
    }
    assert!(h.server.state.lock().unwrap().requests.is_empty());
}

#[test]
fn control_disabled_is_not_ready() {
    let h = CliHarness::new();
    h.server.state.lock().unwrap().control = false;

    for argv in [
        &["tap", "1", "2"][..],
        &["long-press", "--tag", "x"][..],
        &["swipe", "1", "2", "3", "4"][..],
        &["scroll", "down"][..],
        &["type", "hello"][..],
        &["key", "back"][..],
    ] {
        let out = h.run(argv);
        assert_eq!(out.status.code(), Some(EXIT_NOT_READY), "argv={argv:?}");
        assert_eq!(
            parse_json(&out.stderr)["code"],
            json!("control_disabled"),
            "argv={argv:?}"
        );
    }
}

#[test]
fn record_start_and_status_build_app_requests() {
    let h = CliHarness::new();

    let sent = h.sent(&["record", "start", "--max-duration", "120", "--fps", "15"]);
    assert_eq!(
        sent,
        vec![(
            "record_start".to_string(),
            json!({ "maxDurationSec": 120, "fps": 15 })
        )]
    );
    // The user has to approve the recording on the phone, so the default 15 seconds is not enough.
    let timeout_ms = h.server.state.lock().unwrap().requests[0]["timeoutMs"]
        .as_u64()
        .unwrap();
    assert!(timeout_ms >= 75_000, "timeoutMs={timeout_ms}");

    assert_eq!(
        h.sent(&["record", "start"]),
        vec![("record_start".to_string(), json!({}))]
    );
    assert_eq!(
        h.sent(&["record", "status"]),
        vec![("record_status".to_string(), json!({}))]
    );
}

#[test]
fn record_stop_downloads_the_video_in_chunks() {
    let h = CliHarness::new();
    let target = h.tmp.join("videos").join("flow.mp4");
    let target_str = target.to_string_lossy().to_string();

    h.server.state.lock().unwrap().requests.clear();
    let out = h.run(&["record", "stop", "-o", &target_str]);
    assert_eq!(
        out.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(fs::read(&target).unwrap(), MP4_BYTES);

    let result = &parse_json(&out.stdout)["result"];
    assert_eq!(result["state"], json!("finished"));
    assert_eq!(result["durationMs"], json!(4200));
    assert_eq!(result["bytes"], json!(MP4_BYTES.len()));
    assert_eq!(
        result["path"].as_str(),
        Some(
            fs::canonicalize(&target)
                .unwrap()
                .to_string_lossy()
                .as_ref()
        )
    );

    let requests = h.server.state.lock().unwrap().requests.clone();
    assert_eq!(requests[0]["command"], json!("record_stop"));
    let reads: Vec<&Value> = requests[1..].iter().collect();
    assert_eq!(reads.len(), MP4_BYTES.len().div_ceil(MP4_CHUNK));
    for (i, read) in reads.iter().enumerate() {
        assert_eq!(read["command"], json!("record_read"));
        assert_eq!(read["args"]["recordingId"], json!("rec1"));
        assert_eq!(read["args"]["offset"], json!(i * MP4_CHUNK));
    }
}

#[test]
fn record_stop_defaults_to_agents_term_tmp_and_can_skip_the_download() {
    let h = CliHarness::new();

    let out = h.run(&["record", "stop"]);
    assert_eq!(out.status.code(), Some(0));
    let path = PathBuf::from(parse_json(&out.stdout)["result"]["path"].as_str().unwrap());
    assert!(path.starts_with(fs::canonicalize(h.tmp.join(".agents-term").join("tmp")).unwrap()));
    assert_eq!(path.extension().and_then(|e| e.to_str()), Some("mp4"));
    assert_eq!(fs::read(&path).unwrap(), MP4_BYTES);

    assert_eq!(
        h.sent(&["record", "stop", "--no-fetch"]),
        vec![("record_stop".to_string(), json!({}))]
    );
}

#[test]
fn record_rejects_bad_usage_and_disabled_recording_is_not_ready() {
    let h = CliHarness::new();
    for argv in [
        &["record"][..],
        &["record", "pause"][..],
        &["record", "start", "--max-duration", "0"][..],
        &["record", "start", "--fps", "0"][..],
        &["record", "start", "--fps", "61"][..],
        &["record", "start", "--fps", "abc"][..],
        &["record", "start", "-o", "x.mp4"][..],
        &["record", "status", "--no-fetch"][..],
    ] {
        let out = h.run(argv);
        assert_eq!(out.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(parse_json(&out.stderr)["code"], json!("bad_args"));
    }

    h.server.state.lock().unwrap().recording = false;
    for argv in [
        &["record", "start"][..],
        &["record", "stop"][..],
        &["record", "status"][..],
    ] {
        let out = h.run(argv);
        assert_eq!(out.status.code(), Some(EXIT_NOT_READY), "argv={argv:?}");
        assert_eq!(
            parse_json(&out.stderr)["code"],
            json!("recording_disabled"),
            "argv={argv:?}"
        );
    }
}

#[test]
fn action_can_capture_a_screenshot_afterwards() {
    let h = CliHarness::new();
    let target = h.tmp.join("after-tap.png");
    let target_str = target.to_string_lossy().to_string();

    let out = h.run(&[
        "tap",
        "--tag",
        "send_button",
        "-s",
        &target_str,
        "--settle",
        "0",
    ]);
    assert_eq!(
        out.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(fs::read(&target).unwrap(), PNG_BYTES);
    assert_eq!(
        parse_json(&out.stdout)["screenshot"].as_str(),
        Some(
            fs::canonicalize(&target)
                .unwrap()
                .to_string_lossy()
                .as_ref()
        )
    );
    let cmds: Vec<String> = h
        .server
        .state
        .lock()
        .unwrap()
        .requests
        .iter()
        .map(|r| r["command"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(cmds, vec!["tap", "screenshot"]);
}

#[test]
fn ui_json_filters_and_brief_listing() {
    let h = CliHarness::new();
    assert_eq!(
        h.sent(&[
            "ui",
            "--text",
            "send",
            "--interactive",
            "--all-windows",
            "--unmerged",
            "--include-hidden",
            "--max-depth",
            "3",
            "--id",
            "@124",
            "--within",
            "new_tab_sheet",
            "--within-id",
            "@108",
            "--index",
            "1",
        ]),
        vec![(
            "ui".into(),
            json!({
                "text": "send",
                "interactiveOnly": true,
                "allWindows": true,
                "unmerged": true,
                "includeHidden": true,
                "maxDepth": 3,
                "id": 124,
                "withinTag": "new_tab_sheet",
                "withinId": 108,
                "index": 1,
            })
        )]
    );

    let out = h.run(&["ui"]);
    assert_eq!(out.status.code(), Some(0));
    let ui_json = parse_json(&out.stdout);
    assert_eq!(ui_json["result"]["nodeCount"], json!(4));
    assert!(ui_json["result"]["roots"].is_array());

    // `--brief` and `--tree` produce identical indented DOM-like output.
    let brief = h.run(&["ui", "--brief"]);
    assert_eq!(brief.status.code(), Some(0));
    let tree = h.run(&["ui", "--tree"]);
    assert_eq!(tree.status.code(), Some(0));
    assert_eq!(brief.stdout, tree.stdout);

    let lines: Vec<String> = String::from_utf8_lossy(&brief.stdout)
        .lines()
        .map(str::to_string)
        .collect();
    assert_eq!(
        lines,
        vec![
            "# screen=workspace modal=new_tab drawer=closed tab=tab_abc conn=CONNECTED ime=visible(740px) focus=@131",
            "# viewport=1080x2400 active=window[1:dialog,modal] (obscured: window[0:activity]; use --all-windows)",
            "window[1] dialog modal [0,420..1080,2400]:",
            "  @108 region #new_tab_sheet scrollY=0% (can-scroll-down) scrollable:",
            "    @112 heading \"New Tab\"",
            "    @124 #agent_option_shell \"Shell\" selected=false clickable",
            "    @131 textfield #new_tab_name_input val=\"fix-tree\"…[+12] editable focused",
        ]
    );

    // `--bounds` includes `[l,t..r,b]` geometry per node.
    let with_bounds = h.run(&["ui", "--tree", "--bounds"]);
    assert_eq!(with_bounds.status.code(), Some(0));
    let bounds_text = String::from_utf8_lossy(&with_bounds.stdout);
    assert!(bounds_text.contains("@124 #agent_option_shell [40,540..500,640] \"Shell\""));

    // `--max-depth 0` collapses children with a count hint.
    let shallow = h.run(&["ui", "--brief", "--max-depth", "0"]);
    assert_eq!(shallow.status.code(), Some(0));
    let shallow_text = String::from_utf8_lossy(&shallow.stdout);
    assert!(shallow_text.contains("(+3 children)"));
    assert!(!shallow_text.contains("@112"));

    // `--flat` requests flat `nodes` list and renders one-line-per-node output.
    let flat = h.run(&["ui", "--brief", "--flat"]);
    assert_eq!(flat.status.code(), Some(0));
    let flat_lines: Vec<String> = String::from_utf8_lossy(&flat.stdout)
        .lines()
        .map(str::to_string)
        .collect();
    assert_eq!(
        flat_lines,
        vec![
            "# viewport=1080x2400 windows=0:activity, 1:popup,modal; [x,y] is center",
            "[980,2200] @4 button #send_button desc=\"Send\" clickable",
            "[440,2200] @3 textfield #composer_input \"Message\" val=\"dra\\\"ft\" toggle=on selected=false editable focused disabled window=1",
        ]
    );

    // Invalid `ui` flag values fail cleanly with `bad_args`.
    for argv in [
        &["ui", "--max-depth", "-1"][..],
        &["ui", "--id", "@notanumber"][..],
        &["ui", "--within-id", "bad"][..],
    ] {
        let bad = h.run(argv);
        assert_eq!(bad.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(parse_json(&bad.stderr)["code"], json!("bad_args"));
    }
}

#[test]
fn selector_extensions_id_within_and_all_windows() {
    let h = CliHarness::new();

    assert_eq!(
        h.sent(&["tap", "--id", "124"]),
        vec![("tap".into(), json!({ "id": 124 }))]
    );
    assert_eq!(
        h.sent(&["tap", "--id", "@124", "--all-windows"]),
        vec![("tap".into(), json!({ "id": 124, "allWindows": true }))]
    );
    assert_eq!(
        h.sent(&["tap", "--within", "tab_row_1", "--text", "Close"]),
        vec![(
            "tap".into(),
            json!({ "withinTag": "tab_row_1", "text": "Close" })
        )]
    );
    assert_eq!(
        h.sent(&["tap", "--within-id", "@50", "--tag", "close_btn"]),
        vec![("tap".into(), json!({ "withinId": 50, "tag": "close_btn" }))]
    );
    assert_eq!(
        h.sent(&["long-press", "--id", "@124", "--duration-ms", "900"]),
        vec![("long_press".into(), json!({ "id": 124, "durationMs": 900 }))]
    );
    assert_eq!(
        h.sent(&["scroll", "down", "--id", "@108", "--all-windows"]),
        vec![(
            "scroll".into(),
            json!({ "id": 108, "allWindows": true, "direction": "down" })
        )]
    );
    assert_eq!(
        h.sent(&[
            "type",
            "hello",
            "--id",
            "@131",
            "--within",
            "new_tab_sheet",
            "--replace",
            "--submit",
        ]),
        vec![(
            "type".into(),
            json!({
                "id": 131,
                "withinTag": "new_tab_sheet",
                "replace": true,
                "submit": true,
                "text": "hello",
            })
        )]
    );

    // Reject conflicting coordinates + new selector flags.
    for argv in [
        &["tap", "10", "20", "--id", "42"][..],
        &["tap", "10", "20", "--within", "row"][..],
        &["tap", "10", "20", "--within-id", "@5"][..],
        &["tap", "10", "20", "--all-windows"][..],
    ] {
        let bad = h.run(argv);
        assert_eq!(bad.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(parse_json(&bad.stderr)["code"], json!("bad_args"));
    }
}

#[test]
fn post_action_ui_and_ui_diff_json_and_brief() {
    let h = CliHarness::new();

    // 1. `--ui` in JSON mode sends `after: "ui"` and `settleMs` in a single RPC.
    let ui_out = h.run(&[
        "tap",
        "--tag",
        "agent_option_shell",
        "--ui",
        "--settle",
        "0.25",
    ]);
    assert_eq!(
        ui_out.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&ui_out.stderr)
    );
    let ui_resp = parse_json(&ui_out.stdout);
    assert_eq!(ui_resp["result"]["echo"]["after"], json!("ui"));
    assert_eq!(ui_resp["result"]["echo"]["settleMs"], json!(250));
    assert!(ui_resp["result"]["ui"]["roots"].is_array());
    assert_eq!(h.server.state.lock().unwrap().requests.len(), 1);

    // 2. `--ui --brief` renders action summary + indented UI tree.
    let ui_brief = h.run(&[
        "tap",
        "--tag",
        "agent_option_shell",
        "--ui",
        "--brief",
        "--settle",
        "0",
    ]);
    assert_eq!(ui_brief.status.code(), Some(0));
    let ui_brief_text = String::from_utf8_lossy(&ui_brief.stdout);
    assert!(ui_brief_text.starts_with("tapped @124 #agent_option_shell\n"));
    assert!(ui_brief_text.contains("@124 #agent_option_shell \"Shell\" selected=true clickable"));

    // 3. `--ui-diff --brief` (and `--tree` alias) renders concise structural diff.
    let diff_brief = h.run(&[
        "tap",
        "--tag",
        "agent_option_shell",
        "--ui-diff",
        "--brief",
        "--settle",
        "0",
    ]);
    assert_eq!(diff_brief.status.code(), Some(0));
    let diff_tree = h.run(&[
        "tap",
        "--tag",
        "agent_option_shell",
        "--ui-diff",
        "--tree",
        "--settle",
        "0",
    ]);
    assert_eq!(diff_tree.status.code(), Some(0));
    assert_eq!(diff_brief.stdout, diff_tree.stdout);
    let diff_lines: Vec<String> = String::from_utf8_lossy(&diff_brief.stdout)
        .lines()
        .map(str::to_string)
        .collect();
    assert_eq!(
        diff_lines,
        vec![
            "tapped @124 #agent_option_shell",
            "header activeModal: \"new_tab\" -> null",
            "- window[1] dialog modal",
            "~ @118 #agent_option_codex: selected true -> false",
            "~ @124 #agent_option_shell: selected false -> true",
            "+ @145 #shell_notice \"Starts an interactive shell session\"",
            "- @99 #old_hint \"Old\"",
        ]
    );

    // 4. `type --ui-diff --brief` NEVER echoes typed text for privacy.
    let type_diff = h.run(&[
        "type",
        "super-secret-value",
        "--tag",
        "composer_input",
        "--ui-diff",
        "--brief",
        "--settle",
        "0",
    ]);
    assert_eq!(type_diff.status.code(), Some(0));
    let type_text = String::from_utf8_lossy(&type_diff.stdout);
    assert!(type_text.starts_with("typed into @124 #composer_input\n"));
    assert!(!type_text.contains("super-secret-value"));

    // 5. `key back --ui-diff --brief` renders key outcome + diff, and large `--settle` bumps timeoutMs.
    h.server.state.lock().unwrap().requests.clear();
    let key_diff = h.run(&["key", "back", "--ui-diff", "--brief", "--settle", "3"]);
    assert_eq!(key_diff.status.code(), Some(0));
    assert!(String::from_utf8_lossy(&key_diff.stdout).starts_with("key back -> dismissed\n"));
    let timeout_ms = h.server.state.lock().unwrap().requests[0]["timeoutMs"]
        .as_u64()
        .unwrap();
    assert!(timeout_ms >= 18_000, "timeoutMs={timeout_ms}");

    // 6. All other control commands accept `--ui-diff --brief`.
    for argv in [
        &[
            "long-press",
            "--tag",
            "msg",
            "--ui-diff",
            "--brief",
            "--settle",
            "0",
        ][..],
        &[
            "swipe",
            "100",
            "1200",
            "900",
            "1200",
            "--ui-diff",
            "--brief",
            "--settle",
            "0",
        ][..],
        &["scroll", "down", "--ui-diff", "--brief", "--settle", "0"][..],
    ] {
        let res = h.run(argv);
        assert_eq!(
            res.status.code(),
            Some(0),
            "argv={argv:?} stderr={}",
            String::from_utf8_lossy(&res.stderr)
        );
    }

    // 7. Reject invalid flag combinations (`--ui` + `--ui-diff`, `--brief` without `--ui`/`--ui-diff`).
    for argv in [
        &["tap", "--tag", "x", "--ui", "--ui-diff"][..],
        &["tap", "--tag", "x", "--brief"][..],
        &["key", "back", "--tree"][..],
        &["swipe", "1", "2", "3", "4", "--ui", "--ui-diff"][..],
    ] {
        let bad = h.run(argv);
        assert_eq!(bad.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(parse_json(&bad.stderr)["code"], json!("bad_args"));
    }
}

#[test]
fn expanded_key_named_keys_and_modifier_chords() {
    let h = CliHarness::new();

    for (input, expected) in [
        ("back", "back"),
        ("enter", "enter"),
        ("return", "enter"),
        ("tab", "tab"),
        ("esc", "esc"),
        ("escape", "esc"),
        ("backspace", "backspace"),
        ("delete", "delete"),
        ("space", "space"),
        ("up", "up"),
        ("down", "down"),
        ("left", "left"),
        ("right", "right"),
        ("home", "home"),
        ("end", "end"),
        ("pgup", "pgup"),
        ("pageup", "pgup"),
        ("pgdn", "pgdn"),
        ("pagedown", "pgdn"),
        ("ctrl+c", "ctrl+c"),
        ("CTRL+D", "ctrl+d"),
        ("alt+b", "alt+b"),
        ("shift+tab", "shift+tab"),
        ("ctrl+shift+c", "ctrl+shift+c"),
        ("ctrl+left", "ctrl+left"),
    ] {
        assert_eq!(
            h.sent(&["key", input]),
            vec![("key".into(), json!({ "key": expected }))],
            "input={input}"
        );
    }

    for invalid in [
        "",
        "ctrl+",
        "+c",
        "ctrl++c",
        "meta+c",
        "ctrl+ctrl+c",
        "ctrl+back",
        "foobar",
        "ctrl+foo",
    ] {
        let out = h.run(&["key", invalid]);
        assert_eq!(out.status.code(), Some(EXIT_USAGE), "invalid={invalid:?}");
        assert_eq!(parse_json(&out.stderr)["code"], json!("bad_args"));
    }
}

#[test]
fn wait_polls_until_element_appears_or_times_out() {
    let h = CliHarness::new();
    h.server.state.lock().unwrap().appears_after = 3;

    let out = h.run(&["wait", "--tag", "send_button", "--interval", "0.05"]);
    assert_eq!(
        out.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        parse_json(&out.stdout)["nodes"][0]["tag"],
        json!("send_button")
    );
    assert_eq!(h.server.state.lock().unwrap().ui_calls, 3);

    let gone = h.run(&["wait", "--tag", "missing", "--gone"]);
    assert_eq!(gone.status.code(), Some(0));
    assert_eq!(parse_json(&gone.stdout)["gone"], json!(true));

    let to1 = h.run(&[
        "wait",
        "--tag",
        "missing",
        "--wait-timeout",
        "0.2",
        "--interval",
        "0.05",
    ]);
    assert_eq!(to1.status.code(), Some(EXIT_APP));
    assert_eq!(parse_json(&to1.stderr)["code"], json!("wait_timeout"));

    let to2 = h.run(&[
        "wait",
        "--tag",
        "send_button",
        "--gone",
        "--wait-timeout",
        "0.1",
        "--interval",
        "0.05",
    ]);
    assert_eq!(to2.status.code(), Some(EXIT_APP));
    assert_eq!(parse_json(&to2.stderr)["code"], json!("wait_timeout"));

    let bad = h.run(&["wait"]);
    assert_eq!(bad.status.code(), Some(EXIT_USAGE));
    assert_eq!(parse_json(&bad.stderr)["code"], json!("bad_args"));

    // `wait` also works with `--id @N`, `--within`, and `--all-windows` over nested `roots`.
    h.server.state.lock().unwrap().requests.clear();
    let by_id = h.run(&[
        "wait",
        "--id",
        "@4",
        "--within",
        "root_container",
        "--all-windows",
        "--interval",
        "0.05",
    ]);
    assert_eq!(
        by_id.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&by_id.stderr)
    );
    assert_eq!(parse_json(&by_id.stdout)["nodes"][0]["id"], json!(4));
    let req_args = &h.server.state.lock().unwrap().requests[0]["args"];
    assert_eq!(req_args["id"], json!(4));
    assert_eq!(req_args["withinTag"], json!("root_container"));
    assert_eq!(req_args["allWindows"], json!(true));
}

#[test]
fn bad_token_unreachable_old_daemon_and_env_override() {
    let h = CliHarness::new();

    let bad_tok = h.run(&["--token", "wrong", "ping"]);
    assert_eq!(bad_tok.status.code(), Some(EXIT_DAEMON));
    assert_eq!(parse_json(&bad_tok.stderr)["code"], json!("unauthorized"));

    let unreach = h.run(&["--port", "1", "ping"]);
    assert_eq!(unreach.status.code(), Some(EXIT_DAEMON));
    assert_eq!(
        parse_json(&unreach.stderr)["code"],
        json!("daemon_unreachable")
    );

    h.server.state.lock().unwrap().old_daemon = true;
    let old = h.run(&["status"]);
    assert_eq!(old.status.code(), Some(EXIT_DAEMON));
    assert_eq!(parse_json(&old.stderr)["code"], json!("daemon_unsupported"));
    h.server.reset();

    h.server.state.lock().unwrap().non_json_ok = true;
    let non_json = h.run(&["status"]);
    assert_eq!(non_json.status.code(), Some(EXIT_DAEMON));
    assert_eq!(parse_json(&non_json.stderr)["code"], json!("daemon_error"));
    h.server.reset();

    // Environment variables override config.json.
    let env_bad = h.run_with_env(&["ping"], &[("AGENTS_TERM_TOKEN", "wrong")]);
    assert_eq!(env_bad.status.code(), Some(EXIT_DAEMON));
    assert_eq!(parse_json(&env_bad.stderr)["code"], json!("unauthorized"));

    // 0.0.0.0 in config resolves to 127.0.0.1 for client connections.
    let zero_cfg = h.tmp.join("zero.json");
    fs::write(
        &zero_cfg,
        json!({ "token": TOKEN, "host": "0.0.0.0", "port": h.server.port }).to_string(),
    )
    .unwrap();
    let zero_res = Command::new(&h.cli_link)
        .args(["--config", &zero_cfg.to_string_lossy(), "ping"])
        .env("HOME", &h.tmp)
        .env_remove("AGENTS_TERM_HOST")
        .env_remove("AGENTS_TERM_PORT")
        .env_remove("AGENTS_TERM_TOKEN")
        .output()
        .unwrap();
    assert_eq!(zero_res.status.code(), Some(0));

    // Invalid config JSON exits 1 with bad_config.
    let bad_cfg = h.tmp.join("broken.json");
    fs::write(&bad_cfg, "{broken").unwrap();
    let bad_cfg_res = Command::new(&h.cli_link)
        .args(["--config", &bad_cfg.to_string_lossy(), "ping"])
        .env("HOME", &h.tmp)
        .output()
        .unwrap();
    assert_eq!(bad_cfg_res.status.code(), Some(EXIT_USAGE));
    assert_eq!(parse_json(&bad_cfg_res.stderr)["code"], json!("bad_config"));
}

#[test]
fn raw_accepts_flag_and_positional_and_rejects_non_object_args() {
    let h = CliHarness::new();

    assert_eq!(
        h.sent(&["raw", "ping", "--args", "{\"a\":1}"]),
        vec![("ping".into(), json!({ "a": 1 }))]
    );
    assert_eq!(
        h.sent(&["raw", "ping", "{\"b\":2}"]),
        vec![("ping".into(), json!({ "b": 2 }))]
    );

    for argv in [
        &["raw", "ping", "--args", "[1]"][..],
        &["raw", "ping", "[1]"][..],
        &["raw", "ping", "--args", "{bad"][..],
    ] {
        let out = h.run(argv);
        assert_eq!(out.status.code(), Some(EXIT_USAGE), "argv={argv:?}");
        assert_eq!(parse_json(&out.stderr)["code"], json!("bad_args"));
    }
}

#[test]
fn help_and_subcommand_help_work_without_daemon() {
    let h = CliHarness::new();

    for argv in [&[][..], &["--help"][..], &["-h"][..], &["help"][..]] {
        let out = Command::new(&h.cli_link)
            .args(argv)
            .env("HOME", Path::new(&h.tmp))
            .output()
            .unwrap();
        assert_eq!(out.status.code(), Some(0), "argv={argv:?}");
        let stdout = String::from_utf8_lossy(&out.stdout);
        assert!(stdout.contains("agents_term_app_cli"));
    }

    for sub in [
        "status", "tap", "type", "ui", "wait", "dump", "swipe", "scroll",
    ] {
        let out = Command::new(&h.cli_link)
            .args([sub, "--help"])
            .env("HOME", Path::new(&h.tmp))
            .output()
            .unwrap();
        assert_eq!(out.status.code(), Some(0), "sub={sub}");
        let stdout = String::from_utf8_lossy(&out.stdout);
        assert!(
            stdout.contains(&format!("Usage: agents_term_app_cli {sub}")),
            "unexpected help for {sub}: {stdout}"
        );
    }

    let help_cmd = Command::new(&h.cli_link)
        .args(["help", "type"])
        .env("HOME", Path::new(&h.tmp))
        .output()
        .unwrap();
    assert_eq!(help_cmd.status.code(), Some(0));
    assert!(String::from_utf8_lossy(&help_cmd.stdout).contains("--replace"));
    assert!(String::from_utf8_lossy(&help_cmd.stdout).contains("--field"));
}

#[test]
fn non_argv_token_input_via_env_and_stdin() {
    let h = CliHarness::new();

    // AGENTSTERM_TOKEN overrides config.json (both bad and valid).
    let env_bad = h.run_with_env(&["ping"], &[("AGENTSTERM_TOKEN", "wrong")]);
    assert_eq!(env_bad.status.code(), Some(EXIT_DAEMON));
    assert_eq!(parse_json(&env_bad.stderr)["code"], json!("unauthorized"));

    // Config with wrong token + valid AGENTSTERM_TOKEN succeeds.
    let bad_cfg = h.tmp.join("wrong-token.json");
    fs::write(
        &bad_cfg,
        json!({ "token": "wrong", "host": "127.0.0.1", "port": h.server.port }).to_string(),
    )
    .unwrap();
    let env_ok = Command::new(&h.cli_link)
        .args(["--config", &bad_cfg.to_string_lossy(), "ping"])
        .env("HOME", &h.tmp)
        .env("AGENTSTERM_TOKEN", TOKEN)
        .env_remove("AGENTS_TERM_TOKEN")
        .output()
        .unwrap();
    assert_eq!(
        env_ok.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&env_ok.stderr)
    );

    // --token-stdin reads bearer token safely from stdin without placing it in argv.
    let mut child = Command::new(&h.cli_link)
        .args([
            "--config",
            &bad_cfg.to_string_lossy(),
            "--token-stdin",
            "ping",
        ])
        .env("HOME", &h.tmp)
        .env_remove("AGENTSTERM_TOKEN")
        .env_remove("AGENTS_TERM_TOKEN")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    child
        .stdin
        .take()
        .unwrap()
        .write_all(format!("{TOKEN}\n").as_bytes())
        .unwrap();
    let stdin_ok = child.wait_with_output().unwrap();
    assert_eq!(
        stdin_ok.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&stdin_ok.stderr)
    );

    // Empty stdin with --token-stdin fails with bad_args.
    let mut empty_child = Command::new(&h.cli_link)
        .args([
            "--config",
            &bad_cfg.to_string_lossy(),
            "--token-stdin",
            "ping",
        ])
        .env("HOME", &h.tmp)
        .env_remove("AGENTSTERM_TOKEN")
        .env_remove("AGENTS_TERM_TOKEN")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    drop(empty_child.stdin.take());
    let stdin_empty = empty_child.wait_with_output().unwrap();
    assert_eq!(stdin_empty.status.code(), Some(EXIT_USAGE));
    assert_eq!(parse_json(&stdin_empty.stderr)["code"], json!("bad_args"));

    // Combining --token and --token-stdin or artifact-preview --stdin fails with bad_args.
    let conflict = h.run(&["--token", TOKEN, "--token-stdin", "ping"]);
    assert_eq!(conflict.status.code(), Some(EXIT_USAGE));
    assert_eq!(parse_json(&conflict.stderr)["code"], json!("bad_args"));

    let stdin_conflict = h.run(&["--token-stdin", "artifact-preview", "--stdin"]);
    assert_eq!(stdin_conflict.status.code(), Some(EXIT_USAGE));
    assert_eq!(
        parse_json(&stdin_conflict.stderr)["code"],
        json!("bad_args")
    );
}
